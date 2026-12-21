package com.audiostream.minisync.core

import android.content.Context
import android.media.AudioFormat
import android.media.projection.MediaProjection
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
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong

/**
 * Android 侧编排：绑定端口/会话/管线/播放/接管，维护控制线程并周期性发布 SyncStatus。
 */
class SyncEngine(private val context: Context) {
    @Volatile private var running = false
    @Volatile private var role = SyncRole.SOURCE
    @Volatile private var udpPort: UdpPort? = null
    @Volatile private var discoveryPort: DiscoveryPort? = null
    @Volatile private var sourceSession: SourceSession? = null
    @Volatile private var sourcePipeline: SourcePipeline? = null
    @Volatile private var sourceMonitor: SourceMonitor? = null
    @Volatile private var audioCapture: SystemAudioCapture? = null
    @Volatile private var receiverSession: ReceiverSession? = null
    @Volatile private var receiverPlayback: ReceiverPlayback? = null
    @Volatile private var playbackError: String = ""
    @Volatile private var captureError: String = ""
    @Volatile private var cachedLocalIp: String = ""
    @Volatile private var deviceName: String = "Android"

    private var controlThread: Thread? = null
    private val beaconSeq = AtomicLong(0)
    private var lastBeaconUs = 0L
    private var lastPublishUs = 0L

    @Synchronized
    fun startSource(projection: MediaProjection, deviceName: String): Boolean {
        stopInternal()
        role = SyncRole.SOURCE
        captureError = ""
        cachedLocalIp = detectLocalIp()
        this.deviceName = DiscoveryCodec.truncateUtf8(
            deviceName.ifBlank { Build.MODEL?.ifBlank { "Android" } ?: "Android" },
            DiscoveryCodec.MAX_NAME_BYTES,
        ).ifBlank { "Android" }

        val udp = UdpPort(UdpPort.AUDIO_PORT)
        if (!udp.start()) {
            return failStart(SyncRole.SOURCE, "音频端口 ${UdpPort.AUDIO_PORT} 绑定失败")
        }
        udpPort = udp

        val disc = DiscoveryPort(UdpPort.DISCOVERY_PORT)
        if (disc.start()) {
            discoveryPort = disc
        } else {
            AppLog.w(TAG, "发现端口 ${UdpPort.DISCOVERY_PORT} 绑定失败，自动发现不可用（不影响手动连接）")
        }

        val session = SourceSession(
            sessionId = SourceSession.newSessionId(),
            deviceName = this.deviceName,
            clock = { MonotonicClock.nowUs() },
            send = { data, target -> udp.sendTo(data, data.size, target) },
        )
        sourceSession = session
        udp.fanoutTargets = { sourceSession?.activeTargets() ?: emptyList() }
        udp.onPacket = { data, len, from -> handleAudioPortPacket(data, len, from) }
        disc.onPacket = { data, len, from ->
            // 只响应 PROBE：若对本机广播回环回来的 BEACON 也回复，会形成无限自回环风暴
            val pkt = Packet.decode(data, 0, len)
            if (pkt?.type == PacketType.PROBE) replyBeacon(from)
        }

        val pipeline = SourcePipeline(session, udp, AudioCodec.Format(48_000, 2, 256_000, 20))
        sourcePipeline = pipeline
        if (!pipeline.start()) {
            return failStart(SyncRole.SOURCE, "编码管线启动失败")
        }

        val monitor = SourceMonitor(
            context = context.applicationContext,
            sampleRate = 48_000,
            frameDurationMs = 20,
            scheduleDelayUs = { sourceSession?.currentDelayUs() ?: 160_000L },
        )
        sourceMonitor = monitor
        monitor.start()

        val capture = SystemAudioCapture(
            48_000,
            AudioFormat.CHANNEL_IN_STEREO,
            20,
            onError = { msg -> captureError = msg },
        )
        audioCapture = capture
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

        running = true
        lastBeaconUs = 0L
        lastPublishUs = 0L
        try {
            broadcastBeacon(MonotonicClock.nowUs())
        } catch (t: Throwable) {
            AppLog.w(TAG, "首次广播 BEACON 失败：${t.message}")
        }
        controlThread = Thread({ controlLoop() }, "SyncControl").apply {
            isDaemon = true
            start()
        }
        AppLog.i(TAG, "源端会话已启动：sessionId=${session.sessionId} 端口=${udp.localPort} 本机IP=$cachedLocalIp 设备名=${this.deviceName}")
        publishSourceStatus()
        return true
    }

    @Synchronized
    fun startReceiver(host: String, port: Int, deviceName: String): Boolean {
        stopInternal()
        role = SyncRole.RECEIVER
        cachedLocalIp = detectLocalIp()
        this.deviceName = deviceName.ifBlank { Build.MODEL?.ifBlank { "Android" } ?: "Android" }
        if (host.isBlank() || port !in 1..65535) {
            return failStart(SyncRole.RECEIVER, "源地址无效：$host:$port")
        }
        val addr = try {
            InetAddress.getByName(host)
        } catch (t: Throwable) {
            return failStart(SyncRole.RECEIVER, "无法解析源地址：$host")
        }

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
        val devId = loadOrCreateDeviceId()
        val session = ReceiverSession(
            deviceId = devId,
            sourceAddr = sourceAddr,
            localPort = udp.localPort,
            send = { data, target -> udp.sendTo(data, data.size, target) },
            clock = { MonotonicClock.nowUs() },
            preferredDelayMs = 0,
        )
        receiverSession = session
        playbackError = ""
        udp.onPacket = { data, len, from -> receiverSession?.onPacket(data, len, from) }

        val playback = ReceiverPlayback(
            session,
            onError = { msg -> playbackError = msg },
            outputLatencyProvider = { AudioPlayer.queryOutputLatencyMs(context) },
        )
        receiverPlayback = playback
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

    @Synchronized
    fun stop() {
        val r = role
        stopInternal()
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
        playbackError = ""
        captureError = ""
    }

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

    private fun controlLoop() {
        while (running) {
            try {
                val now = MonotonicClock.nowUs()
                if (role == SyncRole.SOURCE) {
                    sourceSession?.onTick(now)
                    if (now - lastBeaconUs >= 1_000_000L) {
                        lastBeaconUs = now
                        broadcastBeacon(now)
                    }
                } else {
                    receiverSession?.onTick(now)
                }
                if (now - lastPublishUs >= 200_000L) {
                    lastPublishUs = now
                    if (role == SyncRole.SOURCE) publishSourceStatus() else publishReceiverStatus()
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

    private fun handleAudioPortPacket(data: ByteArray, length: Int, from: InetSocketAddress) {
        val pkt = Packet.decode(data, 0, length)
        if (pkt?.type == PacketType.PROBE) {
            replyBeacon(from)
            return
        }
        sourceSession?.onPacket(data, length, from)
    }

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

    private fun buildBeacon(nowUs: Long): ByteArray {
        val ses = sourceSession ?: return ByteArray(0)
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

    private fun publishSourceStatus() {
        val ses = sourceSession ?: return
        val snap = ses.snapshot()
        val pipe = sourcePipeline
        val mon = sourceMonitor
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
            ),
        )
    }

    private fun publishReceiverStatus() {
        val ses = receiverSession ?: return
        val snap = ses.snapshot()
        val playback = receiverPlayback
        val connected = snap.state == ReceiverSession.State.CONNECTED
        val stateText = if (connected && !snap.clockReady) {
            "已连接 · 等待时钟同步"
        } else {
            snap.state.displayName
        }
        SyncRuntime.publish(
            SyncStatus(
                role = SyncRole.RECEIVER,
                running = running,
                stateText = stateText,
                message = playbackError,
                delayMs = snap.delayMs,
                bitrateKbps = if (snap.isAdpcm) 384 else 256,
                codecName = if (snap.isAdpcm) "ADPCM" else "Opus",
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
            ),
        )
    }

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
        val id = ByteArray(16)
        SecureRandom().nextBytes(id)
        val hex = id.joinToString("") { "%02x".format(it) }
        prefs.edit().putString(KEY_DEVICE_ID, hex).apply()
        return id
    }

    private fun detectLocalIp(): String {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return ""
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
        private const val TAG = "SyncEngine"
        private const val PREFS_DEVICE = "minisync_device"
        private const val KEY_DEVICE_ID = "device_id"
    }
}
