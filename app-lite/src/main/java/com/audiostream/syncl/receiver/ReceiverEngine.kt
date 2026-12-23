package com.audiostream.syncl.receiver

import android.content.Context
import com.audiostream.minisync.core.AppLog
import com.audiostream.minisync.core.MonotonicClock
import com.audiostream.minisync.core.Protocol
import com.audiostream.minisync.core.ReceiverSession
import com.audiostream.minisync.core.TransportPolicy
import com.audiostream.syncl.playback.AudioPlayer
import com.audiostream.syncl.playback.ReceiverPlayback
import com.audiostream.syncl.transport.UdpPort
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.Locale

/**
 * 接收端编排（Android 侧，仅接收）：
 * 绑定 UDP 端口 → 创建 ReceiverSession 与 ReceiverPlayback → 控制线程每 20ms 驱动会话 tick
 * （握手重试、PING/PONG 时钟同步、每秒 STATS、超时重连）并周期发布状态到 ReceiverRuntime。
 * 不包含系统内录/编码/本机接管/角色切换逻辑，面向 Android 5.1（API 22）低配置设备。
 */
class ReceiverEngine(private val context: Context) {
    /** 会话运行标志，控制循环条件；@Volatile 保证跨线程可见。 */
    @Volatile private var running = false
    /** 音频/控制 UDP 端口。 */
    @Volatile private var udpPort: UdpPort? = null
    /** 接收端会话（协议状态机）。 */
    @Volatile private var receiverSession: ReceiverSession? = null
    /** 接收端播放调度与输出。 */
    @Volatile private var receiverPlayback: ReceiverPlayback? = null
    /** 播放回调上报的错误信息；空串表示正常。 */
    @Volatile private var playbackError: String = ""
    /** 启动时探测到的本机局域网 IPv4，用于状态展示。 */
    @Volatile private var cachedLocalIp: String = ""
    /** 最近一次启动的源端主机。 */
    @Volatile private var sourceHost: String = ""
    /** 最近一次启动的源端端口。 */
    @Volatile private var sourcePort: Int = Protocol.AUDIO_PORT
    /** 控制循环线程（守护线程）。 */
    private var controlThread: Thread? = null
    /** 上次发布状态快照的单调时间戳（微秒），用于限频。 */
    private var lastPublishUs = 0L

    /**
     * 启动接收会话：先停止旧会话，校验并解析源地址，绑定本地 UDP 端口（优先 57421，失败则临时端口），
     * 创建接收会话与播放管线并启动控制线程；任一步失败清理并发布“启动失败”状态。
     */
    @Synchronized
    fun startReceiver(host: String, port: Int, deviceId: ByteArray): Boolean {
        stopInternal()
        sourceHost = host
        sourcePort = port
        playbackError = ""
        cachedLocalIp = detectLocalIp()
        // 先校验参数再解析地址，避免非法输入进入网络层
        if (host.isBlank() || port !in 1..65535) {
            return failStart("源地址无效：$host:$port")
        }
        // 可能触发域名解析，调用方（Service worker 线程）需避免在主线程执行
        val addr = try {
            InetAddress.getByName(host)
        } catch (t: Throwable) {
            return failStart("无法解析源地址：$host")
        }

        // 优先绑定与发送端一致的音频端口；被占用时退化为临时端口，实际端口由 HELLO 上报给源端
        var udp = UdpPort(Protocol.AUDIO_PORT)
        if (!udp.start()) {
            AppLog.w(TAG, "接收端绑定 ${Protocol.AUDIO_PORT} 失败，改用临时端口")
            udp = UdpPort(0)
            if (!udp.start()) {
                return failStart("音频端口绑定失败")
            }
        }
        udpPort = udp
        val sourceAddr = InetSocketAddress(addr, port)
        // 首选组播接口：按到源地址的实际路由出口选取（纯 Java，兼容 Android 5.1 多网卡/热点场景），
        // 其次回退按接口名评分的局域网接口
        (interfaceForRoute(sourceAddr) ?: UdpPort.pickIpv4Interface())?.let { nif ->
            udp.setMulticastInterface(nif)
            AppLog.i(TAG, "接收端组播接口=${nif.name}")
        }
        val devId = deviceId
        // preferredDelayMs 传 0：初始延迟以源端 HELLO_ACK 下发的值为准
        val session = ReceiverSession(
            deviceId = devId,
            sourceAddr = sourceAddr,
            localPort = udp.localPort,
            send = { data, target -> udp.sendTo(data, data.size, target) },
            clock = { MonotonicClock.nowUs() },
            preferredDelayMs = 0,
            // 组播控制回调只做轻量 UDP 组播加入/离开，不反向获取引擎锁，避免锁顺序反转
            onMulticastControl = { join, group, groupPort ->
                if (join) udp.joinMulticast(group, groupPort) else udp.leaveMulticast()
            },
            // 旧机（Android 5.1）实测输出延迟可达上百毫秒：必须计入 STATS 建议延迟下限，
            // 否则发送端会把共享延迟 D 降到低于本机物理输出延迟，导致本机始终慢于其他接收端
            reportSinkLatencyInStats = true,
        )
        receiverSession = session
        // 收包统一转交接收会话处理（HELLO_ACK / PONG / AUDIO / SET_DELAY / MCAST_PROBE / SET_TRANSPORT）
        udp.onPacket = { data, len, from -> receiverSession?.onPacket(data, len, from) }

        // 播放层实时查询系统输出延迟，便于播放时间线补偿
        val playback = ReceiverPlayback(
            session,
            onError = { msg -> playbackError = msg },
            outputLatencyProvider = { AudioPlayer.queryOutputLatencyMs(context) },
        )
        receiverPlayback = playback
        // 先启动播放线程，再让会话开始握手/收包，避免早期音频帧无人消费
        playback.start()
        running = true
        session.start(MonotonicClock.nowUs())
        lastPublishUs = 0L
        controlThread = Thread({ controlLoop() }, "syncl-control").apply {
            isDaemon = true
            start()
        }
        AppLog.i(TAG, "接收端会话已启动：源=$host:$port 本地端口=${udp.localPort} 本机IP=$cachedLocalIp")
        publishReceiverStatus()
        return true
    }

    /** 停止当前会话（幂等）：释放全部资源并发布“未启动”状态；保留源地址与本机 IP 供界面展示。 */
    @Synchronized
    fun stop() {
        stopInternal()
        ReceiverRuntime.publish(
            ReceiverStatus(
                running = false,
                stateText = "未启动",
                host = sourceHost,
                port = sourcePort,
                localIp = cachedLocalIp,
                delayMs = 160,
            ),
        )
    }

    /**
     * 内部停止流程（调用方需持有对象锁）：先置 running=false 并中断/限时等待控制线程退出，
     * 再按 播放 → 接收会话 → UDP 顺序释放资源；引用先置空再停止，避免回调重入。
     */
    private fun stopInternal() {
        running = false
        val ct = controlThread
        controlThread = null
        try {
            ct?.interrupt()
            ct?.join(500)
        } catch (_: InterruptedException) {
        } catch (_: Throwable) {
        }
        val play = receiverPlayback
        receiverPlayback = null
        try {
            play?.stop()
        } catch (t: Throwable) {
            AppLog.w(TAG, "停止播放异常：${t.message}")
        }
        val rses = receiverSession
        receiverSession = null
        try {
            // 会话 stop 会通过 onMulticastControl 通知 UdpPort 离开组播组，因此需在 UDP 停止前执行
            rses?.stop()
        } catch (t: Throwable) {
            AppLog.w(TAG, "停止接收会话异常：${t.message}")
        }
        val udp = udpPort
        udpPort = null
        try {
            udp?.stop()
        } catch (t: Throwable) {
            AppLog.w(TAG, "停止 UDP 异常：${t.message}")
        }
        playbackError = ""
    }

    /** 启动失败统一收尾：停止已创建资源、记录日志并发布“启动失败”状态，始终返回 false。 */
    private fun failStart(message: String): Boolean {
        stopInternal()
        AppLog.e(TAG, message)
        ReceiverRuntime.publish(
            ReceiverStatus(
                running = false,
                stateText = "启动失败",
                message = message,
                host = sourceHost,
                port = sourcePort,
                localIp = cachedLocalIp,
                delayMs = 160,
            ),
        )
        return false
    }

    /** 控制线程主循环：约每 20ms 驱动一次会话 tick，约每 200ms 发布一次状态快照。 */
    private fun controlLoop() {
        while (running) {
            try {
                val now = MonotonicClock.nowUs()
                receiverSession?.onTick(now)
                if (now - lastPublishUs >= 200_000L) {
                    lastPublishUs = now
                    publishReceiverStatus()
                }
            } catch (t: Throwable) {
                AppLog.e(TAG, "控制循环异常：${t.message}")
            }
            try {
                Thread.sleep(20)
            } catch (ie: InterruptedException) {
                break
            }
        }
    }

    /** 汇总接收会话快照与播放同步误差，发布最新状态到 ReceiverRuntime（时钟未就绪时附加等待提示）。 */
    private fun publishReceiverStatus() {
        val ses = receiverSession ?: return
        val snap = ses.snapshot()
        val playback = receiverPlayback
        val connected = snap.state == ReceiverSession.State.CONNECTED
        // 已连接但时钟尚未收敛时，提示用户等待时钟同步
        val stateText = if (connected && !snap.clockReady) {
            "已连接 · 等待时钟同步"
        } else {
            snap.state.displayName
        }
        // 非强制单播策略且协商到组播组时才展示组播地址
        val showMulticast = snap.transportPolicy != TransportPolicy.UNICAST && snap.multicastGroup != 0
        ReceiverRuntime.publish(
            ReceiverStatus(
                running = running,
                stateText = stateText,
                message = playbackError,
                host = sourceHost,
                port = sourcePort,
                localIp = cachedLocalIp,
                delayMs = snap.delayMs,
                // ADPCM 兜底固定按 384 kbps 展示；其余按 HELLO_ACK 协商码率
                bitrateKbps = if (snap.isAdpcm) 384 else if (snap.bitrateKbps > 0) snap.bitrateKbps else 256,
                codecName = ses.codecName(),
                frameDurationMs = snap.frameDurationMs,
                isPcm = snap.isPcm,
                isAdpcm = snap.isAdpcm,
                transportPolicy = snap.transportPolicy,
                transportMode = snap.transportMode,
                multicastGroup = if (showMulticast) formatMulticastGroup(snap.multicastGroup) else "",
                multicastPort = if (snap.transportPolicy != TransportPolicy.UNICAST) snap.multicastPort else 0,
                rttMs = snap.rttMs,
                bufferedFrames = snap.bufferedFrames,
                e2eLatencyMs = if (connected) snap.delayMs.toLong() else 0L,
                syncErrorMs = playback?.averageAbsErrorUs()?.div(1000L) ?: 0L,
                receivedFrames = snap.receivedFrames,
                playedFrames = snap.playedFrames,
                lateFrames = snap.lateFrames,
                lossFrames = snap.lossFrames,
                underruns = snap.underruns,
                suggestedDelayMs = snap.lastSuggestedDelayMs,
                sessionId = snap.sessionId,
                peerId = snap.myPeerId,
            ),
        )
    }

    /** 将 IPv4 主机序 int 组地址格式化为 "a.b.c.d" 字符串；未派生（0）时返回空串。 */
    private fun formatMulticastGroup(group: Int): String =
        if (group == 0) "" else UdpPort.multicastGroupToAddress(group).hostAddress ?: ""

    /** 通过 UDP connect（不实际发包）查询到目标地址的路由出口本地 IPv4，并匹配对应网络接口。 */
    private fun interfaceForRoute(target: InetSocketAddress): NetworkInterface? {
        return try {
            DatagramSocket().use { probe ->
                probe.connect(target)
                val host = (probe.localAddress as? Inet4Address)?.hostAddress ?: return null
                findInterfaceWithIpv4(host)
            }
        } catch (t: Throwable) {
            AppLog.w(TAG, "解析到目标地址的路由接口失败：${t.message}")
            null
        }
    }

    /** 查找持有指定 IPv4 地址、处于 up 且非回环的网络接口。 */
    private fun findInterfaceWithIpv4(hostAddress: String): NetworkInterface? {
        return try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().firstOrNull { nif ->
                try {
                    nif.isUp && !nif.isLoopback && nif.inetAddresses.toList().any {
                        it is Inet4Address && it.hostAddress == hostAddress
                    }
                } catch (_: Throwable) {
                    false
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** 探测本机局域网 IPv4：遍历已启用且非回环网卡，优先站点本地（私有网段）地址，否则首个可用 IPv4。 */
    private fun detectLocalIp(): String {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .sortedByDescending { UdpPort.interfaceScore(it.name) }
            var fallback = ""
            for (nif in interfaces) {
                try {
                    if (!nif.isUp || nif.isLoopback) continue
                    for (addr in nif.inetAddresses) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val host = addr.hostAddress ?: continue
                            if (addr.isSiteLocalAddress) return host
                            if (fallback.isEmpty()) fallback = host
                        }
                    }
                } catch (_: Throwable) {
                }
            }
            fallback
        } catch (_: Throwable) {
            ""
        }
    }

    companion object {
        /** 日志标签。 */
        private const val TAG = "ReceiverEngine"
        /** 设备 ID 持久化使用的 SharedPreferences 文件名。 */
        private const val PREFS_DEVICE = "syncl_device"
        /** 设备 ID（32 位十六进制字符串）的键名。 */
        private const val KEY_DEVICE_ID = "device_id"

        /**
         * 读取或生成 16 字节设备 ID：优先解析 SharedPreferences 中保存的 32 位十六进制字符串，
         * 缺失或格式非法时用 SecureRandom 重新生成并持久化（保存失败也不影响本次使用）。
         * 源端用该 ID 识别同一接收端并复用槽位，因此同一设备需保持稳定。
         */
        fun loadOrCreateDeviceId(context: Context): ByteArray {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_DEVICE, Context.MODE_PRIVATE)
            val stored = prefs.getString(KEY_DEVICE_ID, null)
            if (stored != null && stored.length == 32) {
                val out = ByteArray(16)
                var ok = true
                for (i in 0 until 16) {
                    val v = stored.substring(i * 2, i * 2 + 2).toIntOrNull(16)
                    if (v == null) {
                        ok = false
                        break
                    }
                    out[i] = v.toByte()
                }
                if (ok) return out
            }
            // 首次启动或存档损坏：生成新的随机设备 ID 并写回（apply 异步落盘）
            val id = ByteArray(16)
            SecureRandom().nextBytes(id)
            val hex = id.joinToString("") { String.format(Locale.US, "%02x", it) }
            prefs.edit().putString(KEY_DEVICE_ID, hex).apply()
            return id
        }
    }
}
