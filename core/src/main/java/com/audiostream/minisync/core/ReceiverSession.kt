package com.audiostream.minisync.core

import com.audiostream.minisync.core.AppLog
import com.audiostream.minisync.sync.ClockSync
import com.audiostream.minisync.sync.JitterBuffer
import com.audiostream.minisync.sync.PlaybackTimeline
import com.audiostream.minisync.sync.ReceiverStats
import java.net.InetSocketAddress

/**
 * 接收端会话状态机（纯逻辑，无 Android 依赖）。
 *
 * - HELLO 握手（每 300ms 重试）→ HELLO_ACK（v2 20B：协商帧时长/码率/传输策略与组播地址）
 *   分配 peerId/会话/延迟 → PING/PONG 时钟同步 → 收 AUDIO；
 * - 协议 v2 组播控制：ACK 按传输策略回调加入组播组；收到 MCAST_PROBE 单播回 MCAST_ACK（同 probeSeq 去重）；
 *   收到 SET_TRANSPORT 按 epoch 切换传输模式并回调加入/离开组播组；重连/stop 离开组播组；
 * - 帧时长支持 5ms/20ms：按帧时长配置抖动缓冲容量与序号跳变上限，并记录最近音频包 flags 供解码选择；
 * - 每 1s 上报 STATS v2（窗口增量 + rttMs/multicastRxFrames）与 PING；
 * - 2.5s 无源包/无音频帧进入重连；新会话重置时钟/抖动缓冲/统计并递增 sessionGeneration；
 * - 仅接受来自源 IP 的包（忽略端口，兼容中继/多网卡），严格校验 sessionId/peerId/dstId。
 */
class ReceiverSession(
    /** 本机 16 字节设备 ID（HELLO 中上报，源端按此识别同一设备并复用槽位）。 */
    val deviceId: ByteArray,
    /** 源端音频/控制地址。 */
    private val sourceAddr: InetSocketAddress,
    /** 本机监听音频端口（HELLO 中告知源端）。 */
    private val localPort: Int,
    /** 发送 UDP 包的回调（由 UdpPort 注入）。 */
    private val send: (ByteArray, InetSocketAddress) -> Unit,
    /** 单调时钟（us），测试可注入假时钟。 */
    private val clock: () -> Long = { MonotonicClock.nowUs() },
    /** 期望延迟（HELLO 中上报，仅作偏好参考，最终由源端统一决策）。 */
    private val preferredDelayMs: Int = 0,
    /** 抖动缓冲（默认容量覆盖最大延迟 3000ms，测试可注入自定义实例）。 */
    private val jitter: JitterBuffer = JitterBuffer(),
    /** 组播控制回调（join=true 加入组播组 / false 离开，group=0/port=0 表示复位）；由 SyncEngine 注入操作 UdpPort。 */
    private val onMulticastControl: (join: Boolean, groupId: Int, groupPort: Int) -> Unit = { _, _, _ -> },
    /**
     * 是否把本机实测输出延迟计入 STATS 建议延迟下限（默认关闭，保持主端既有行为不变）。
     *
     * - false：建议延迟下限仍为 maxTransit+90，与引入本开关之前完全一致；
     * - true：旧设备（如 Android 5.1）音频输出通路延迟可达上百毫秒，若不计入下限，
     *   发送端会把共享延迟 D 降到低于本机物理输出延迟，导致本机始终慢于其他接收端。
     */
    private val reportSinkLatencyInStats: Boolean = false,
) {
    /** 会话状态：连接中 → 已连接 → 重连中（重连成功后回到已连接）。 */
    enum class State(val displayName: String) {
        CONNECTING("连接中"),
        CONNECTED("已连接 · 同步中"),
        RECONNECTING("重连中"),
    }

    /** 接收端状态快照，供 UI 与状态发布读取（全部字段为会话累计/当前值）。 */
    data class Snapshot(
        val state: State,
        val sessionId: Long,
        val myPeerId: Int,
        val delayMs: Int,
        val delayEpoch: Long,
        val clockReady: Boolean,
        val rttMs: Long,
        val jitterMs: Long,
        val maxTransitMs: Long,
        val bufferedFrames: Int,
        val receivedFrames: Long,
        val playedFrames: Long,
        val lateFrames: Long,
        val lossFrames: Long,
        val underruns: Long,
        val lastSuggestedDelayMs: Int,
        val isAdpcm: Boolean,
        val reconnectCount: Int,
        val sessionGeneration: Int,
        /** 协商帧时长（毫秒，仅 5 或 20）。 */
        val frameDurationMs: Int = DEFAULT_FRAME_DURATION_MS,
        /** 协商码率（kbps）。 */
        val bitrateKbps: Int = DEFAULT_BITRATE_KBPS,
        /** 最近音频帧是否为 PCM 格式（由 ACK audioFormat 或 AUDIO flags 更新）。 */
        val isPcm: Boolean = false,
        /** 协商传输策略（自动/组播/单播）。 */
        val transportPolicy: TransportPolicy = TransportPolicy.AUTO,
        /** 当前生效的传输方式（单播/组播）。 */
        val transportMode: TransportMode = TransportMode.UNICAST,
        /** 协商的组播组地址（IPv4 主机序 int，0 表示未启用组播）。 */
        val multicastGroup: Int = 0,
        /** 协商的组播端口（0 表示未启用组播）。 */
        val multicastPort: Int = 0,
        /** 传输切换版本号（随 SET_TRANSPORT 递增，重连/stop 复位为 0）。 */
        val transportEpoch: Long = 0L,
    )

    /** 待响应的 PING 记录：t1 用于匹配 PONG 回显，sentUs 用于超时清理。 */
    private class PingEntry(val t1: Long, val sentUs: Long)

    /** 时钟同步器（NTP 风格，输出源时钟 - 本地时钟的 offset 估计）。 */
    private val clockSync = ClockSync()

    /** 1 秒窗口统计与累计统计。 */
    private val stats = ReceiverStats()

    /** 已发出但尚未收到 PONG 的 PING 队列。 */
    private val pendingPings = ArrayDeque<PingEntry>()

    private var state = State.CONNECTING
    private var sessionId = 0L
    private var myPeerId = Protocol.INVALID_PEER_ID
    private var delayMs = INITIAL_DELAY_MS
    private var delayEpoch = 0L
    private var isAdpcm = false

    /** 协商音频格式（[HelloAckPayload.FORMAT_OPUS]/[HelloAckPayload.FORMAT_ADPCM]/[HelloAckPayload.FORMAT_PCM]）。 */
    private var audioFormat = HelloAckPayload.FORMAT_OPUS

    /** 协商帧时长（毫秒，仅 5 或 20；ACK 非 5 一律按 20 处理）。 */
    private var frameDurationMs = DEFAULT_FRAME_DURATION_MS
    private var bitrateKbps = DEFAULT_BITRATE_KBPS
    private var isPcm = false
    private var transportPolicy = TransportPolicy.AUTO
    private var transportMode = TransportMode.UNICAST
    private var transportEpoch = 0L
    private var multicastGroup = 0
    private var multicastPort = 0

    /** 最近一次已应答的组播探测序号（同序号重复探测不再应答；新会话/重连复位为 -1）。 */
    private var lastProbeSeqAcked = -1L

    /** 最近一次收到源端合法包的时间（重连超时判定）。 */
    private var lastSourcePacketUs = 0L

    /** 最近一次收到音频帧的时间（源端可能只发控制包不发音频，单独判定）。 */
    private var lastAudioFrameUs = 0L
    private var lastHelloSentUs = 0L
    private var lastPingSentUs = 0L
    private var lastStatsSentUs = 0L

    /** 本次连接建立时间（用于时钟 5s 未就绪超时重连判定）。 */
    private var connectedAtUs = 0L

    /** 播放器输出延迟估计（us），用于理想播放时刻补偿与过期判定。 */
    private var lastSinkLatencyUs = 0L

    private var receivedFrames = 0L
    private var playedFrames = 0L
    private var reconnectCount = 0

    /** 会话代际号：每次新会话/重连递增，播放层据此重置播放器/解码器状态。 */
    private var sessionGeneration = 0

    /** 新会话首次时钟就绪时是否执行快速对齐（丢弃已过期帧并清空播放队列）。 */
    private var fastAlign = false
    private var lastSuggestedDelayMs = 0
    private var lastWindowJitterMs = 0
    private var lastWindowMaxTransitMs = 0

    /** 已同步到 ReceiverStats 的 jitter.lateDrops 基线，用于增量上报迟到帧。 */
    private var syncedJitterLateDrops = 0L

    /** 在此时间之前不计欠载（D 刚抬升后的短暂空档抑制）。 */
    private var underrunSuppressUntilUs = Long.MIN_VALUE / 2
    private var droppedPackets = 0L

    /** 启动/重置会话：清空全部状态并立即发送 HELLO。 */
    @Synchronized
    fun start(nowUs: Long = clock()) {
        state = State.CONNECTING
        sessionId = 0L
        myPeerId = Protocol.INVALID_PEER_ID
        delayMs = INITIAL_DELAY_MS
        delayEpoch = 0L
        resetNegotiated()
        clockSync.reset()
        jitter.clear()
        jitter.resetStats()
        stats.reset()
        pendingPings.clear()
        syncedJitterLateDrops = 0L
        receivedFrames = 0L
        playedFrames = 0L
        reconnectCount = 0
        sessionGeneration = 0
        fastAlign = false
        lastSuggestedDelayMs = 0
        lastWindowJitterMs = 0
        lastWindowMaxTransitMs = 0
        underrunSuppressUntilUs = Long.MIN_VALUE / 2
        droppedPackets = 0L
        lastSourcePacketUs = 0L
        lastAudioFrameUs = 0L
        lastHelloSentUs = 0L
        lastPingSentUs = 0L
        lastStatsSentUs = 0L
        connectedAtUs = 0L
        lastSinkLatencyUs = 0L
        sendHello(nowUs)
    }

    /**
     * 入口：校验源 IP 后解码分发。HELLO_ACK 始终处理；其余包要求已连接且 sessionId/peerId 匹配。
     */
    @Synchronized
    fun onPacket(data: ByteArray, length: Int, from: InetSocketAddress) {
        if (!sameSourceIp(from)) {
            droppedPackets++
            return
        }
        val pkt = Packet.decode(data, 0, length)
        if (pkt == null) {
            droppedPackets++
            return
        }
        val now = clock()
        if (pkt.type == PacketType.HELLO_ACK) {
            handleHelloAck(pkt, now)
            return
        }
        if (state != State.CONNECTED ||
            sessionId == 0L ||
            pkt.sessionId != sessionId ||
            pkt.peerId != Protocol.SOURCE_PEER_ID
        ) {
            droppedPackets++
            return
        }
        when (pkt.type) {
            PacketType.AUDIO -> handleAudio(pkt, now)
            PacketType.PONG -> handlePong(pkt, now)
            PacketType.SET_DELAY -> handleSetDelay(pkt, now)
            PacketType.MCAST_PROBE -> handleMcastProbe(pkt, now)
            PacketType.SET_TRANSPORT -> handleSetTransport(pkt, now)
            else -> {
                droppedPackets++
            }
        }
    }

    /** 仅比较源 IP（忽略端口），兼容中继/多网卡地址变化。 */
    private fun sameSourceIp(from: InetSocketAddress): Boolean {
        val expected = sourceAddr.address ?: return false
        val actual = from.address ?: return false
        return expected.address.contentEquals(actual.address)
    }

    /**
     * 处理 HELLO_ACK：校验会话/peerId 后建立或更新连接。
     * 新会话会重置时钟、抖动缓冲、统计与延迟并递增 sessionGeneration，然后立即发 PING。
     */
    private fun handleHelloAck(pkt: Packet, now: Long) {
        if (pkt.sessionId == 0L ||
            pkt.peerId != Protocol.SOURCE_PEER_ID ||
            pkt.dstId == 0
        ) {
            droppedPackets++
            return
        }
        val ack = HelloAckPayload.decode(pkt.payload, pkt.payload.size)
        if (ack == null) {
            droppedPackets++
            return
        }
        if (pkt.dstId != ack.assignedPeerId ||
            ack.assignedPeerId !in 1..Protocol.MAX_PEER_ID
        ) {
            droppedPackets++
            return
        }

        val isNewSession = pkt.sessionId != sessionId ||
            state != State.CONNECTED ||
            myPeerId == Protocol.INVALID_PEER_ID ||
            ack.assignedPeerId != myPeerId

        if (isNewSession) {
            sessionId = pkt.sessionId
            myPeerId = ack.assignedPeerId
            state = State.CONNECTED
            clockSync.reset()
            jitter.clear()
            jitter.resetStats()
            syncedJitterLateDrops = 0L
            stats.reset()
            pendingPings.clear()
            receivedFrames = 0L
            playedFrames = 0L
            lastSuggestedDelayMs = 0
            lastWindowJitterMs = 0
            lastWindowMaxTransitMs = 0
            fastAlign = true
            delayMs = INITIAL_DELAY_MS
            delayEpoch = 0L
            underrunSuppressUntilUs = Long.MIN_VALUE / 2
            // 应用 HELLO_ACK v2 协商结果：音频格式/帧时长/码率/传输策略与组播信息
            audioFormat = ack.audioFormat
            frameDurationMs = if (ack.frameDurationMs == 5) 5 else 20
            bitrateKbps = ack.bitrateKbps
            isPcm = ack.audioFormat == HelloAckPayload.FORMAT_PCM
            isAdpcm = false
            transportPolicy = TransportPolicy.entries.getOrElse(ack.transportPolicy) { TransportPolicy.AUTO }
            transportMode = if (ack.transportMode == TransportMode.MULTICAST.ordinal) {
                TransportMode.MULTICAST
            } else {
                TransportMode.UNICAST
            }
            transportEpoch = 0L
            lastProbeSeqAcked = -1L
            multicastGroup = ack.multicastGroup
            multicastPort = ack.multicastPort
            // 按帧时长重配抖动缓冲容量与序号跳变上限（5ms→800/2000，20ms→220/500）
            jitter.configure(maxFramesFor(frameDurationMs), maxSeqJumpFor(frameDurationMs))
            sessionGeneration++
            lastSourcePacketUs = now
            lastAudioFrameUs = now
            lastHelloSentUs = now
            lastPingSentUs = 0L
            lastStatsSentUs = now
            connectedAtUs = now
            applyDelay(now, ack.delayMs, ack.delayEpoch)
            sendPing(now)
            // 按策略决定是否加入组播组：仅 UNICAST 策略不加入；AUTO/MULTICAST 加入以接收探测/组播音频
            onMulticastControl(transportPolicy != TransportPolicy.UNICAST, multicastGroup, multicastPort)
        } else {
            lastSourcePacketUs = now
            applyDelay(now, ack.delayMs, ack.delayEpoch)
        }
    }

    /** 处理 AUDIO：先入抖动缓冲，仅被接受的帧才更新活跃时间/丢包统计/到达时延与接收计数。 */
    private fun handleAudio(pkt: Packet, now: Long) {
        if (pkt.dstId != myPeerId && pkt.dstId != Protocol.BROADCAST_ID) {
            droppedPackets++
            return
        }
        if (pkt.payload.isEmpty()) {
            droppedPackets++
            return
        }
        val accepted = jitter.offer(
            JitterBuffer.Frame(
                seq = pkt.seq,
                captureTsUs = pkt.timestampUs,
                data = pkt.payload,
                flags = pkt.flags,
                arrivalUs = now,
            ),
        )
        if (!accepted) return
        lastSourcePacketUs = now
        lastAudioFrameUs = now
        // 按 AUDIO flags 更新当前编解码格式（PCM 优先于 ADPCM，均无则 Opus）
        isPcm = (pkt.flags and Protocol.FLAG_PCM) != 0
        isAdpcm = (pkt.flags and Protocol.FLAG_ADPCM) != 0
        // 仅组播模式下被抖动缓冲接受的帧计入 STATS v2 的 multicastRxFrames
        if (transportMode == TransportMode.MULTICAST) stats.onMulticastFrames(1)
        stats.onAudioSeq(pkt.seq)
        if (clockSync.isReady()) {
            val offset = clockSync.offsetUs()
            val transitMs = (now - (pkt.timestampUs - offset)) / 1000L
            stats.onAudioArrived(transitMs)
        }
        receivedFrames++
    }

    /** 处理 PONG：匹配待响应 PING，喂入时钟同步器，并顺带应用源端携带的 D/epoch。 */
    private fun handlePong(pkt: Packet, now: Long) {
        if (pkt.dstId != myPeerId) {
            droppedPackets++
            return
        }
        val pong = PongPayload.decode(pkt.payload, pkt.payload.size)
        if (pong == null) {
            droppedPackets++
            return
        }
        prunePendingPings(now)
        val idx = pendingPings.indexOfFirst {
            it.t1 == pong.echoT1 && now - it.sentUs in 0..PING_VALID_US
        }
        if (idx < 0) {
            droppedPackets++
            return
        }
        pendingPings.removeAt(idx)
        lastSourcePacketUs = now
        clockSync.addSample(t1 = pong.echoT1, t2 = pong.t2, t3 = pong.t3, t4 = now)
        applyDelay(now, pong.delayMs, pong.delayEpoch)
    }

    /** 处理 SET_DELAY：应用源端下发的会话级延迟与版本号。 */
    private fun handleSetDelay(pkt: Packet, now: Long) {
        if (pkt.dstId != myPeerId) {
            droppedPackets++
            return
        }
        val d = SetDelayPayload.decode(pkt.payload, pkt.payload.size)
        if (d == null) {
            droppedPackets++
            return
        }
        lastSourcePacketUs = now
        applyDelay(now, d.delayMs, d.delayEpoch)
    }

    /**
     * 处理 MCAST_PROBE（组播探测）：校验已连接且 sessionId 匹配后解码 4B probeSeq，
     * 刷新源端活跃时间；同一 probeSeq 不重复应答；否则单播回复 MCAST_ACK 到源端地址。
     */
    private fun handleMcastProbe(pkt: Packet, now: Long) {
        if (state != State.CONNECTED || pkt.sessionId != sessionId) {
            droppedPackets++
            return
        }
        val p = McastProbePayload.decode(pkt.payload, pkt.payload.size)
        if (p == null) {
            droppedPackets++
            return
        }
        lastSourcePacketUs = now
        if (p.probeSeq == lastProbeSeqAcked) return
        lastProbeSeqAcked = p.probeSeq
        val resp = Packet(
            type = PacketType.MCAST_ACK,
            sessionId = sessionId,
            peerId = myPeerId,
            dstId = Protocol.SOURCE_PEER_ID,
            seq = p.probeSeq,
            timestampUs = now,
            payload = McastAckPayload.encode(McastAckPayload(p.probeSeq)),
        ).encode()
        send(resp, sourceAddr)
    }

    /**
     * 处理 SET_TRANSPORT：仅接受 dstId==myPeerId 的 5B 指令；epoch 小于本地值视为过期忽略；
     * 更新传输模式与 epoch 并刷新源端活跃时间，随后按模式回调加入/离开组播组（组播地址随协商结果传入）。
     */
    private fun handleSetTransport(pkt: Packet, now: Long) {
        if (state != State.CONNECTED || pkt.dstId != myPeerId) {
            droppedPackets++
            return
        }
        val st = SetTransportPayload.decode(pkt.payload, pkt.payload.size)
        if (st == null) {
            droppedPackets++
            return
        }
        if (st.epoch < transportEpoch) return
        transportEpoch = st.epoch
        transportMode = if (st.transportMode == TransportMode.MULTICAST.ordinal) {
            TransportMode.MULTICAST
        } else {
            TransportMode.UNICAST
        }
        lastSourcePacketUs = now
        onMulticastControl(transportMode == TransportMode.MULTICAST, multicastGroup, multicastPort)
    }

    /** 按帧时长（ms）计算抖动缓冲容量：max(220, ceil(4000ms / 帧时长))，5ms→800、20ms→220。 */
    private fun maxFramesFor(ms: Int): Int = maxOf(220, kotlin.math.ceil(4000.0 / ms).toInt())

    /** 按帧时长（ms）计算单次序号跳变上限：max(500, 10_000ms / 帧时长)，5ms→2000、20ms→500。 */
    private fun maxSeqJumpFor(ms: Int): Long = maxOf(500L, 10_000L / ms)

    /** 复位协议 v2 协商字段（音频格式/帧时长/码率/传输策略与组播信息/探测去重状态）。 */
    private fun resetNegotiated() {
        audioFormat = HelloAckPayload.FORMAT_OPUS
        frameDurationMs = DEFAULT_FRAME_DURATION_MS
        bitrateKbps = DEFAULT_BITRATE_KBPS
        isPcm = false
        isAdpcm = false
        transportPolicy = TransportPolicy.AUTO
        transportMode = TransportMode.UNICAST
        transportEpoch = 0L
        multicastGroup = 0
        multicastPort = 0
        lastProbeSeqAcked = -1L
    }

    /**
     * 应用会话级延迟：忽略旧 epoch；D 变化后重置当前统计窗口事件计数。
     * D 减小时立即丢弃已过期缓冲帧（不计迟到），D 增大时短暂抑制欠载统计。
     */
    private fun applyDelay(now: Long, newDelayMs: Int, newEpoch: Long) {
        if (newEpoch < delayEpoch) return
        val clamped = newDelayMs.coerceIn(MIN_DELAY_MS, MAX_DELAY_MS)
        val epochAdvanced = newEpoch > delayEpoch
        if (!epochAdvanced && clamped == delayMs) return
        val oldDelay = delayMs
        delayMs = clamped
        delayEpoch = newEpoch
        stats.resetWindowCounters()
        if (clamped < oldDelay) {
            if (clockSync.isReady()) {
                jitter.discardExpired(now, clockSync.offsetUs(), delayMs * 1000L, lastSinkLatencyUs)
                syncLateLocked()
            }
        } else if (clamped > oldDelay) {
            underrunSuppressUntilUs = now + UNDERRUN_SUPPRESS_US
        }
    }

    /**
     * 周期任务（由 SyncEngine 控制循环约每 20ms 调用）：连接阶段按 300ms 重发 HELLO；
     * 已连接阶段检查源端超时/时钟同步超时、按频率发 PING（未就绪 50ms，就绪后 1s）与每秒 STATS。
     */
    @Synchronized
    fun onTick(nowUs: Long = clock()) {
        when (state) {
            State.CONNECTING, State.RECONNECTING -> {
                if (nowUs - lastHelloSentUs >= HELLO_RETRY_US) {
                    sendHello(nowUs)
                }
            }
            State.CONNECTED -> {
                // 单播模式仍要求持续收到音频帧（源端停流时重连兜底）；
                // 组播策略（AUTO 与手动组播）下缺音频由源端按 STATS multicastRxFrames/丢包判定并回退单播，
                // 接收端不能按音频超时重连，否则反复重握手会重置源端宽限期与零/丢包窗口计数，使回退永远无法触发；
                // 控制面本身超时（lastSourcePacketUs）仍会触发重连，覆盖源端真正掉线。
                val multicastPolicy = transportPolicy != TransportPolicy.UNICAST &&
                    transportMode == TransportMode.MULTICAST
                val audioTimedOut = !multicastPolicy && nowUs - lastAudioFrameUs > SOURCE_TIMEOUT_US
                if (nowUs - lastSourcePacketUs > SOURCE_TIMEOUT_US || audioTimedOut) {
                    enterReconnect(nowUs)
                    return
                }
                val clockReady = clockSync.isReady()
                if (!clockReady && nowUs - connectedAtUs > CLOCK_READY_TIMEOUT_US) {
                    AppLog.w(TAG, "已连接但时钟同步超时，重新握手")
                    enterReconnect(nowUs)
                    return
                }
                val pingInterval = if (clockReady) PING_INTERVAL_US else FAST_PING_INTERVAL_US
                if (nowUs - lastPingSentUs >= pingInterval) {
                    sendPing(nowUs)
                }
                if (nowUs - lastStatsSentUs >= STATS_INTERVAL_US) {
                    sendStats(nowUs)
                }
            }
        }
    }

    /** 进入重连：清空会话/缓冲/时钟/统计状态并立即开始重发 HELLO。 */
    private fun enterReconnect(nowUs: Long) {
        state = State.RECONNECTING
        sessionId = 0L
        myPeerId = Protocol.INVALID_PEER_ID
        delayMs = INITIAL_DELAY_MS
        delayEpoch = 0L
        resetNegotiated()
        clockSync.reset()
        jitter.clear()
        jitter.resetStats()
        stats.reset()
        pendingPings.clear()
        syncedJitterLateDrops = 0L
        receivedFrames = 0L
        playedFrames = 0L
        lastSuggestedDelayMs = 0
        lastWindowJitterMs = 0
        lastWindowMaxTransitMs = 0
        fastAlign = false
        underrunSuppressUntilUs = Long.MIN_VALUE / 2
        lastSourcePacketUs = 0L
        lastAudioFrameUs = 0L
        lastPingSentUs = 0L
        lastStatsSentUs = 0L
        connectedAtUs = 0L
        lastSinkLatencyUs = 0L
        reconnectCount++
        // 重连视为离开当前会话：通知上层离开组播组并复位传输/协商字段
        onMulticastControl(false, 0, 0)
        sendHello(nowUs)
    }

    /** 发送 HELLO（sessionId=0、未分配 peerId）。 */
    private fun sendHello(nowUs: Long) {
        val payload = HelloPayload.encode(
            HelloPayload(
                deviceId = deviceId,
                localPort = localPort,
                preferredDelayMs = preferredDelayMs,
            ),
        )
        val msg = Packet(
            type = PacketType.HELLO,
            sessionId = 0L,
            peerId = Protocol.INVALID_PEER_ID,
            dstId = Protocol.SOURCE_PEER_ID,
            timestampUs = nowUs,
            payload = payload,
        ).encode()
        lastHelloSentUs = nowUs
        send(msg, sourceAddr)
    }

    /** 发送 PING 并记录 t1 待响应。 */
    private fun sendPing(nowUs: Long) {
        prunePendingPings(nowUs)
        pendingPings.addLast(PingEntry(nowUs, nowUs))
        val msg = Packet(
            type = PacketType.PING,
            sessionId = sessionId,
            peerId = myPeerId,
            dstId = Protocol.SOURCE_PEER_ID,
            timestampUs = nowUs,
        ).encode()
        lastPingSentUs = nowUs
        send(msg, sourceAddr)
    }

    /** 结算当前 1 秒窗口并向源端发送 STATS（含建议延迟）。 */
    private fun sendStats(nowUs: Long) {
        syncLateLocked()
        stats.setBufferedFrames(jitter.size())
        // STATS v2：先记录最近 RTT（ms，u16 范围），再结算窗口以携带 rttMs 与 multicastRxFrames
        stats.setRttMs((clockSync.rttUs() / 1000L).coerceIn(0L, 65535L).toInt())
        // 仅在开关打开时把实测输出延迟计入建议延迟下限（见 reportSinkLatencyInStats 说明）
        val sinkLatencyMs = if (reportSinkLatencyInStats) {
            (lastSinkLatencyUs / 1000L).coerceIn(0L, 500L).toInt()
        } else {
            0
        }
        val w = stats.endWindow(delayMs, sinkLatencyMs)
        lastWindowMaxTransitMs = w.maxTransitMs
        lastWindowJitterMs = w.jitterMs
        lastSuggestedDelayMs = w.suggestedDelayMs
        val payload = StatsPayload.encode(
            StatsPayload(
                maxTransitMs = w.maxTransitMs,
                jitterMs = w.jitterMs,
                lateFrames = w.lateFrames,
                lossFrames = w.lossFrames,
                underruns = w.underruns,
                bufferedFrames = w.bufferedFrames,
                suggestedDelayMs = w.suggestedDelayMs,
                rttMs = w.rttMs,
                multicastRxFrames = w.multicastRxFrames,
            ),
        )
        val msg = Packet(
            type = PacketType.STATS,
            sessionId = sessionId,
            peerId = myPeerId,
            dstId = Protocol.SOURCE_PEER_ID,
            timestampUs = nowUs,
            payload = payload,
        ).encode()
        lastStatsSentUs = nowUs
        send(msg, sourceAddr)
    }

    /** 移除超过 PING_VALID_US 仍未收到 PONG 的待响应记录。 */
    private fun prunePendingPings(nowUs: Long) {
        while (pendingPings.isNotEmpty() && nowUs - pendingPings.first().sentUs > PING_VALID_US) {
            pendingPings.removeFirst()
        }
    }

    /** 把抖动缓冲新增的迟到丢弃增量同步进统计（需持有会话锁）。 */
    private fun syncLateLocked() {
        val current = jitter.lateDrops
        if (current > syncedJitterLateDrops) {
            val delta = (current - syncedJitterLateDrops).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            stats.onLateFrames(delta)
            syncedJitterLateDrops = current
        }
    }

    /** 取出到解码时刻的帧（扣除解码提前量）；时钟未就绪或未连接返回 null。 */
    @Synchronized
    fun pollDueFrame(nowUs: Long, sinkOutputLatencyUs: Long = 0L): JitterBuffer.Frame? {
        if (!canPlay()) return null
        val frame = jitter.pollDue(
            nowUs = nowUs,
            offsetUs = clockSync.offsetUs(),
            delayUs = delayMs * 1000L,
            sinkOutputLatencyUs = sinkOutputLatencyUs,
            leadUs = PlaybackTimeline.DECODE_LEAD_US,
        )
        syncLateLocked()
        return frame
    }

    /** 查看抖动缓冲队首帧（不移除）。 */
    @Synchronized
    fun peekFrame(): JitterBuffer.Frame? = jitter.peek()

    /** 丢弃已过期缓冲帧（D 减小/快速对齐），返回丢弃数；时钟未就绪时不处理。 */
    @Synchronized
    fun discardExpired(nowUs: Long, sinkOutputLatencyUs: Long = 0L): Int {
        if (!clockSync.isReady()) return 0
        val dropped = jitter.discardExpired(
            nowUs = nowUs,
            offsetUs = clockSync.offsetUs(),
            delayUs = delayMs * 1000L,
            sinkOutputLatencyUs = sinkOutputLatencyUs,
        )
        syncLateLocked()
        return dropped
    }

    /** 时钟就绪后消费一次快速对齐标志；未就绪时保留标志等待下次 tick。 */
    @Synchronized
    fun consumeFastAlign(): Boolean {
        // 时钟未就绪时保留标志，避免新会话握手竞态下提前清空导致快速对齐失效
        if (!fastAlign || !clockSync.isReady()) return false
        fastAlign = false
        return true
    }

    /** 是否满足播放条件（已连接且时钟同步就绪）。 */
    @Synchronized
    fun canPlay(): Boolean = state == State.CONNECTED && clockSync.isReady()

    /** 当前时钟偏移估计（源时钟 - 本地时钟，us）。 */
    @Synchronized
    fun offsetUs(): Long = clockSync.offsetUs()

    /** 当前会话延迟 D（us）。 */
    @Synchronized
    fun delayUs(): Long = delayMs * 1000L

    /** 当前会话延迟 D（ms）。 */
    @Synchronized
    fun delayMs(): Int = delayMs

    /** 当前会话协商的帧时长（毫秒，仅 5 或 20）。 */
    @Synchronized
    fun frameDurationMs(): Int = frameDurationMs

    /** 当前会话协商的帧时长（微秒）。 */
    @Synchronized
    fun frameDurationUs(): Long = frameDurationMs * 1000L

    /** 当前生效的音频传输方式（单播/组播）。 */
    @Synchronized
    fun transportMode(): TransportMode = transportMode

    /** 当前编解码格式名称（PCM/ADPCM/Opus，按最近音频帧 flags，未收到帧时按 ACK 格式）。 */
    @Synchronized
    fun codecName(): String = when {
        isPcm -> "PCM"
        isAdpcm -> "ADPCM"
        else -> "Opus"
    }

    /** 记录一次欠载（D 刚抬升的抑制期内忽略）。 */
    @Synchronized
    fun noteUnderrun() {
        val now = clock()
        if (now >= underrunSuppressUntilUs) {
            stats.onUnderruns(1)
        }
    }

    /** 播放器真正提交/播放一帧后调用，避免 poll 即计已播放。 */
    @Synchronized
    fun noteFramePlayed(count: Int = 1) {
        if (count <= 0) return
        playedFrames += count
    }

    /** 播放管线迟到丢弃（解码前/提交前），计入 STATS 迟到帧。 */
    @Synchronized
    fun notePlaybackLateDrop(count: Int = 1) {
        if (count <= 0) return
        stats.onLateFrames(count)
    }

    /** 播放管线溢出丢弃（ready 队列/解码输出/播放器队列/抖动缓冲溢出），计入 STATS 迟到帧。 */
    @Synchronized
    fun notePlaybackOverflowDrop(count: Int = 1) {
        if (count <= 0) return
        stats.onLateFrames(count)
    }

    /** 抖动缓冲溢出丢弃累计数（供播放层增量同步到统计）。 */
    @Synchronized
    fun jitterOverflowDrops(): Long = jitter.overflowDrops

    /** 更新播放器输出延迟估计（us），用于过期判定与理想播放时刻补偿。 */
    @Synchronized
    fun noteSinkLatencyUs(latencyUs: Long) {
        lastSinkLatencyUs = latencyUs.coerceAtLeast(0L)
    }

    /** 生成状态快照（先把抖动缓冲迟到计数同步进统计）。 */
    @Synchronized
    fun snapshot(): Snapshot {
        syncLateLocked()
        val cum = stats.cumulative()
        return Snapshot(
            state = state,
            sessionId = sessionId,
            myPeerId = myPeerId,
            delayMs = delayMs,
            delayEpoch = delayEpoch,
            clockReady = clockSync.isReady(),
            rttMs = clockSync.rttUs() / 1000L,
            jitterMs = lastWindowJitterMs.toLong(),
            maxTransitMs = lastWindowMaxTransitMs.toLong(),
            bufferedFrames = jitter.size(),
            receivedFrames = receivedFrames,
            playedFrames = playedFrames,
            lateFrames = cum.lateFrames,
            lossFrames = cum.lossFrames,
            underruns = cum.underruns,
            lastSuggestedDelayMs = lastSuggestedDelayMs,
            isAdpcm = isAdpcm,
            reconnectCount = reconnectCount,
            sessionGeneration = sessionGeneration,
            frameDurationMs = frameDurationMs,
            bitrateKbps = bitrateKbps,
            isPcm = isPcm,
            transportPolicy = transportPolicy,
            transportMode = transportMode,
            multicastGroup = multicastGroup,
            multicastPort = multicastPort,
            transportEpoch = transportEpoch,
        )
    }

    /** 停止会话并清理全部运行状态（延迟/时钟/缓冲/统计与各时间戳全部复位）。 */
    @Synchronized
    fun stop() {
        state = State.CONNECTING
        sessionId = 0L
        myPeerId = Protocol.INVALID_PEER_ID
        delayMs = INITIAL_DELAY_MS
        delayEpoch = 0L
        resetNegotiated()
        clockSync.reset()
        jitter.clear()
        jitter.resetStats()
        stats.reset()
        pendingPings.clear()
        syncedJitterLateDrops = 0L
        receivedFrames = 0L
        playedFrames = 0L
        fastAlign = false
        lastSuggestedDelayMs = 0
        lastWindowJitterMs = 0
        lastWindowMaxTransitMs = 0
        underrunSuppressUntilUs = Long.MIN_VALUE / 2
        lastSourcePacketUs = 0L
        lastAudioFrameUs = 0L
        lastHelloSentUs = 0L
        lastPingSentUs = 0L
        lastStatsSentUs = 0L
        connectedAtUs = 0L
        lastSinkLatencyUs = 0L
        // 停止会话：通知上层离开组播组（resetNegotiated 已在重置块中执行）
        onMulticastControl(false, 0, 0)
    }

    companion object {
        private const val TAG = "ReceiverSession"
        /** HELLO 重发间隔。 */
        const val HELLO_RETRY_US = 300_000L
        /** 时钟就绪后的 PING 间隔。 */
        const val PING_INTERVAL_US = 1_000_000L
        /** 时钟未就绪时的快速 PING 间隔（缩短启动窗口）。 */
        const val FAST_PING_INTERVAL_US = 50_000L
        /** 已连接但超过该时间时钟仍未就绪则重连。 */
        const val CLOCK_READY_TIMEOUT_US = 5_000_000L
        /** STATS 上报周期。 */
        const val STATS_INTERVAL_US = 1_000_000L
        /** 超过该时间未收到源端合法包或音频帧则进入重连。 */
        const val SOURCE_TIMEOUT_US = 2_500_000L
        /** D 抬升后抑制欠载统计的时长。 */
        const val UNDERRUN_SUPPRESS_US = 120_000L
        /** PING 等待 PONG 的最大有效期。 */
        const val PING_VALID_US = 5_000_000L
        private const val INITIAL_DELAY_MS = 160
        private const val MIN_DELAY_MS = 150
        /** 未协商/复位时的默认帧时长（ms）。 */
        private const val DEFAULT_FRAME_DURATION_MS = 20
        /** 未协商/复位时的默认码率（kbps，与 AudioQuality.STANDARD 一致）。 */
        private const val DEFAULT_BITRATE_KBPS = 256

        /** 会话延迟上限，与 AdaptiveDelayController.MAX_DELAY_MS 保持一致（协议 delayMs 为 u16）。 */
        private const val MAX_DELAY_MS = 3000
    }
}
