package com.audiostream.syncl.transport

import com.audiostream.minisync.transport.UdpConstants
import com.audiostream.minisync.core.AppLog
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketException
import java.util.concurrent.atomic.AtomicLong

/**
 * 接收端音频/控制 UDP 端口（精简自原项目 UdpPort，仅保留接收端所需能力）：
 * - 单接收线程：收包拷贝后回调 onPacket（协议层再校验来源 IP/sessionId/peerId/dstId）；
 * - sendTo 同步发送控制包（HELLO/PING/STATS/MCAST_ACK），使用 sendLock 与其它发送互斥；
 * - MulticastSocket 支持按会话加入/离开组播组（仅接收，不向组播组发送）；
 * - 组播接口优先使用外部注入的首选局域网接口，否则按接口名评分选取，避开 rmnet 等蜂窝/VPN 接口。
 */
class UdpPort(private val bindPort: Int) {
    /** 保护 socket 与接收线程生命周期（start/stop）的互斥锁。 */
    private val lock = Any()
    /** 串行化底层 DatagramSocket.send。 */
    private val sendLock = Any()

    /** @Volatile 当前 socket；stop 时置 null，关闭 socket 可唤醒阻塞中的 receive。 */
    @Volatile private var socket: MulticastSocket? = null
    /** @Volatile 运行标志，控制接收线程退出。 */
    @Volatile private var running = false
    /** 接收线程（daemon）；仅在 lock 内读写。 */
    private var recvThread: Thread? = null

    /** 当前已加入的组播组地址；0 表示未加入。 */
    @Volatile private var joinedGroup: Int = 0
    /** 当前已加入的组播端口。 */
    @Volatile private var joinedPort: Int = 0
    /** 加入组播组时实际使用的网络接口；leaveGroup 必须传入同一接口，null 表示默认接口。 */
    @Volatile private var joinedInterface: NetworkInterface? = null
    /** 首选组播网络接口（由 ReceiverEngine 按到源地址的路由接口或局域网接口评分注入）。 */
    @Volatile private var preferredInterface: NetworkInterface? = null

    /** 实际绑定端口；-1 表示未绑定（bindPort 为 0 时由系统分配临时端口）。 */
    @Volatile var localPort: Int = -1
        private set

    /** 收包回调（拷贝后的数据、有效长度、来源地址）；在接收线程执行，@Volatile 支持热替换。 */
    @Volatile var onPacket: ((ByteArray, Int, InetSocketAddress) -> Unit)? = null

    /** 已接收数据报累计数（原子累加）。 */
    private val _receivedPackets = AtomicLong(0)
    /** 发送失败累计次数（原子累加）。 */
    private val _sendErrors = AtomicLong(0)

    /** 已接收数据报累计数。 */
    val receivedPackets: Long get() = _receivedPackets.get()
    /** 发送失败累计次数。 */
    val sendErrors: Long get() = _sendErrors.get()

    /** 绑定端口并启动接收线程；重复调用幂等，失败清理并返回 false。 */
    fun start(): Boolean {
        synchronized(lock) {
            if (running) return true
            return try {
                // 使用无参绑定构造 MulticastSocket，再自行设置复用/广播后 bind
                val s = MulticastSocket(null)
                s.reuseAddress = true
                // 组播 TTL 固定为 1（仅本网段可达）；设置失败不影响绑定流程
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
                // 启动前已指定首选组播接口时立即应用（失败仅告警，不影响启动）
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
                // 接收线程使用独立 daemon 线程
                recvThread = Thread({ receiveLoop(s) }, "syncl-udp-recv-$localPort").also {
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

    /** 停止接收线程、离开组播组、关闭 socket；join 线程限时等待，可重复调用。 */
    fun stop() {
        val recv: Thread?
        synchronized(lock) {
            if (!running && socket == null) return
            running = false
            recv = recvThread
            recvThread = null
            // 关闭 socket 前先退出已加入的组播组，避免残留组播成员关系
            leaveMulticast()
            // 持锁关闭 socket，唤醒阻塞中的 receive
            try {
                socket?.close()
            } catch (_: Throwable) {
            }
            socket = null
        }
        recv?.interrupt()
        joinQuietly(recv, 500)
    }

    /** 启动失败回滚：清除运行标志并关闭 socket。 */
    private fun closeQuietly() {
        running = false
        try {
            socket?.close()
        } catch (_: Throwable) {
        }
        socket = null
    }

    /** 设置首选组播网络接口；socket 已存在时立即应用（失败仅记告警）。 */
    fun setMulticastInterface(nif: NetworkInterface?) {
        preferredInterface = nif
        if (nif == null) return
        val s = socket ?: return
        try {
            synchronized(lock) {
                if (socket === s) s.networkInterface = nif
            }
        } catch (t: Throwable) {
            AppLog.w(TAG, "设置组播接口失败: ${t.message}")
        }
    }

    /**
     * 在已绑定的 socket 上加入组播组（接收端在收到 HELLO_ACK 或 SET_TRANSPORT(MULTICAST) 时调用）。
     * 优先使用已注入的首选接口；未指定时按接口名评分选取局域网 IPv4 接口；重复加入同一组幂等返回 true。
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
                        // 固定组播接口，避免多网卡设备从其他接口加入/接收组播
                        s.networkInterface = nif
                    } catch (t: Throwable) {
                        AppLog.w(TAG, "设置组播接口失败: ${t.message}")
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
            joinedGroup = 0
            joinedPort = 0
            joinedInterface = null
        }
    }

    /** 同步发送（控制包/单播回复），线程安全。 */
    fun sendTo(data: ByteArray, length: Int, target: InetSocketAddress): Boolean {
        val s = socket ?: return false
        if (length <= 0 || length > data.size) return false
        val len = length.coerceAtMost(MAX_DATAGRAM)
        return try {
            synchronized(sendLock) {
                s.send(DatagramPacket(data, 0, len, target))
            }
            true
        } catch (t: Throwable) {
            _sendErrors.incrementAndGet()
            if (running) AppLog.w(TAG, "sendTo $target 失败: ${t.message}")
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

        /** 按接口名计算组播优先级得分（名称转小写后按前缀匹配，结果确定可测）。 */
        internal fun interfaceScore(name: String): Int {
            val n = name.lowercase()
            return when {
                LAN_INTERFACE_PREFIXES.any { n.startsWith(it) } -> SCORE_LAN
                DEPRIORITIZED_INTERFACE_PREFIXES.any { n.startsWith(it) } -> SCORE_DEPRIORITIZED
                else -> 0
            }
        }

        /** 选取用于组播的 IPv4 网络接口：过滤 up、非回环、含 IPv4 的接口，按 interfaceScore 取最高分。 */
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
