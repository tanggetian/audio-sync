package com.audiostream.minisync.core

import android.content.Context
import android.media.AudioFormat
import android.media.projection.MediaProjection
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import com.audiostream.minisync.capture.SystemAudioCapture
import com.audiostream.minisync.codec.AudioCodec
import com.audiostream.minisync.playback.AudioPlayer
import com.audiostream.minisync.playback.ReceiverPlayback
import com.audiostream.minisync.service.SyncRuntime
import com.audiostream.minisync.source.SourcePipeline
import com.audiostream.minisync.takeover.SourceMonitor
import com.audiostream.minisync.transport.DiscoveryPort
import com.audiostream.minisync.transport.UdpPort
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong

/**
 * Android 侧编排：绑定端口/会话/管线/播放/接管，维护控制线程并周期性发布 SyncStatus。
 *
 * 生命周期方法（[startSource] / [startReceiver] / [stop]）均为 @Synchronized，互斥执行；
 * 控制线程与回调线程（UDP 收包、采集回调）在无锁状态下并发运行，通过 @Volatile 字段读取当前会话引用。
 * 会话启停由 SyncService 的后台 worker 调用，避免阻塞主线程。
 */
class SyncEngine(private val context: Context) {
    /** 会话运行标志，控制循环的条件；@Volatile 保证主线程与控制线程之间的可见性。 */
    @Volatile private var running = false
    /** 当前活动角色，决定控制循环驱动源端还是接收端会话。 */
    @Volatile private var role = SyncRole.SOURCE
    /** 音频/控制 UDP 端口。 */
    @Volatile private var udpPort: UdpPort? = null
    /** 发现端口；绑定失败时为 null（仅自动发现不可用，不影响手动连接）。 */
    @Volatile private var discoveryPort: DiscoveryPort? = null
    /** 源端会话（发送端角色下非空）。 */
    @Volatile private var sourceSession: SourceSession? = null
    /** 源端采集→编码→发送管线。 */
    @Volatile private var sourcePipeline: SourcePipeline? = null
    /** 源端“接管本机发声”监控器（检测本机其他音频播放并静音）。 */
    @Volatile private var sourceMonitor: SourceMonitor? = null
    /** 系统音频采集器（依赖 MediaProjection）。 */
    @Volatile private var audioCapture: SystemAudioCapture? = null
    /** 接收端会话（接收端角色下非空）。 */
    @Volatile private var receiverSession: ReceiverSession? = null
    /** 接收端播放调度与输出。 */
    @Volatile private var receiverPlayback: ReceiverPlayback? = null
    /** 播放回调上报的错误信息，由状态发布带到 UI。 */
    @Volatile private var playbackError: String = ""
    /** 采集回调上报的错误信息，由状态发布带到 UI。 */
    @Volatile private var captureError: String = ""
    /** 启动时探测到的本机局域网 IPv4，用于状态展示。 */
    @Volatile private var cachedLocalIp: String = ""
    /** 截断后的本机设备名，用于 BEACON 与发现展示。 */
    @Volatile private var deviceName: String = "Android"
    /** 源端当前音质档位（供状态发布展示）；每次启动覆盖、停止时复位。 */
    @Volatile private var sourceQuality: AudioQuality = AudioQuality.DEFAULT

    /** 控制循环线程（守护线程 "SyncControl"）。 */
    private var controlThread: Thread? = null
    /** BEACON 包序号计数器（广播线程递增）。 */
    private val beaconSeq = AtomicLong(0)
    /** 上次广播 BEACON 的单调时间戳（微秒），用于限频。 */
    private var lastBeaconUs = 0L
    /** 上次发布状态快照的单调时间戳（微秒），用于限频。 */
    private var lastPublishUs = 0L

    /**
     * 启动发送端会话：先停止既有会话，再依次启动 UDP 端口、发现端口、源端会话、编码管线、
     * 接管监控与系统音频采集，最后启动控制线程并发布初始状态。
     * 任一步失败都会通过 [failStart] 释放资源、发布“启动失败”状态并返回 false。
     *
     * @param quality 音质档位（决定编码器、码率与帧时长）
     * @param transportPolicy 传输策略（自动/强制组播/强制单播）
     */
    @Synchronized
    fun startSource(
        projection: MediaProjection,
        deviceName: String,
        quality: AudioQuality = AudioQuality.DEFAULT,
        transportPolicy: TransportPolicy = TransportPolicy.DEFAULT,
    ): Boolean {
        // @Synchronized 保证与 stop/startReceiver 互斥，先回收可能存在的旧会话
        stopInternal()
        role = SyncRole.SOURCE
        sourceQuality = quality
        captureError = ""
        cachedLocalIp = detectLocalIp()
        // 设备名按 BEACON 名称上限截断，空名时回退到机型或 "Android"
        this.deviceName = DiscoveryCodec.truncateUtf8(
            deviceName.ifBlank { Build.MODEL?.ifBlank { "Android" } ?: "Android" },
            DiscoveryCodec.MAX_NAME_BYTES,
        ).ifBlank { "Android" }

        val udp = UdpPort(UdpPort.AUDIO_PORT)
        // 音频端口绑定失败属于致命错误，直接进入失败收尾
        if (!udp.start()) {
            return failStart(SyncRole.SOURCE, "音频端口 ${UdpPort.AUDIO_PORT} 绑定失败")
        }
        udpPort = udp
        // 首选组播接口：活动网络为 Wi-Fi/以太网时绑定其接口，避免手机开启移动数据时组播走蜂窝接口
        preferredMulticastInterface()?.let { udp.setMulticastInterface(it) }

        val disc = DiscoveryPort(UdpPort.DISCOVERY_PORT)
        // 发现端口绑定失败不阻塞启动，仅记录告警（自动发现不可用，仍可手动连接）
        if (disc.start()) {
            discoveryPort = disc
        } else {
            AppLog.w(TAG, "发现端口 ${UdpPort.DISCOVERY_PORT} 绑定失败，自动发现不可用（不影响手动连接）")
        }

        // 注入单调时钟与 UDP 发送函数：SourceSession 不直接持有传输细节，便于纯逻辑单测；
        // 同时传入音质档位与传输策略，组播探测包通过 udp.sendMulticast 发送
        val session = SourceSession(
            sessionId = SourceSession.newSessionId(),
            deviceName = this.deviceName,
            clock = { MonotonicClock.nowUs() },
            send = { data, target -> udp.sendTo(data, data.size, target) },
            quality = quality,
            transportPolicy = transportPolicy,
            sendMulticast = { data -> udp.sendMulticast(data, data.size) },
        )
        // 非强制单播策略：预先配置组播目标地址，供会话发送组播探测与组播音频
        if (transportPolicy != TransportPolicy.UNICAST) {
            udp.setMulticastAddress(session.multicastGroupId(), session.multicastPort())
        }
        sourceSession = session
        // 发送目标与收包回调都通过 lambda 动态读取当前会话引用，避免会话替换后仍发往旧目标
        udp.fanoutTargets = { sourceSession?.activeTargets() ?: emptyList() }
        udp.onPacket = { data, len, from -> handleAudioPortPacket(data, len, from) }
        disc.onPacket = { data, len, from ->
            // 只响应 PROBE：若对本机广播回环回来的 BEACON 也回复，会形成无限自回环风暴
            val pkt = Packet.decode(data, 0, len)
            if (pkt?.type == PacketType.PROBE) replyBeacon(from)
        }

        // 编码管线：48kHz 双声道，码率按音质档位构造（无损档 1536kbps，PCM 子帧 5ms；
        // 其余档位优先 Opus 并按档位码率编码，失败回退 ADPCM），按 20ms 采集帧编码后交给 UDP 扇出
        val sourceFormat = AudioCodec.Format(48_000, 2, quality.bitrateKbps * 1000, 20)
        val pipeline = SourcePipeline(session, udp, sourceFormat, quality)
        sourcePipeline = pipeline
        if (!pipeline.start()) {
            return failStart(SyncRole.SOURCE, "编码管线启动失败")
        }

        // 接管监控按源端会话当前延迟进行比对，延迟变化时实时生效
        val monitor = SourceMonitor(
            context = context.applicationContext,
            sampleRate = 48_000,
            frameDurationMs = 20,
            scheduleDelayUs = { sourceSession?.currentDelayUs() ?: 160_000L },
        )
        sourceMonitor = monitor
        monitor.start()

        // 系统音频采集：错误通过回调写入 captureError，由状态发布带给 UI
        val capture = SystemAudioCapture(
            48_000,
            AudioFormat.CHANNEL_IN_STEREO,
            20,
            onError = { msg -> captureError = msg },
        )
        audioCapture = capture
        // 采集回调运行在音频线程：管线与监控各自独立 try/catch，单边异常不影响另一边
        val listener = SystemAudioCapture.FrameListener { data, size, ts, _ ->
            try {
                sourcePipeline?.onCapturedFrame(data, size, ts)
            } catch (t: Throwable) {
                AppLog.w(TAG, "管线采集回调异常：${t.message}")
            }
            try {
                sourceMonitor?.onCapturedFrame(data, size, ts)
            } catch (t: Throwable) {
                AppLog.w(TAG, "监控采集回调异常：${t.message}")
            }
        }
        if (!capture.start(projection, listener)) {
            return failStart(SyncRole.SOURCE, capture.lastError.ifBlank { "系统音频采集启动失败" })
        }

        // 所有组件就绪后才置运行标志并启动控制线程
        running = true
        lastBeaconUs = 0L
        lastPublishUs = 0L
        // 立即广播一次 BEACON，缩短接收端首次发现等待时间
        try {
            broadcastBeacon(MonotonicClock.nowUs())
        } catch (t: Throwable) {
            AppLog.w(TAG, "首次广播 BEACON 失败：${t.message}")
        }
        // 控制线程设为守护线程，避免进程退出时被非守护线程阻塞
        controlThread = Thread({ controlLoop() }, "SyncControl").apply {
            isDaemon = true
            start()
        }
        AppLog.i(TAG, "源端会话已启动：sessionId=${session.sessionId} 端口=${udp.localPort} 本机IP=$cachedLocalIp 设备名=${this.deviceName}")
        publishSourceStatus()
        return true
    }

    /**
     * 启动接收端会话：先停止既有会话，校验并解析源地址后绑定本地 UDP 端口（优先固定端口，
     * 失败则回退临时端口），创建接收会话与播放调度并启动控制线程。
     * 失败时通过 [failStart] 清理并返回 false。
     */
    @Synchronized
    fun startReceiver(host: String, port: Int, deviceName: String): Boolean {
        stopInternal()
        role = SyncRole.RECEIVER
        cachedLocalIp = detectLocalIp()
        this.deviceName = deviceName.ifBlank { Build.MODEL?.ifBlank { "Android" } ?: "Android" }
        // 先校验参数再解析地址，避免非法输入进入网络层
        if (host.isBlank() || port !in 1..65535) {
            return failStart(SyncRole.RECEIVER, "源地址无效：$host:$port")
        }
        // 注意：此处可能触发域名解析，调用方（SyncService worker 线程）需避免在主线程执行
        val addr = try {
            InetAddress.getByName(host)
        } catch (t: Throwable) {
            return failStart(SyncRole.RECEIVER, "无法解析源地址：$host")
        }

        // 优先绑定与源端一致的音频端口；被占用时退化为临时端口，实际端口由 HELLO 上报给源端
        var udp = UdpPort(UdpPort.AUDIO_PORT)
        if (!udp.start()) {
            AppLog.w(TAG, "接收端绑定 ${UdpPort.AUDIO_PORT} 失败，改用临时端口")
            udp = UdpPort(0)
            if (!udp.start()) {
                return failStart(SyncRole.RECEIVER, "音频端口绑定失败")
            }
        }
        udpPort = udp
        val sourceAddr = InetSocketAddress(addr, port)
        // 首选组播接口：优先按到源地址的实际路由出口选取（兼容双 Wi-Fi/多网卡/蜂窝共存），
        // 其次回退活动 Wi-Fi/以太网或局域网名称评分；在接收会话创建与加入组播组之前应用
        (interfaceForRoute(sourceAddr) ?: preferredMulticastInterface())?.let { nif ->
            udp.setMulticastInterface(nif)
            AppLog.i(TAG, "接收端首选组播接口=${nif.name}")
        }
        val devId = loadOrCreateDeviceId()
        // preferredDelayMs 传 0：初始延迟以源端 HELLO_ACK 下发的值为准
        val session = ReceiverSession(
            deviceId = devId,
            sourceAddr = sourceAddr,
            localPort = udp.localPort,
            send = { data, target -> udp.sendTo(data, data.size, target) },
            clock = { MonotonicClock.nowUs() },
            preferredDelayMs = 0,
            // 组播控制回调：在 ReceiverSession 监视器内触发，只做轻量 UDP 组播加入/离开，
            // 不回调 ReceiverSession 也不获取 SyncEngine 锁，避免锁顺序反转
            onMulticastControl = { join, group, groupPort ->
                if (join) udp.joinMulticast(group, groupPort) else udp.leaveMulticast()
            },
        )
        receiverSession = session
        playbackError = ""
        // 收包统一转交接收会话处理（HELLO_ACK / PONG / AUDIO / SET_DELAY / STATS 等）
        udp.onPacket = { data, len, from -> receiverSession?.onPacket(data, len, from) }

        // 播放层通过提供者实时查询系统输出延迟，便于播放时间线补偿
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
        controlThread = Thread({ controlLoop() }, "SyncControl").apply {
            isDaemon = true
            start()
        }
        AppLog.i(TAG, "接收端会话已启动：源=$host:$port 本地端口=${udp.localPort} 本机IP=$cachedLocalIp")
        publishReceiverStatus()
        return true
    }

    /** 停止当前会话（幂等）：释放全部资源并发布“未启动”状态；保留当前角色与本机 IP 供 UI 展示。 */
    @Synchronized
    fun stop() {
        val r = role
        stopInternal()
        // 停止后仍保留角色与本地 IP，界面不会出现空白
        SyncRuntime.publish(
            SyncStatus(
                role = r,
                running = false,
                stateText = "未启动",
                message = "",
                localIp = cachedLocalIp,
                delayMs = 160,
            ),
        )
    }

    /**
     * 内部停止流程（调用方需持有本对象锁）：先置 running=false 并中断/限时等待控制线程退出，
     * 再按 采集→监控→管线→播放→接收会话→UDP→发现端口 的顺序释放资源。
     * 每一步独立 try/catch，单步异常不影响后续释放；引用先置空再停止，避免回调重入。
     */
    private fun stopInternal() {
        running = false
        // 先取走引用并中断控制线程，随后继续清理其余资源
        val ct = controlThread
        controlThread = null
        try {
            ct?.interrupt()
            // 限时 join：控制循环睡眠间隔很短，通常可立即退出；超时也不阻塞停止流程
            ct?.join(500)
        } catch (_: InterruptedException) {
        } catch (_: Throwable) {
        }
        val cap = audioCapture
        audioCapture = null
        try { cap?.stop() } catch (t: Throwable) { AppLog.w(TAG, "停止采集异常：${t.message}") }
        val mon = sourceMonitor
        sourceMonitor = null
        try { mon?.stop() } catch (t: Throwable) { AppLog.w(TAG, "停止接管异常：${t.message}") }
        val pipe = sourcePipeline
        sourcePipeline = null
        try { pipe?.stop() } catch (t: Throwable) { AppLog.w(TAG, "停止管线异常：${t.message}") }
        val play = receiverPlayback
        receiverPlayback = null
        try { play?.stop() } catch (t: Throwable) { AppLog.w(TAG, "停止播放异常：${t.message}") }
        val rses = receiverSession
        receiverSession = null
        try { rses?.stop() } catch (t: Throwable) { AppLog.w(TAG, "停止接收会话异常：${t.message}") }
        val udp = udpPort
        udpPort = null
        try { udp?.stop() } catch (t: Throwable) { AppLog.w(TAG, "停止 UDP 异常：${t.message}") }
        val disc = discoveryPort
        discoveryPort = null
        try { disc?.stop() } catch (t: Throwable) { AppLog.w(TAG, "停止发现端口异常：${t.message}") }
        sourceSession = null
        sourceQuality = AudioQuality.DEFAULT
        playbackError = ""
        captureError = ""
    }

    /** 启动失败统一收尾：停止已创建的资源、记录错误日志并发布“启动失败”状态，始终返回 false。 */
    private fun failStart(targetRole: SyncRole, message: String): Boolean {
        stopInternal()
        AppLog.e(TAG, message)
        SyncRuntime.publish(
            SyncStatus(
                role = targetRole,
                running = false,
                stateText = "启动失败",
                message = message,
                localIp = cachedLocalIp,
                delayMs = 160,
            ),
        )
        return false
    }

    /**
     * 控制线程主循环：约每 20ms 驱动一次会话 tick（源端同时按固定周期广播 BEACON），
     * 并按固定周期发布状态快照；单轮异常只记录日志不退出，仅在 running 被置 false 或线程被中断时结束。
     */
    private fun controlLoop() {
        while (running) {
            try {
                val now = MonotonicClock.nowUs()
                if (role == SyncRole.SOURCE) {
                    // 源端：驱动会话超时/统计/自适应延迟等定时逻辑，并周期性广播 BEACON
                    val ses = sourceSession
                    ses?.onTick(now)
                    // 将会话当前传输方式同步到 UDP 发送线程；onTick 内可能完成组播探测/回退切换，紧随其后生效
                    if (ses != null) udpPort?.setAudioTransport(ses.transportMode())
                    if (now - lastBeaconUs >= 1_000_000L) {
                        lastBeaconUs = now
                        broadcastBeacon(now)
                    }
                } else {
                    // 接收端：驱动握手重试、心跳、统计上报等定时逻辑
                    receiverSession?.onTick(now)
                }
                // 状态发布限频，避免高频写入 StateFlow 触发过多 UI 重组
                if (now - lastPublishUs >= 200_000L) {
                    lastPublishUs = now
                    if (role == SyncRole.SOURCE) publishSourceStatus() else publishReceiverStatus()
                }
            } catch (t: Throwable) {
                AppLog.e(TAG, "控制循环异常：${t.message}")
            }
            try {
                // 轮询间隔；被 interrupt 时跳出循环，便于 stopInternal 快速回收
                Thread.sleep(20)
            } catch (ie: InterruptedException) {
                break
            }
        }
    }

    /** 音频端口收包分发：识别到 PROBE 时单播回复 BEACON，其余包交给源端会话处理。 */
    private fun handleAudioPortPacket(data: ByteArray, length: Int, from: InetSocketAddress) {
        val pkt = Packet.decode(data, 0, length)
        if (pkt?.type == PacketType.PROBE) {
            replyBeacon(from)
            return
        }
        sourceSession?.onPacket(data, length, from)
    }

    /** 向探测方单播当前 BEACON；发现端口未就绪时直接忽略。 */
    private fun replyBeacon(from: InetSocketAddress) {
        val p = discoveryPort ?: return
        val bytes = buildBeacon(MonotonicClock.nowUs())
        if (bytes.isEmpty()) return
        try {
            p.sendTo(bytes, bytes.size, InetSocketAddress(from.address, from.port))
        } catch (t: Throwable) {
            AppLog.w(TAG, "单播回复 BEACON 失败：${t.message}")
        }
    }

    /** 向局域网广播 BEACON；发现端口未就绪时直接忽略。 */
    private fun broadcastBeacon(nowUs: Long) {
        val p = discoveryPort ?: return
        val bytes = buildBeacon(nowUs)
        if (bytes.isEmpty()) return
        try {
            p.sendBroadcast(bytes, bytes.size)
        } catch (t: Throwable) {
            AppLog.w(TAG, "广播 BEACON 失败：${t.message}")
        }
    }

    /** 构造 BEACON 包：携带实际绑定的音频端口与设备名，sessionId/序号取当前源端会话信息。 */
    private fun buildBeacon(nowUs: Long): ByteArray {
        val ses = sourceSession ?: return ByteArray(0)
        // 若尚未拿到有效本地端口，则回退为协议默认音频端口
        val audioPort = udpPort?.localPort?.takeIf { it > 0 } ?: UdpPort.AUDIO_PORT
        val payload = DiscoveryCodec.encodeBeaconPayload(audioPort, deviceName)
        return Packet(
            type = PacketType.BEACON,
            sessionId = ses.sessionId,
            peerId = Protocol.SOURCE_PEER_ID,
            dstId = Protocol.BROADCAST_ID,
            seq = beaconSeq.getAndIncrement(),
            timestampUs = nowUs,
            payload = payload,
        ).encode()
    }

    /** 将 IPv4 主机序 int 组地址格式化为 "a.b.c.d" 字符串；未派生（0）时返回空串。 */
    private fun formatMulticastGroup(group: Int): String =
        if (group == 0) "" else UdpPort.multicastGroupToAddress(group).hostAddress ?: ""

    /** 汇总源端会话快照、编码管线、接管监控与 UDP 丢包计数，发布最新状态到 SyncRuntime。 */
    private fun publishSourceStatus() {
        val ses = sourceSession ?: return
        val snap = ses.snapshot()
        val pipe = sourcePipeline
        val mon = sourceMonitor
        // 非强制单播策略且已派生组播组时才对外展示组播地址
        val showMulticast = snap.transportPolicy != TransportPolicy.UNICAST && snap.multicastGroup != 0
        SyncRuntime.publish(
            SyncStatus(
                role = SyncRole.SOURCE,
                running = running,
                stateText = if (running) "已启动 · 接收端 ${snap.receiverCount}" else "未启动",
                message = captureError,
                receiverCount = snap.receiverCount,
                delayMs = snap.delayMs,
                bitrateKbps = pipe?.bitrateKbps ?: 0,
                codecName = pipe?.codecName ?: "",
                sentFrames = pipe?.encodedFrames ?: 0L,
                droppedFrames = (pipe?.droppedFrames ?: 0L) + (udpPort?.droppedFrames ?: 0L),
                takeoverStatus = mon?.status?.displayName ?: "",
                localIp = cachedLocalIp,
                e2eLatencyMs = snap.delayMs.toLong(),
                isAdpcm = pipe?.isAdpcm ?: false,
                quality = sourceQuality,
                // 优先取编码管线实际帧时长（PCM 5ms / 其余 20ms），管线未就绪时回退会话快照
                frameDurationMs = pipe?.frameDurationMs ?: snap.frameDurationMs,
                isPcm = pipe?.isPcm ?: (snap.audioFormat == HelloAckPayload.FORMAT_PCM),
                transportPolicy = snap.transportPolicy,
                transportMode = snap.transportMode,
                transportFallback = snap.transportFallback,
                multicastGroup = if (showMulticast) formatMulticastGroup(snap.multicastGroup) else "",
                multicastPort = if (snap.transportPolicy != TransportPolicy.UNICAST) snap.multicastPort else 0,
                peers = snap.peers.map { p ->
                    SyncStatus.PeerStatus(
                        peerId = p.peerId,
                        address = "${p.address.address?.hostAddress ?: ""}:${p.address.port}",
                        rttMs = p.rttMs,
                        lossFrames = p.lossFrames,
                        lateFrames = p.lateFrames,
                        bufferedFrames = p.bufferedFrames,
                        multicastRxFrames = p.multicastRxFrames,
                        mcastConfirmed = p.mcastConfirmed,
                    )
                },
            ),
        )
    }

    /** 汇总接收端会话快照与播放同步误差，发布最新状态到 SyncRuntime（时钟未就绪时附加等待提示）。 */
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
        // 源端 HELLO_ACK 只传格式/帧时长/码率、不传档位枚举：接收端按 PCM 标记与码率尽力推断档位（仅展示用）
        val quality = if (snap.isPcm) {
            AudioQuality.LOSSLESS
        } else {
            AudioQuality.entries.firstOrNull { !it.isPcm && it.bitrateKbps == snap.bitrateKbps }
                ?: AudioQuality.DEFAULT
        }
        // 非强制单播策略且协商到组播组时才对外展示组播地址
        val showMulticast = snap.transportPolicy != TransportPolicy.UNICAST && snap.multicastGroup != 0
        SyncRuntime.publish(
            SyncStatus(
                role = SyncRole.RECEIVER,
                running = running,
                stateText = stateText,
                message = playbackError,
                delayMs = snap.delayMs,
                // ADPCM 兜底固定按 384 kbps 展示（与发送端/README 的 ADPCM · 384 kbps 一致）；其余按 HELLO_ACK 协商码率
                bitrateKbps = if (snap.isAdpcm) 384 else if (snap.bitrateKbps > 0) snap.bitrateKbps else 256,
                codecName = ses.codecName(),
                localIp = cachedLocalIp,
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
                isAdpcm = snap.isAdpcm,
                quality = quality,
                frameDurationMs = snap.frameDurationMs,
                isPcm = snap.isPcm,
                transportPolicy = snap.transportPolicy,
                transportMode = snap.transportMode,
                // 接收端快照没有组播回退标志（回退由源端统计），此处固定 false
                transportFallback = false,
                multicastGroup = if (showMulticast) formatMulticastGroup(snap.multicastGroup) else "",
                multicastPort = if (snap.transportPolicy != TransportPolicy.UNICAST) snap.multicastPort else 0,
            ),
        )
    }

    /**
     * 读取或生成 16 字节设备 ID：优先解析 SharedPreferences 中保存的 32 位十六进制字符串，
     * 缺失或格式非法时用 SecureRandom 重新生成并持久化（保存失败也不影响本次使用）。
     */
    private fun loadOrCreateDeviceId(): ByteArray {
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
        val hex = id.joinToString("") { "%02x".format(it) }
        prefs.edit().putString(KEY_DEVICE_ID, hex).apply()
        return id
    }

    /**
     * 查询当前活动网络的首选组播接口：优先活动网络为 Wi-Fi/以太网时的接口；
     * 否则回退到持有本机局域网 IP 的接口（覆盖无互联网 Wi-Fi/热点场景）；
     * 均不可用时返回 null，交由 UdpPort 的局域网名称启发式选择。任何异常记录告警并返回 null。
     */
    private fun preferredMulticastInterface(): NetworkInterface? {
        try {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val active = cm?.activeNetwork
            if (cm != null && active != null) {
                val caps = cm.getNetworkCapabilities(active)
                if (caps != null &&
                    (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
                ) {
                    val name = cm.getLinkProperties(active)?.interfaceName
                    val nif = if (name.isNullOrBlank()) null else NetworkInterface.getByName(name)
                    // 接口切换中可能尚未 up 或暂时没有 IPv4：继续尝试后续回退
                    if (nif != null && isUsableIpv4Interface(nif)) return nif
                }
            }
        } catch (t: Throwable) {
            AppLog.w(TAG, "查询活动网络组播接口失败：${t.message}")
        }
        // 活动网络是蜂窝或无法判定时，按本机检测到的局域网 IP 反查持有该地址的接口
        if (cachedLocalIp.isNotBlank()) {
            findInterfaceWithIpv4(cachedLocalIp)?.let { return it }
        }
        return null
    }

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

    /** 网络接口是否处于可用状态（up、非回环且拥有 IPv4 地址）。 */
    private fun isUsableIpv4Interface(nif: NetworkInterface): Boolean {
        return try {
            nif.isUp && !nif.isLoopback && nif.inetAddresses.toList().any { it is Inet4Address }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 探测本机局域网 IPv4：遍历已启用且非回环的网卡，优先返回站点本地地址（私有网段），
     * 否则退回首个可用 IPv4，探测不到时返回空串。单个网卡/地址异常不影响整体探测。
     */
    private fun detectLocalIp(): String {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                // 按 UdpPort 的局域网接口评分排序（wlan/eth 优先，蜂窝/VPN/隧道降权），避免双网卡时取到蜂窝 IP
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
        private const val TAG = "SyncEngine"
        /** 设备 ID 持久化使用的 SharedPreferences 文件名。 */
        private const val PREFS_DEVICE = "minisync_device"
        /** 设备 ID（32 位十六进制字符串）的键名。 */
        private const val KEY_DEVICE_ID = "device_id"
    }
}
