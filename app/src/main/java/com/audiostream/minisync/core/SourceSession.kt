package com.audiostream.minisync.core

import com.audiostream.minisync.sync.AdaptiveDelayController
import java.net.InetSocketAddress
import java.security.SecureRandom

/**
 * 源端会话状态机（纯逻辑，无 Android 依赖）。
 *
 * - 维护 1..MAX_RECEIVERS 个接收端槽位（按 deviceId 复用，peerId 递增分配，3.5s 超时）；
 * - 校验 HELLO/PING/STATS，回复 HELLO_ACK/PONG，生成 AUDIO 包头；
 * - 每秒依据新鲜 STATS 报告做会话级自适应延迟决策（快升慢降），变化时向所有活跃接收端广播 SET_DELAY。
 */
class SourceSession(
    val sessionId: Long,
    val deviceName: String,
    private val clock: () -> Long = { MonotonicClock.nowUs() },
    private val send: (ByteArray, InetSocketAddress) -> Unit,
) {
    data class PeerInfo(
        val peerId: Int,
        val deviceIdHex: String,
        val address: InetSocketAddress,
        val lastSeenUs: Long,
        val preferredDelayMs: Int,
    )

    data class Snapshot(
        val receiverCount: Int,
        val delayMs: Int,
        val epoch: Long,
        val peers: List<PeerInfo>,
        val rejectedPackets: Long,
        val expiredPeers: Long,
    )

    private class Slot(
        val peerId: Int,
        val deviceIdHex: String,
        var address: InetSocketAddress,
        var lastSeenUs: Long,
        var preferredDelayMs: Int,
        var report: Report? = null,
    )

    private class Report(
        val receivedAtUs: Long,
        val adaptive: AdaptiveDelayController.ReceiverReport,
    )

    private val controller = AdaptiveDelayController(
        initialDelayMs = AdaptiveDelayController.INITIAL_DELAY_MS,
        initialEpoch = 1L,
    )
    private val slots = ArrayList<Slot>(MAX_RECEIVERS)
    private var nextPeerId = 1
    private var lastEvalUs = Long.MIN_VALUE / 2
    private var lastDelayChangeUs = Long.MIN_VALUE / 2
    private var rejectedPackets = 0L
    private var expiredPeers = 0L

    @Synchronized
    fun onPacket(data: ByteArray, length: Int, from: InetSocketAddress) {
        val pkt = Packet.decode(data, 0, length)
        if (pkt == null) {
            rejectedPackets++
            return
        }
        val now = clock()
        when (pkt.type) {
            PacketType.HELLO -> handleHello(pkt, from, now)
            PacketType.PING -> handlePing(pkt, from, now)
            PacketType.STATS -> handleStats(pkt, from, now)
            else -> rejectedPackets++
        }
    }

    private fun handleHello(pkt: Packet, from: InetSocketAddress, now: Long) {
        if (pkt.sessionId != 0L ||
            pkt.peerId != Protocol.INVALID_PEER_ID ||
            pkt.dstId != 0
        ) {
            rejectedPackets++
            return
        }
        val hello = HelloPayload.decode(pkt.payload, pkt.payload.size)
        if (hello == null) {
            rejectedPackets++
            return
        }
        val deviceIdHex = hex(hello.deviceId)
        val port = if (hello.localPort != 0) hello.localPort else from.port
        val addr = InetSocketAddress(from.address, port)

        var slot = slots.firstOrNull { it.deviceIdHex == deviceIdHex }
        if (slot != null) {
            val sameIp = sameAddress(slot.address, from)
            if (!sameIp && now - slot.lastSeenUs <= PEER_TIMEOUT_US) {
                // 活跃槽位不允许来自其他源 IP 的 HELLO 顶替（防伪造/串台）
                rejectedPackets++
                return
            }
            if (!sameIp) slot.report = null
            slot.address = addr
            slot.lastSeenUs = now
            slot.preferredDelayMs = hello.preferredDelayMs
        } else {
            if (slots.size >= MAX_RECEIVERS) {
                rejectedPackets++
                return
            }
            val peerId = allocatePeerId() ?: run {
                rejectedPackets++
                return
            }
            slot = Slot(
                peerId = peerId,
                deviceIdHex = deviceIdHex,
                address = addr,
                lastSeenUs = now,
                preferredDelayMs = hello.preferredDelayMs,
            )
            slots.add(slot)
        }

        val ack = HelloAckPayload(
            assignedPeerId = slot.peerId,
            delayMs = controller.delayMs,
            delayEpoch = controller.epoch,
        )
        val resp = Packet(
            type = PacketType.HELLO_ACK,
            sessionId = sessionId,
            peerId = Protocol.SOURCE_PEER_ID,
            dstId = slot.peerId,
            timestampUs = now,
            payload = HelloAckPayload.encode(ack),
        ).encode()
        send(resp, slot.address)
    }

    private fun handlePing(pkt: Packet, from: InetSocketAddress, now: Long) {
        if (pkt.sessionId != sessionId || pkt.dstId != Protocol.SOURCE_PEER_ID) {
            rejectedPackets++
            return
        }
        val slot = slots.firstOrNull { it.peerId == pkt.peerId }
        if (slot == null || !sameAddress(slot.address, from)) {
            rejectedPackets++
            return
        }
        slot.lastSeenUs = now
        val t1 = pkt.timestampUs
        val t2 = clock()
        val t3 = clock()
        val pong = PongPayload(
            echoT1 = t1,
            t2 = t2,
            t3 = t3,
            delayMs = controller.delayMs,
            delayEpoch = controller.epoch,
        )
        val resp = Packet(
            type = PacketType.PONG,
            sessionId = sessionId,
            peerId = Protocol.SOURCE_PEER_ID,
            dstId = slot.peerId,
            timestampUs = t3,
            payload = PongPayload.encode(pong),
        ).encode()
        send(resp, slot.address)
    }

    private fun handleStats(pkt: Packet, from: InetSocketAddress, now: Long) {
        if (pkt.sessionId != sessionId || pkt.dstId != Protocol.SOURCE_PEER_ID) {
            rejectedPackets++
            return
        }
        val slot = slots.firstOrNull { it.peerId == pkt.peerId }
        if (slot == null || !sameAddress(slot.address, from)) {
            rejectedPackets++
            return
        }
        val stats = StatsPayload.decode(pkt.payload, pkt.payload.size)
        if (stats == null) {
            rejectedPackets++
            return
        }
        slot.lastSeenUs = now
        slot.report = Report(
            receivedAtUs = now,
            adaptive = AdaptiveDelayController.ReceiverReport(
                suggestedDelayMs = stats.suggestedDelayMs,
                lateFrames = stats.lateFrames,
                underruns = stats.underruns,
                lossFrames = stats.lossFrames,
            ),
        )
    }

    @Synchronized
    fun onTick(nowUs: Long) {
        // 移除超时槽位
        val it = slots.iterator()
        while (it.hasNext()) {
            val s = it.next()
            if (nowUs - s.lastSeenUs > PEER_TIMEOUT_US) {
                it.remove()
                expiredPeers++
            }
        }

        if (nowUs - lastEvalUs < EVAL_INTERVAL_US) return
        lastEvalUs = nowUs

        val active = slots.toList()
        if (active.isEmpty()) {
            controller.update(nowUs, emptyList())
            return
        }
        val currentDelay = controller.delayMs
        val fresh = active.filter { s ->
            val r = s.report
            r != null && r.receivedAtUs > lastDelayChangeUs
        }
        val freshReports = fresh.mapNotNull { it.report?.adaptive }
        val urgent = freshReports.any { r ->
            r.lateFrames > 0 || r.underruns > 0 || r.lossFrames > 0 || r.suggestedDelayMs > currentDelay
        }
        val toUse = when {
            urgent -> freshReports
            fresh.size == active.size && active.isNotEmpty() -> freshReports
            else -> emptyList()
        }
        val decision = controller.update(nowUs, toUse)
        if (decision.changed) {
            val payload = SetDelayPayload.encode(SetDelayPayload(decision.delayMs, decision.epoch))
            for (s in active) {
                val msg = Packet(
                    type = PacketType.SET_DELAY,
                    sessionId = sessionId,
                    peerId = Protocol.SOURCE_PEER_ID,
                    dstId = s.peerId,
                    timestampUs = nowUs,
                    payload = payload,
                ).encode()
                send(msg, s.address)
            }
            lastDelayChangeUs = nowUs
            for (s in slots) s.report = null
        }
    }

    @Synchronized
    fun activeTargets(): List<InetSocketAddress> {
        val now = clock()
        return slots.filter { now - it.lastSeenUs <= PEER_TIMEOUT_US }.map { it.address }
    }

    fun buildAudioPacket(seq: Long, captureTsUs: Long, flags: Int, payload: ByteArray): ByteArray =
        Packet(
            type = PacketType.AUDIO,
            flags = flags,
            sessionId = sessionId,
            peerId = Protocol.SOURCE_PEER_ID,
            dstId = Protocol.BROADCAST_ID,
            seq = seq,
            timestampUs = captureTsUs,
            payload = payload,
        ).encode()

    @Synchronized
    fun currentDelayMs(): Int = controller.delayMs

    @Synchronized
    fun currentDelayUs(): Long = controller.delayMs * 1000L

    @Synchronized
    fun currentEpoch(): Long = controller.epoch

    @Synchronized
    fun snapshot(): Snapshot {
        val now = clock()
        val active = slots.filter { now - it.lastSeenUs <= PEER_TIMEOUT_US }
        return Snapshot(
            receiverCount = active.size,
            delayMs = controller.delayMs,
            epoch = controller.epoch,
            peers = active.sortedBy { it.peerId }.map {
                PeerInfo(it.peerId, it.deviceIdHex, it.address, it.lastSeenUs, it.preferredDelayMs)
            },
            rejectedPackets = rejectedPackets,
            expiredPeers = expiredPeers,
        )
    }

    private fun sameAddress(slotAddr: InetSocketAddress, from: InetSocketAddress): Boolean {
        val a = slotAddr.address ?: return false
        val b = from.address ?: return false
        return a.address.contentEquals(b.address)
    }

    private fun allocatePeerId(): Int? {
        var tries = 0
        while (tries < Protocol.MAX_PEER_ID) {
            val candidate = nextPeerId
            nextPeerId = if (candidate >= Protocol.MAX_PEER_ID) 1 else candidate + 1
            tries++
            if (slots.none { it.peerId == candidate }) return candidate
        }
        return null
    }

    companion object {
        const val PEER_TIMEOUT_US = 3_500_000L
        const val EVAL_INTERVAL_US = 1_000_000L
        const val MAX_RECEIVERS = 16
        private val rng = SecureRandom()

        fun newSessionId(): Long {
            while (true) {
                val v = rng.nextLong()
                if (v != 0L) return v
            }
        }

        private fun hex(bytes: ByteArray): String {
            val sb = StringBuilder(bytes.size * 2)
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                sb.append(HEX_CHARS[v ushr 4])
                sb.append(HEX_CHARS[v and 0x0F])
            }
            return sb.toString()
        }

        private const val HEX_CHARS = "0123456789abcdef"
    }
}
