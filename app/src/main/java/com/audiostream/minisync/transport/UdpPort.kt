/**
 * 音频/控制 UDP 端口：提供单收包线程、fanout 单播/组播发送线程与同步控制包发送能力。
 */
package com.audiostream.minisync.transport

import com.audiostream.minisync.core.AppLog
import com.audiostream.minisync.core.TransportMode
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketException
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 音频/控制 UDP 端口。
 * - 单接收线程：收包拷贝后回调 onPacket；
 * - 单发送线程：消费 fanout 队列，按当前音频传输模式选择组播单发或向 fanoutTargets 快照逐目标单播；
 * - sendTo 同步发送（控制包/单播回复），与 fanout 发送线程用锁互斥；
 * - sendMulticast 同步发送组播包（探测包/组播音频），与其它发送共用 sendLock；
 * - 组播能力基于 MulticastSocket（仍继承自 DatagramSocket），支持加入/离开组播组与发送目标管理；
 * - fanout 队列容量 64 帧，满丢最旧并计 droppedFrames。
 */
class UdpPort(private val bindPort: Int) {
    /** 保护 socket 与收发线程生命周期（start/stop）的互斥锁。 */
    private val lock = Any()
    /** 串行化底层 DatagramSocket.send；sendTo、sendMulticast 与 fanout 发送线程共用。 */
    private val sendLock = Any()
    /** fanout 待发送帧队列（有界阻塞队列）；发送线程消费，满时入队方负责丢弃最旧帧。 */
    private val audioQueue = LinkedBlockingDeque<ByteArray>(FANOUT_QUEUE_CAPACITY)

    /** @Volatile 当前 socket；stop 时置 null，关闭 socket 可唤醒阻塞中的 receive。 */
    @Volatile private var socket: MulticastSocket? = null
    /** @Volatile 运行标志，控制收发线程退出。 */
    @Volatile private var running = false
    /** 接收线程（daemon）；仅在 lock 内读写。 */
    private var recvThread: Thread? = null
    /** fanout 发送线程（daemon）；仅在 lock 内读写。 */
    private var sendThread: Thread? = null

    /** 组播发送目标组地址（IPv4 四字节打包为 Int）；0 表示未配置。 */
    @Volatile private var multicastGroup: Int = 0
    /** 组播发送目标端口；<= 0 表示未配置。 */
    @Volatile private var multicastPort: Int = 0
    /** 当前音频传输模式；默认单播扇出。 */
    @Volatile private var audioTransport: TransportMode = TransportMode.UNICAST
    /** 当前已加入的组播组地址；0 表示未加入。 */
    @Volatile private var joinedGroup: Int = 0
    /** 当前已加入的组播端口。 */
    @Volatile private var joinedPort: Int = 0
    /** 加入组播组时实际使用的网络接口；leaveGroup 必须传入同一接口，null 表示默认接口。 */
    @Volatile private var joinedInterface: NetworkInterface? = null
    /**
     * 首选组播网络接口（由 SyncEngine 按 Android 活动网络注入或单测设置）；
     * null 表示未指定，按接口名评分启发式选取局域网接口（见 [pickIpv4Interface]）。
     */
    @Volatile private var preferredInterface: NetworkInterface? = null

    /** 实际绑定端口；-1 表示未绑定（bindPort 为 0 时由系统分配临时端口）。 */
    @Volatile var localPort: Int = -1
        private set

    /** 收包回调（拷贝后的数据、有效长度、来源地址）；在接收线程执行，@Volatile 支持热替换。 */
    @Volatile var onPacket: ((ByteArray, Int, InetSocketAddress) -> Unit)? = null
    /** 返回当前 fanout 目标地址快照的回调；发送线程在发送每帧前调用。 */
    @Volatile var fanoutTargets: (() -> List<InetSocketAddress>)? = null

    /** fanout 队列满时丢弃的最旧帧累计数（原子累加，可无锁读取）。 */
    private val _droppedFrames = AtomicLong(0)
    /** 成功发送的 fanout 帧累计数（单播扇出或组播单发成功均计入，原子累加）。 */
    private val _fanoutFramesSent = AtomicLong(0)
    /** 已接收数据报累计数（原子累加）。 */
    private val _receivedPackets = AtomicLong(0)
    /** 发送失败累计次数（含 sendTo、sendMulticast 与 fanout，原子累加）。 */
    private val _sendErrors = AtomicLong(0)

    /** 因队列满被丢弃的 fanout 帧累计数。 */
    val droppedFrames: Long get() = _droppedFrames.get()
    /** 成功发送的 fanout 帧累计数。 */
    val fanoutFramesSent: Long get() = _fanoutFramesSent.get()
    /** 已接收数据报累计数。 */
    val receivedPackets: Long get() = _receivedPackets.get()
    /** 发送失败累计次数。 */
    val sendErrors: Long get() = _sendErrors.get()

    /** 绑定端口并启动接收/发送线程；重复调用幂等，失败清理并返回 false。 */
    fun start(): Boolean {
        synchronized(lock) {
            if (running) return true
            return try {
                // 使用无参绑定构造 MulticastSocket，再自行设置复用/广播后 bind，保持原有绑定语义
                val s = MulticastSocket(null)
                // 允许地址复用与广播发送
                s.reuseAddress = true
                s.broadcast = true
                // 组播 TTL 固定为 1（仅本链路可达）；设置失败不影响绑定流程
                try {
                    s.timeToLive = 1
                } catch (_: Throwable) {
                }
                // 调大收发缓冲区；设置失败不影响绑定流程
                try {
                    s.sendBufferSize = BUFFER_SIZE
                    s.receiveBufferSize = BUFFER_SIZE
                } catch (_: Throwable) {
                }
                s.bind(InetSocketAddress(bindPort))
                // 启动前已指定首选组播接口时立即应用，保证组播出口走指定局域网接口（失败仅告警，不影响启动）
                preferredInterface?.let { nif ->
                    try {
                        s.networkInterface = nif
                    } catch (t: Throwable) {
                        AppLog.w(TAG, "应用首选组播接口失败: ${t.message}")
                    }
                }
                socket = s
                localPort = s.localPort
                running = true
                // 收包与 fanout 发送各使用独立 daemon 线程
                recvThread = Thread({ receiveLoop(s) }, "minisync-udp-recv-$localPort").also {
                    it.isDaemon = true
                    it.start()
                }
                sendThread = Thread({ sendLoop(s) }, "minisync-udp-send-$localPort").also {
                    it.isDaemon = true
                    it.start()
                }
                true
            } catch (t: Throwable) {
                AppLog.e(TAG, "UdpPort bind:$bindPort 失败: ${t.message}")
                closeQuietly()
                false
            }
        }
    }

    /** 停止收发线程、关闭 socket 并清空 fanout 队列；join 线程限时等待，可重复调用。 */
    fun stop() {
        val recv: Thread?
        val send: Thread?
        synchronized(lock) {
            if (!running && socket == null) return
            running = false
            recv = recvThread
            send = sendThread
            recvThread = null
            sendThread = null
            // 关闭 socket 前先退出已加入的组播组，避免残留组播成员关系
            leaveMulticast()
            // 持锁关闭 socket，唤醒阻塞中的 receive
            closeSocket()
        }
        recv?.interrupt()
        send?.interrupt()
        joinQuietly(recv, 500)
        joinQuietly(send, 500)
        // 清空尚未发送的 fanout 帧，避免停止后残留
        audioQueue.clear()
    }

    /** 关闭当前 socket 并置空引用；调用方需持有 lock。 */
    private fun closeSocket() {
        try {
            socket?.close()
        } catch (_: Throwable) {
        }
        socket = null
    }

    /** 启动失败回滚：清除运行标志并关闭 socket。 */
    private fun closeQuietly() {
        running = false
        closeSocket()
    }

    /**
     * 设置组播发送目标（探测包/组播音频使用）。
     * @param group IPv4 组地址按四字节打包为 Int：`(a shl 24) or (b shl 16) or (c shl 8) or d`
     * @param port 目标组播端口
     */
    fun setMulticastAddress(group: Int, port: Int) {
        multicastGroup = group
        multicastPort = port
    }

    /** 清除组播发送目标（仅复位发送目标地址，不影响已加入的接收组播组）。 */
    fun clearMulticastAddress() {
        multicastGroup = 0
        multicastPort = 0
    }

    /**
     * 设置首选组播网络接口（发送端组播出口与接收端加入组播组均优先使用该接口）。
     * - 传入 null 表示清除首选，恢复按接口名评分的局域网接口启发式选择；
     * - 当前 socket 已存在且 nif 非空时立即应用到 MulticastSocket.setNetworkInterface
     *   （失败仅记告警，不改变统计计数）；
     * - socket 尚未启动时仅保存，[start] 绑定时自动应用。
     */
    fun setMulticastInterface(nif: NetworkInterface?) {
        preferredInterface = nif
        if (nif == null) return
        val s = socket ?: return
        try {
            synchronized(lock) {
                // 持 lock 与 stop()/closeSocket 互斥；仅影响组播出口，已绑定 socket 可安全设置
                if (socket === s) s.networkInterface = nif
            }
        } catch (t: Throwable) {
            AppLog.w(TAG, "设置组播接口失败: ${t.message}")
        }
    }

    /**
     * 切换音频发送模式。
     * - [TransportMode.UNICAST]：sendLoop 走 fanoutTargets 逐目标单播；
     * - [TransportMode.MULTICAST]：存在活跃接收端（fanoutTargets 非空）且已配置组播目标时，
     *   sendLoop 只向组播目标发送一次；未配置组播地址时自动退回单播扇出，避免丢流；无活跃接收端时丢弃音频帧。
     * @return 端口未运行时返回 false 且不修改；否则记录模式并返回 true
     */
    fun setAudioTransport(mode: TransportMode): Boolean {
        if (!running || socket == null) return false
        audioTransport = mode
        return true
    }

    /**
     * 直接向当前组播目标发送一个数据报（探测包/组播音频），与其它发送共用 sendLock。
     * 参数非法或发送异常时返回 false；发送异常计入 sendErrors。
     */
    fun sendMulticast(data: ByteArray, length: Int): Boolean {
        val s = socket ?: return false
        val g = multicastGroup
        val p = multicastPort
        // 组地址/端口未配置或长度非法时直接失败
        if (g == 0 || p <= 0 || length <= 0 || length > data.size) return false
        // 截断到协议单数据报上限
        val len = length.coerceAtMost(MAX_DATAGRAM)
        return try {
            val addr = InetSocketAddress(multicastGroupToAddress(g), p)
            synchronized(sendLock) {
                s.send(DatagramPacket(data, 0, len, addr))
            }
            true
        } catch (t: Throwable) {
            _sendErrors.incrementAndGet()
            if (running) AppLog.w(TAG, "sendMulticast 失败: ${t.message}")
            false
        }
    }

    /**
     * 在已绑定的 socket 上加入组播组（接收端调用）。
     * 优先使用已注入的首选接口 [preferredInterface]；未指定时按接口名评分选取局域网 IPv4 接口
     * （[pickIpv4Interface]，优先 wlan/eth 等，避开 rmnet 等蜂窝/VPN 接口）；找不到时使用默认接口（null）。
     * 选中接口时同时将其设为组播出口（MulticastSocket.setNetworkInterface，失败仅告警）。
     * 加入失败记录日志并返回 false；重复加入同一组/端口幂等返回 true。
     */
    fun joinMulticast(group: Int, port: Int): Boolean {
        val s = socket ?: return false
        if (group == 0 || port <= 0) return false
        // 已加入同一组播组/端口：幂等成功
        if (joinedGroup == group && joinedPort == port) return true
        // 切换到其他组播组前先退出旧组，避免残留成员关系
        if (joinedGroup != 0) leaveMulticast()
        return try {
            val addr = InetSocketAddress(multicastGroupToAddress(group), port)
            val nif = preferredInterface ?: pickIpv4Interface()
            synchronized(lock) {
                if (nif != null) {
                    try {
                        // 固定组播出口接口，避免多网卡设备（如蜂窝优先）从其他接口发出组播
                        s.networkInterface = nif
                    } catch (t: Throwable) {
                        AppLog.w(TAG, "设置组播出口接口失败: ${t.message}")
                    }
                }
                // 记录实际使用的接口，leaveGroup 时必须传入同一接口
                s.joinGroup(addr, nif)
                joinedGroup = group
                joinedPort = port
                joinedInterface = nif
            }
            AppLog.i(TAG, "已加入组播组 ${multicastGroupToAddress(group).hostAddress}:$port 接口=${nif?.name ?: "默认"}")
            true
        } catch (t: Throwable) {
            AppLog.w(TAG, "加入组播组失败: ${t.message}")
            false
        }
    }

    /** 退出当前已加入的组播组；使用加入时记录的同一网络接口，可重复调用。 */
    fun leaveMulticast() {
        val g = joinedGroup
        val p = joinedPort
        val nif = joinedInterface
        if (g == 0 || p <= 0) return
        try {
            // socket 已关闭时无需调用 leaveGroup，直接进入 finally 复位本地成员状态
            val s = socket ?: return
            val addr = InetSocketAddress(multicastGroupToAddress(g), p)
            synchronized(lock) {
                if (nif != null) s.leaveGroup(addr, nif) else s.leaveGroup(addr, null)
            }
        } catch (t: Throwable) {
            AppLog.w(TAG, "退出组播组失败: ${t.message}")
        } finally {
            // 无论退出成功、异常还是 socket 已关闭，都清零本地成员状态
            joinedGroup = 0
            joinedPort = 0
            joinedInterface = null
        }
    }

    /** 同步发送（控制包/单播回复），线程安全。 */
    fun sendTo(data: ByteArray, length: Int, target: InetSocketAddress): Boolean {
        val s = socket ?: return false
        if (length <= 0 || length > data.size) return false
        // 截断到协议单数据报上限
        val len = length.coerceAtMost(MAX_DATAGRAM)
        return try {
            synchronized(sendLock) {
                s.send(DatagramPacket(data, 0, len, target))
            }
            true
        } catch (t: Throwable) {
            _sendErrors.incrementAndGet()
            if (running) AppLog.w(TAG, "sendTo ${target} 失败: ${t.message}")
            false
        }
    }

    /** 入队广播帧；队列满丢最旧并计 droppedFrames。 */
    fun enqueueFanout(data: ByteArray, length: Int): Boolean {
        if (length <= 0 || length > data.size || !running) return false
        val copy = data.copyOf(length.coerceAtMost(MAX_DATAGRAM))
        return try {
            // 队列满时循环丢弃最旧帧直到能放入新帧，并记录本次发生丢弃
            var dropped = false
            while (!audioQueue.offerLast(copy)) {
                if (audioQueue.pollFirst() != null) {
                    dropped = true
                } else {
                    break
                }
            }
            if (dropped) _droppedFrames.incrementAndGet()
            true
        } catch (t: Throwable) {
            false
        }
    }

    /** 接收循环：阻塞收包、拷贝有效数据后回调 onPacket；停止或 socket 关闭时退出，单包回调异常不终止循环。 */
    private fun receiveLoop(s: DatagramSocket) {
        // 复用同一接收缓冲，拷贝后再交给回调，避免下一轮收包覆盖数据
        val buf = ByteArray(MAX_DATAGRAM)
        while (running) {
            try {
                val dp = DatagramPacket(buf, buf.size)
                s.receive(dp)
                val len = dp.length
                val copy = buf.copyOf(len)
                val from = dp.socketAddress as? InetSocketAddress ?: continue
                _receivedPackets.incrementAndGet()
                try {
                    onPacket?.invoke(copy, len, from)
                } catch (t: Throwable) {
                    AppLog.e(TAG, "onPacket 异常: ${t.message}")
                }
            } catch (se: SocketException) {
                if (!running) break
            } catch (t: Throwable) {
                if (!running) break
                AppLog.w(TAG, "receiveLoop 异常: ${t.message}")
            }
        }
    }

    /**
     * 发送循环：限时轮询 fanout 队列。
     * - 每帧发送前先取 fanoutTargets 快照；无活跃目标（全部接收端已移除）时任何模式都直接丢弃该帧，
     *   避免源端在没有接收端时仍向组播组/单播发送音频；
     * - 有活跃目标且 MULTICAST、已配置组播目标：只向组播组发送一次；
     * - 否则（UNICAST，或 MULTICAST 未配置组播地址而回退）：逐目标单播扇出；
     * 停止时中断退出。
     */
    private fun sendLoop(s: DatagramSocket) {
        while (running) {
            try {
                // 限时等待下一帧，超时后回到循环检查 running
                val packet = audioQueue.pollFirst(20, TimeUnit.MILLISECONDS) ?: continue
                // 每帧发送前取目标快照；没有任何活跃接收端时该帧直接丢弃（组播与单播一致）
                val targets = fanoutTargets?.invoke() ?: emptyList()
                if (targets.isEmpty()) continue
                // 组播模式且已配置组播目标：单次发送到组播组
                if (audioTransport == TransportMode.MULTICAST && multicastGroup != 0 && multicastPort > 0) {
                    if (sendMulticast(packet, packet.size)) _fanoutFramesSent.incrementAndGet()
                    continue
                }
                var sentAny = false
                for (target in targets) {
                    try {
                        // 与 sendTo/sendMulticast 共用 sendLock，避免多线程并发操作同一 DatagramSocket
                        synchronized(sendLock) {
                            s.send(DatagramPacket(packet, 0, packet.size, target))
                        }
                        // 只要有一个目标发送成功，该帧即计为已 fanout 发送
                        sentAny = true
                    } catch (t: Throwable) {
                        _sendErrors.incrementAndGet()
                        if (!running) break
                    }
                }
                if (sentAny) _fanoutFramesSent.incrementAndGet()
            } catch (ie: InterruptedException) {
                if (!running) break
            } catch (t: Throwable) {
                if (!running) break
                AppLog.w(TAG, "sendLoop 异常: ${t.message}")
            }
        }
    }

    /** 端口号、数据报上限、缓冲/队列容量与工具方法。 */
    companion object {
        /** 日志标签。 */
        private const val TAG = "UdpPort"
        /** 音频/控制流默认 UDP 端口。 */
        const val AUDIO_PORT = 57421
        /** 发现协议默认 UDP 端口。 */
        const val DISCOVERY_PORT = UdpConstants.DISCOVERY_PORT
        /** 单个 UDP 数据报的最大字节数（收发缓冲按此尺寸分配）。 */
        const val MAX_DATAGRAM = UdpConstants.MAX_DATAGRAM
        /** socket 收发缓冲区大小（字节）：无损 5ms 档约 200 包/秒，放大缓冲吸收调度与接收抖动。 */
        private const val BUFFER_SIZE = 256 * 1024
        /** fanout 队列容量（帧）；满时丢最旧帧并计入 droppedFrames。 */
        private const val FANOUT_QUEUE_CAPACITY = 64

        /**
         * 将 IPv4 四字节打包的组地址 Int 转为 [InetAddress]。
         * @param group `(a shl 24) or (b shl 16) or (c shl 8) or d`
         */
        internal fun multicastGroupToAddress(group: Int): InetAddress = InetAddress.getByAddress(
            byteArrayOf(
                ((group ushr 24) and 0xFF).toByte(),
                ((group ushr 16) and 0xFF).toByte(),
                ((group ushr 8) and 0xFF).toByte(),
                (group and 0xFF).toByte(),
            ),
        )

        /** 局域网/Wi-Fi/热点/以太网类接口名前缀。 */
        private val LAN_INTERFACE_PREFIXES = listOf("wlan", "swlan", "ap", "softap", "wifi", "wi-fi", "eth", "en")

        /** 蜂窝/VPN/隧道等不应优先用于组播的接口名前缀（p2p 为 Wi-Fi Direct，同样降级）。 */
        private val DEPRIORITIZED_INTERFACE_PREFIXES =
            listOf("rmnet", "ccmni", "ppp", "tun", "tap", "radio", "dummy", "p2p")

        /** 局域网类接口得分。 */
        private const val SCORE_LAN = 10

        /** 蜂窝/VPN/隧道等接口得分。 */
        private const val SCORE_DEPRIORITIZED = -10

        /**
         * 按接口名计算组播优先级得分（名称转小写后按前缀匹配，结果确定可测）：
         * - 局域网/Wi-Fi/热点/以太网前缀（wlan、swlan、ap、softap、wifi、wi-fi、eth、en）得 +10；
         * - 蜂窝/VPN/隧道等前缀（rmnet、ccmni、ppp、tun、tap、radio、dummy、p2p）得 -10；
         * - 其他未知接口得 0。
         */
        internal fun interfaceScore(name: String): Int {
            val n = name.lowercase()
            return when {
                LAN_INTERFACE_PREFIXES.any { n.startsWith(it) } -> SCORE_LAN
                DEPRIORITIZED_INTERFACE_PREFIXES.any { n.startsWith(it) } -> SCORE_DEPRIORITIZED
                else -> 0
            }
        }

        /**
         * 选取用于组播的 IPv4 网络接口：过滤出 isUp、非回环且拥有 IPv4 地址的接口，
         * 再按 [interfaceScore] 取得分最高者（优先 wlan/eth 等局域网接口，避开 rmnet 等蜂窝/VPN 接口）；
         * 同分按系统枚举顺序取先出现者（严格大于才替换）；没有符合条件的接口时返回 null（使用默认接口）。
         */
        internal fun pickIpv4Interface(): NetworkInterface? {
            return try {
                val all = NetworkInterface.getNetworkInterfaces()?.toList() ?: return null
                var best: NetworkInterface? = null
                var bestScore = Int.MIN_VALUE
                for (nif in all) {
                    val eligible = try {
                        nif.isUp && !nif.isLoopback && nif.inetAddresses.toList().any { it is Inet4Address }
                    } catch (_: Throwable) {
                        false
                    }
                    if (!eligible) continue
                    val score = interfaceScore(nif.name)
                    if (score > bestScore) {
                        bestScore = score
                        best = nif
                    }
                }
                best
            } catch (_: Throwable) {
                null
            }
        }

        /** 限时 join 线程并吞掉异常；t 为 null 时直接返回。 */
        private fun joinQuietly(t: Thread?, ms: Long) {
            if (t == null) return
            try {
                t.join(ms)
            } catch (_: Throwable) {
            }
        }
    }
}
