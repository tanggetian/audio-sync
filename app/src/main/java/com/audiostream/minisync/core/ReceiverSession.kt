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
 * - HELLO 握手（每 300ms 重试）→ HELLO_ACK 分配 peerId/会话/延迟 → PING/PONG 时钟同步 → 收 AUDIO；
 * - 每 1s 上报 STATS（窗口增量）与 PING；
 * - 2.5s 无源包/无音频帧进入重连；新会话重置时钟/抖动缓冲/统计并递增 sessionGeneration；
 * - 仅接受来自源 IP 的包（忽略端口，兼容中继/多网卡），严格校验 sessionId/peerId/dstId。
 */
class ReceiverSession(
    val deviceId: ByteArray,
    private val sourceAddr: InetSocketAddress,
    private val localPort: Int,
    private val send: (ByteArray, InetSocketAddress) -> Unit,
    private val clock: () -> Long = { MonotonicClock.nowUs() },
    private val preferredDelayMs: Int = 0,
    private val jitter: JitterBuffer = JitterBuffer(),
) {
    enum class State(val displayName: String) {
        CONNECTING("连接中"),
        CONNECTED("已连接 · 同步中"),
        RECONNECTING("重连中"),
    }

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
    )

    private class PingEntry(val t1: Long, val sentUs: Long)

    private val clockSync = ClockSync()
    private val stats = ReceiverStats()
    private val pendingPings = ArrayDeque<PingEntry>()

    private var state = State.CONNECTING
    private var sessionId = 0L
    private var myPeerId = Protocol.INVALID_PEER_ID
    private var delayMs = INITIAL_DELAY_MS
    private var delayEpoch = 0L
    private var isAdpcm = false

    private var lastSourcePacketUs = 0L
    private var lastAudioFrameUs = 0L
    private var lastHelloSentUs = 0L
    private var lastPingSentUs = 0L
    private var lastStatsSentUs = 0L
    private var connectedAtUs = 0L
    private var lastSinkLatencyUs = 0L

    private var receivedFrames = 0L
    private var playedFrames = 0L
    private var reconnectCount = 0
    private var sessionGeneration = 0
    private var fastAlign = false
    private var lastSuggestedDelayMs = 0
    private var lastWindowJitterMs = 0
    private var lastWindowMaxTransitMs = 0
    private var syncedJitterLateDrops = 0L
    private var underrunSuppressUntilUs = Long.MIN_VALUE / 2
    private var droppedPackets = 0L

    @Synchronized
    fun start(nowUs: Long = clock()) {
        state = State.CONNECTING
        sessionId = 0L
        myPeerId = Protocol.INVALID_PEER_ID
        delayMs = INITIAL_DELAY_MS
        delayEpoch = 0L
        isAdpcm = false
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
            else -> {
                droppedPackets++
            }
        }
    }

    private fun sameSourceIp(from: InetSocketAddress): Boolean {
        val expected = sourceAddr.address ?: return false
        val actual = from.address ?: return false
        return expected.address.contentEquals(actual.address)
    }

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
            sessionGeneration++
            lastSourcePacketUs = now
            lastAudioFrameUs = now
            lastHelloSentUs = now
            lastPingSentUs = 0L
            lastStatsSentUs = now
            connectedAtUs = now
            applyDelay(now, ack.delayMs, ack.delayEpoch)
            sendPing(now)
        } else {
            lastSourcePacketUs = now
            applyDelay(now, ack.delayMs, ack.delayEpoch)
        }
    }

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
        isAdpcm = (pkt.flags and Protocol.FLAG_ADPCM) != 0
        stats.onAudioSeq(pkt.seq)
        if (clockSync.isReady()) {
            val offset = clockSync.offsetUs()
            val transitMs = (now - (pkt.timestampUs - offset)) / 1000L
            stats.onAudioArrived(transitMs)
        }
        receivedFrames++
    }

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

    @Synchronized
    fun onTick(nowUs: Long = clock()) {
        when (state) {
            State.CONNECTING, State.RECONNECTING -> {
                if (nowUs - lastHelloSentUs >= HELLO_RETRY_US) {
                    sendHello(nowUs)
                }
            }
            State.CONNECTED -> {
                if (nowUs - lastSourcePacketUs > SOURCE_TIMEOUT_US ||
                    nowUs - lastAudioFrameUs > SOURCE_TIMEOUT_US
                ) {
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

    private fun enterReconnect(nowUs: Long) {
        state = State.RECONNECTING
        sessionId = 0L
        myPeerId = Protocol.INVALID_PEER_ID
        delayMs = INITIAL_DELAY_MS
        delayEpoch = 0L
        isAdpcm = false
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
        sendHello(nowUs)
    }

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

    private fun sendStats(nowUs: Long) {
        syncLateLocked()
        stats.setBufferedFrames(jitter.size())
        val w = stats.endWindow(delayMs)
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

    private fun prunePendingPings(nowUs: Long) {
        while (pendingPings.isNotEmpty() && nowUs - pendingPings.first().sentUs > PING_VALID_US) {
            pendingPings.removeFirst()
        }
    }

    private fun syncLateLocked() {
        val current = jitter.lateDrops
        if (current > syncedJitterLateDrops) {
            val delta = (current - syncedJitterLateDrops).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            stats.onLateFrames(delta)
            syncedJitterLateDrops = current
        }
    }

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

    @Synchronized
    fun peekFrame(): JitterBuffer.Frame? = jitter.peek()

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

    @Synchronized
    fun consumeFastAlign(): Boolean {
        // 时钟未就绪时保留标志，避免新会话握手竞态下提前清空导致快速对齐失效
        if (!fastAlign || !clockSync.isReady()) return false
        fastAlign = false
        return true
    }

    @Synchronized
    fun canPlay(): Boolean = state == State.CONNECTED && clockSync.isReady()

    @Synchronized
    fun offsetUs(): Long = clockSync.offsetUs()

    @Synchronized
    fun delayUs(): Long = delayMs * 1000L

    @Synchronized
    fun delayMs(): Int = delayMs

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

    @Synchronized
    fun jitterOverflowDrops(): Long = jitter.overflowDrops

    @Synchronized
    fun noteSinkLatencyUs(latencyUs: Long) {
        lastSinkLatencyUs = latencyUs.coerceAtLeast(0L)
    }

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
        )
    }

    @Synchronized
    fun stop() {
        state = State.CONNECTING
        sessionId = 0L
        myPeerId = Protocol.INVALID_PEER_ID
        delayMs = INITIAL_DELAY_MS
        delayEpoch = 0L
        isAdpcm = false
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
    }

    companion object {
        private const val TAG = "ReceiverSession"
        const val HELLO_RETRY_US = 300_000L
        const val PING_INTERVAL_US = 1_000_000L
        const val FAST_PING_INTERVAL_US = 50_000L
        const val CLOCK_READY_TIMEOUT_US = 5_000_000L
        const val STATS_INTERVAL_US = 1_000_000L
        const val SOURCE_TIMEOUT_US = 2_500_000L
        const val UNDERRUN_SUPPRESS_US = 120_000L
        const val PING_VALID_US = 5_000_000L
        private const val INITIAL_DELAY_MS = 160
        private const val MIN_DELAY_MS = 150
        private const val MAX_DELAY_MS = 500
    }
}
