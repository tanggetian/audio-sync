package com.audiostream.minisync

import com.audiostream.minisync.core.AudioQuality
import com.audiostream.minisync.core.HelloAckPayload
import com.audiostream.minisync.core.HelloPayload
import com.audiostream.minisync.core.McastAckPayload
import com.audiostream.minisync.core.McastProbePayload
import com.audiostream.minisync.core.Packet
import com.audiostream.minisync.core.PacketType
import com.audiostream.minisync.core.Protocol
import com.audiostream.minisync.core.SetTransportPayload
import com.audiostream.minisync.core.SourceSession
import com.audiostream.minisync.core.StatsPayload
import com.audiostream.minisync.core.TransportMode
import com.audiostream.minisync.core.TransportPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress

/** 源端会话测试：地址校验、动态连接数量与自适应延迟决策。 */
class SourceSessionTest {

    private var now = 1_000_000_000L
    private val sent = ArrayList<Pair<Packet, InetSocketAddress>>()
    private val session = SourceSession(
        sessionId = 99L,
        deviceName = "src",
        clock = { now },
        send = { data, addr -> Packet.decode(data, 0, data.size)?.let { sent.add(it to addr) } },
    )
    private val deviceId = ByteArray(16) { (it + 1).toByte() }

    private fun helloBytes(dev: ByteArray = deviceId, port: Int = 50000): ByteArray = Packet(
        type = PacketType.HELLO,
        sessionId = 0L,
        peerId = Protocol.INVALID_PEER_ID,
        dstId = 0,
        payload = HelloPayload.encode(HelloPayload(dev, port, 0)),
    ).encode()

    private fun pingBytes(peerId: Int, nowUs: Long = now): ByteArray = Packet(
        type = PacketType.PING,
        sessionId = 99L,
        peerId = peerId,
        dstId = Protocol.SOURCE_PEER_ID,
        timestampUs = nowUs,
    ).encode()

    private fun statsBytes(peerId: Int, suggested: Int = 300): ByteArray = Packet(
        type = PacketType.STATS,
        sessionId = 99L,
        peerId = peerId,
        dstId = Protocol.SOURCE_PEER_ID,
        timestampUs = now,
        payload = StatsPayload.encode(StatsPayload(120, 10, 1, 0, 0, 5, suggested)),
    ).encode()

    /** 构造 MCAST_ACK 包（回显 probeSeq）。 */
    private fun mcastAckBytes(sessionId: Long, peerId: Int, probeSeq: Long, nowUs: Long): ByteArray = Packet(
        type = PacketType.MCAST_ACK,
        sessionId = sessionId,
        peerId = peerId,
        dstId = Protocol.SOURCE_PEER_ID,
        seq = probeSeq,
        timestampUs = nowUs,
        payload = McastAckPayload.encode(McastAckPayload(probeSeq)),
    ).encode()

    /** 构造协议 v2 STATS 包（18B，含 rttMs 与 multicastRxFrames）。 */
    private fun statsV2Bytes(
        sessionId: Long,
        peerId: Int,
        nowUs: Long,
        multicastRxFrames: Int = 0,
        lateFrames: Int = 0,
        lossFrames: Int = 0,
        bufferedFrames: Int = 2,
        rttMs: Int = 12,
        suggestedDelayMs: Int = 160,
    ): ByteArray = Packet(
        type = PacketType.STATS,
        sessionId = sessionId,
        peerId = peerId,
        dstId = Protocol.SOURCE_PEER_ID,
        timestampUs = nowUs,
        payload = StatsPayload.encode(
            StatsPayload(
                maxTransitMs = 100,
                jitterMs = 5,
                lateFrames = lateFrames,
                lossFrames = lossFrames,
                underruns = 0,
                bufferedFrames = bufferedFrames,
                suggestedDelayMs = suggestedDelayMs,
                rttMs = rttMs,
                multicastRxFrames = multicastRxFrames,
            ),
        ),
    ).encode()

    /** 发送 PING 刷新槽位 lastSeenUs，避免多步测试中槽位超时移除。 */
    private fun keepAlive(s: SourceSession, peerId: Int, addr: InetSocketAddress, nowUs: Long) {
        val ping = pingBytes(peerId, nowUs)
        s.onPacket(ping, ping.size, addr)
    }

    /** AUTO 会话下完成 HELLO + 首次探测 + MCAST_ACK 确认，使会话进入 MULTICAST 模式。 */
    private fun enterMulticastViaAck(
        s: SourceSession,
        out: MutableList<Pair<Packet, InetSocketAddress>>,
        mc: MutableList<Packet>,
        t: Long,
        dev: ByteArray,
        addr: InetSocketAddress,
    ): HelloAckPayload {
        val h = helloBytes(dev, addr.port)
        s.onPacket(h, h.size, addr)
        val ack = HelloAckPayload.decode(
            out.last { it.first.type == PacketType.HELLO_ACK && it.second == addr }.first.payload,
        )!!
        s.onTick(t)
        val mack = mcastAckBytes(s.sessionId, ack.assignedPeerId, mc.last().seq, t)
        s.onPacket(mack, mack.size, addr)
        assertEquals(TransportMode.MULTICAST, s.transportMode())
        return ack
    }

    @Test
    fun controlPacketsFromForeignAddressAreRejected() {
        val addrA = InetSocketAddress("10.0.0.1", 50000)
        val addrB = InetSocketAddress("10.0.0.2", 50000)
        val hello = helloBytes()
        session.onPacket(hello, hello.size, addrA)
        val ack = sent.single().first
        assertEquals(PacketType.HELLO_ACK, ack.type)
        val peerId = HelloAckPayload.decode(ack.payload, ack.payload.size)!!.assignedPeerId
        sent.clear()

        // 合法地址的 PING 应回复 PONG
        val ping = pingBytes(peerId)
        session.onPacket(ping, ping.size, addrA)
        assertEquals(1, sent.size)
        assertEquals(PacketType.PONG, sent[0].first.type)
        assertEquals(addrA, sent[0].second)
        sent.clear()

        // 伪造源 IP 的 PING：拒绝，不回复
        session.onPacket(ping, ping.size, addrB)
        assertTrue("伪造地址 PING 不应收到 PONG", sent.isEmpty())
        val rejectedAfterPing = session.snapshot().rejectedPackets

        // 伪造地址冒用已知 deviceId 重新 HELLO：槽位地址未被改写
        session.onPacket(hello, hello.size, addrB)
        assertTrue("伪造地址 HELLO 不应收到 ACK", sent.isEmpty())
        assertTrue(session.snapshot().rejectedPackets > rejectedAfterPing)

        // 伪造地址 STATS 不应触发抬升
        val stats = statsBytes(peerId)
        session.onPacket(stats, stats.size, addrB)
        now += 1_000_000L
        session.onTick(now)
        assertEquals(160, session.snapshot().delayMs)

        // 原地址 STATS 仍可触发抬升（槽位未被顶替）
        sent.clear()
        session.onPacket(stats, stats.size, addrA)
        now += 1_000_000L
        session.onTick(now)
        val snap = session.snapshot()
        assertEquals(200, snap.delayMs)
    }

    @Test
    fun receiverCountIsUnlimited_beyondLegacy16Cap() {
        val count = 40
        for (i in 0 until count) {
            val addr = InetSocketAddress("10.0.0.${i + 1}", 50000 + i)
            val dev = ByteArray(16) { b -> if (b == 0) i.toByte() else b.toByte() }
            val hello = helloBytes(dev)
            session.onPacket(hello, hello.size, addr)
        }
        // 不再有 16 台上限：40 台不同设备全部收到 HELLO_ACK 且分配互不重复的 peerId
        assertEquals(count, sent.size)
        val acks = sent.map { HelloAckPayload.decode(it.first.payload, it.first.payload.size)!! }
        assertEquals(count, acks.map { it.assignedPeerId }.toSet().size)
        assertEquals(count, session.snapshot().receiverCount)

        // 第 40 台的 PING 同样能正常收到 PONG
        sent.clear()
        val lastPeer = acks.last().assignedPeerId
        val lastAddr = InetSocketAddress("10.0.0.$count", 50000 + count - 1)
        val ping = pingBytes(lastPeer)
        session.onPacket(ping, ping.size, lastAddr)
        assertEquals(PacketType.PONG, sent.single().first.type)
    }

    @Test
    fun autoTransport_probeAck_switchesToMulticast_thenFallsBackOnZeroStats() {
        var mcCount = 0
        val sent = ArrayList<Pair<Packet, InetSocketAddress>>()
        var now = 1_000_000_000L
        val s = SourceSession(
            sessionId = 99L, deviceName = "src", clock = { now },
            send = { data, addr -> Packet.decode(data, 0, data.size)?.let { sent.add(it to addr) } },
            sendMulticast = { _ -> mcCount++ },
        )
        val dev = ByteArray(16) { it.toByte() }
        val addr = InetSocketAddress("10.0.0.1", 50000)
        val hello = Packet(
            type = PacketType.HELLO,
            sessionId = 0L,
            peerId = Protocol.INVALID_PEER_ID,
            dstId = 0,
            payload = HelloPayload.encode(HelloPayload(dev, 50000, 0)),
        ).encode()
        s.onPacket(hello, hello.size, addr)
        val ackPkt = sent.last { it.first.type == PacketType.HELLO_ACK }.first
        val ack = HelloAckPayload.decode(ackPkt.payload, ackPkt.payload.size)!!
        assertEquals(TransportPolicy.AUTO.ordinal, ack.transportPolicy)
        assertEquals(TransportMode.UNICAST.ordinal, ack.transportMode) // 初始 UNICAST
        assertEquals(TransportMode.UNICAST, s.transportMode())
        // 触发首次探测
        s.onTick(now)
        assertTrue(mcCount >= 1)
        // MCAST_ACK 确认 -> 切换组播并广播 SET_TRANSPORT(MULTICAST)
        val mack = mcastAckBytes(99L, ack.assignedPeerId, 1L, now)
        s.onPacket(mack, mack.size, addr)
        assertEquals(TransportMode.MULTICAST, s.transportMode())
        val st = sent.last { it.first.type == PacketType.SET_TRANSPORT }.first
        val payload = SetTransportPayload.decode(st.payload, st.payload.size)!!
        assertEquals(TransportMode.MULTICAST.ordinal, payload.transportMode)
        assertEquals(1L, payload.epoch)
        // 组播状态下 STATS rx=0 需 1.5s 宽限期 + 连续两窗口
        sent.clear()
        var t = now + 1_600_000L
        now = t
        val z = statsV2Bytes(99L, ack.assignedPeerId, now, multicastRxFrames = 0)
        s.onPacket(z, z.size, addr)
        s.onTick(now)
        assertEquals(TransportMode.MULTICAST, s.transportMode())
        now += 1_000_000L
        s.onPacket(z, z.size, addr)
        s.onTick(now)
        assertEquals(TransportMode.UNICAST, s.transportMode())
        assertTrue(s.transportFallback())
        val fb = sent.last { it.first.type == PacketType.SET_TRANSPORT }.first
        val fbPayload = SetTransportPayload.decode(fb.payload, fb.payload.size)!!
        assertEquals(TransportMode.UNICAST.ordinal, fbPayload.transportMode)
        assertEquals(2L, fbPayload.epoch)
        val snap = s.snapshot()
        assertEquals(TransportMode.UNICAST, snap.transportMode)
        assertTrue(snap.transportFallback)
        assertEquals(2L, snap.transportEpoch)
    }

    @Test
    fun manualUnicast_noProbes_andStaysUnicastOnZeroStats() {
        // 强制单播：ACK 组播字段填 0；onTick 不发探测；STATS rx=0 不回退
        var mcCount = 0
        val out = ArrayList<Pair<Packet, InetSocketAddress>>()
        var t = 1_000_000_000L
        val s = SourceSession(
            sessionId = 99L, deviceName = "src", clock = { t },
            send = { data, addr -> Packet.decode(data, 0, data.size)?.let { out.add(it to addr) } },
            transportPolicy = TransportPolicy.UNICAST,
            sendMulticast = { mcCount++ },
        )
        assertEquals(TransportMode.UNICAST, s.transportMode())
        val addr = InetSocketAddress("10.0.0.1", 50000)
        val h = helloBytes()
        s.onPacket(h, h.size, addr)
        val ack = HelloAckPayload.decode(out.last { it.first.type == PacketType.HELLO_ACK }.first.payload)!!
        assertEquals(TransportPolicy.UNICAST.ordinal, ack.transportPolicy)
        assertEquals(TransportMode.UNICAST.ordinal, ack.transportMode)
        assertEquals(0, ack.multicastGroup)
        assertEquals(0, ack.multicastPort)
        out.clear()
        repeat(100) {
            t += 20_000L
            s.onTick(t)
        }
        assertEquals(0, mcCount)
        assertTrue(
            "强制单播不应发探测或切换指令",
            out.none { it.first.type == PacketType.MCAST_PROBE || it.first.type == PacketType.SET_TRANSPORT },
        )
        // 3 个 STATS 窗口 rx=0（已超过宽限期）也不应回退
        repeat(3) {
            t += 1_000_000L
            val st = statsV2Bytes(99L, ack.assignedPeerId, t, multicastRxFrames = 0)
            s.onPacket(st, st.size, addr)
            s.onTick(t)
        }
        assertEquals(TransportMode.UNICAST, s.transportMode())
        assertFalse(s.transportFallback())
        assertEquals(0L, s.snapshot().transportEpoch)
    }

    @Test
    fun manualMulticast_zeroReception_fallsBackAfterTwoWindows() {
        // 强制组播：初始 MULTICAST；ACK 带组播地址；不发探测；宽限期后连续两个零接收窗口回退单播
        var mcCount = 0
        val out = ArrayList<Pair<Packet, InetSocketAddress>>()
        var t = 1_000_000_000L
        val s = SourceSession(
            sessionId = 99L, deviceName = "src", clock = { t },
            send = { data, addr -> Packet.decode(data, 0, data.size)?.let { out.add(it to addr) } },
            transportPolicy = TransportPolicy.MULTICAST,
            sendMulticast = { mcCount++ },
        )
        assertEquals(TransportMode.MULTICAST, s.transportMode())
        val addr = InetSocketAddress("10.0.0.1", 50000)
        val h = helloBytes()
        s.onPacket(h, h.size, addr)
        val ack = HelloAckPayload.decode(out.last { it.first.type == PacketType.HELLO_ACK }.first.payload)!!
        assertEquals(TransportPolicy.MULTICAST.ordinal, ack.transportPolicy)
        assertEquals(TransportMode.MULTICAST.ordinal, ack.transportMode)
        assertEquals(s.multicastGroupId(), ack.multicastGroup)
        assertEquals(Protocol.AUDIO_PORT, ack.multicastPort)
        out.clear()
        repeat(150) {
            t += 20_000L
            s.onTick(t)
        }
        assertEquals(0, mcCount)
        assertTrue(
            "强制组播不应发探测，回退前不应下发切换指令",
            out.none { it.first.type == PacketType.MCAST_PROBE || it.first.type == PacketType.SET_TRANSPORT },
        )
        // 宽限期后第一个零接收窗口：仍保持组播
        t += 1_000_000L
        val z1 = statsV2Bytes(99L, ack.assignedPeerId, t, multicastRxFrames = 0)
        s.onPacket(z1, z1.size, addr)
        assertEquals(TransportMode.MULTICAST, s.transportMode())
        // 第二个连续零接收窗口：回退单播、epoch+1 并逐个单播 SET_TRANSPORT(UNICAST)
        t += 1_000_000L
        val z2 = statsV2Bytes(99L, ack.assignedPeerId, t, multicastRxFrames = 0)
        s.onPacket(z2, z2.size, addr)
        assertEquals(TransportMode.UNICAST, s.transportMode())
        assertTrue(s.transportFallback())
        assertEquals(1L, s.snapshot().transportEpoch)
        val fb = out.last { it.first.type == PacketType.SET_TRANSPORT }.first
        val fbPayload = SetTransportPayload.decode(fb.payload, fb.payload.size)!!
        assertEquals(TransportMode.UNICAST.ordinal, fbPayload.transportMode)
        assertEquals(1L, fbPayload.epoch)
    }

    @Test
    fun multicast_lossyReception_fallsBackAfterTwoConsecutiveWindows() {
        // 手动组播收到组播帧即刷新“组播已确认”；持续明显丢包（连续两个窗口 >=3 帧）回退单播，
        // 中间出现孤立少量丢包则清零连续计数，避免偶发丢包误回退。
        val mc = ArrayList<Packet>()
        val out = ArrayList<Pair<Packet, InetSocketAddress>>()
        var t = 1_000_000_000L
        val s = SourceSession(
            sessionId = 99L, deviceName = "src", clock = { t },
            send = { data, addr -> Packet.decode(data, 0, data.size)?.let { out.add(it to addr) } },
            transportPolicy = TransportPolicy.MULTICAST,
            sendMulticast = { bytes -> Packet.decode(bytes, 0, bytes.size)?.let { mc.add(it) } },
        )
        val addr = InetSocketAddress("10.0.0.1", 50000)
        val h = helloBytes()
        s.onPacket(h, h.size, addr)
        val ack = HelloAckPayload.decode(out.last { it.first.type == PacketType.HELLO_ACK }.first.payload)!!
        t += SourceSession.MCAST_GRACE_US + 100_000L
        out.clear()

        // 首个丢包窗口：1 窗口不立即回退，且 rx>0 刷新组播确认
        val lossy1 = statsV2Bytes(99L, ack.assignedPeerId, t, multicastRxFrames = 200, lossFrames = 3)
        s.onPacket(lossy1, lossy1.size, addr)
        assertTrue(s.snapshot().peers.single().mcastConfirmed)
        assertEquals(TransportMode.MULTICAST, s.transportMode())
        // 孤立少量丢包（<3 帧）重置连续计数，随后再次出现明显丢包也只从 1 重新计数
        t += 1_000_000L
        val isolated = statsV2Bytes(99L, ack.assignedPeerId, t, multicastRxFrames = 200, lossFrames = 1)
        s.onPacket(isolated, isolated.size, addr)
        t += 1_000_000L
        val l1 = statsV2Bytes(99L, ack.assignedPeerId, t, multicastRxFrames = 200, lossFrames = 4)
        s.onPacket(l1, l1.size, addr)
        assertEquals(TransportMode.MULTICAST, s.transportMode())
        // 第二个连续明显丢包窗口：回退单播并下发 SET_TRANSPORT(UNICAST)
        t += 1_000_000L
        val l2 = statsV2Bytes(99L, ack.assignedPeerId, t, multicastRxFrames = 200, lossFrames = 5)
        s.onPacket(l2, l2.size, addr)
        assertEquals(TransportMode.UNICAST, s.transportMode())
        assertTrue(s.transportFallback())
        assertEquals(1L, s.snapshot().transportEpoch)
        val fb = out.last { it.first.type == PacketType.SET_TRANSPORT }.first
        assertEquals(TransportMode.UNICAST.ordinal, SetTransportPayload.decode(fb.payload, fb.payload.size)!!.transportMode)
    }

    @Test
    fun autoTransport_probeTimeout_resolvesUnicastOnce_andIgnoresLateAck() {
        val mc = ArrayList<Packet>()
        val out = ArrayList<Pair<Packet, InetSocketAddress>>()
        var t = 1_000_000_000L
        val s = SourceSession(
            sessionId = 99L, deviceName = "src", clock = { t },
            send = { data, addr -> Packet.decode(data, 0, data.size)?.let { out.add(it to addr) } },
            sendMulticast = { bytes -> Packet.decode(bytes, 0, bytes.size)?.let { mc.add(it) } },
        )
        val addr = InetSocketAddress("10.0.0.1", 50000)
        val h = helloBytes()
        s.onPacket(h, h.size, addr)
        val ack = HelloAckPayload.decode(out.last { it.first.type == PacketType.HELLO_ACK }.first.payload)!!
        val start = t
        out.clear()

        // 首探立即发出：包格式为 MCAST_PROBE（广播目标 + probeSeq 负载）
        s.onTick(start)
        assertEquals(1, mc.size)
        val p0 = mc[0]
        assertEquals(PacketType.MCAST_PROBE, p0.type)
        assertEquals(99L, p0.sessionId)
        assertEquals(Protocol.SOURCE_PEER_ID, p0.peerId)
        assertEquals(Protocol.BROADCAST_ID, p0.dstId)
        assertEquals(1L, p0.seq)
        assertEquals(start, p0.timestampUs)
        assertEquals(1L, McastProbePayload.decode(p0.payload, p0.payload.size)!!.probeSeq)

        // 每 100ms 一次探测，800ms 到点前不判定超时
        for (i in 1..7) {
            t = start + i * SourceSession.PROBE_INTERVAL_US
            s.onTick(t)
        }
        assertEquals(8, mc.size)
        assertEquals(TransportMode.UNICAST, s.transportMode())
        assertTrue(out.none { it.first.type == PacketType.SET_TRANSPORT })

        // 800ms 到点：固定单播并广播 SET_TRANSPORT(UNICAST, epoch=1)
        t = start + SourceSession.PROBE_TIMEOUT_US
        s.onTick(t)
        assertEquals(9, mc.size)
        assertEquals(TransportMode.UNICAST, s.transportMode())
        assertEquals(1L, s.snapshot().transportEpoch)
        assertFalse(s.transportFallback())
        val stList = out.filter { it.first.type == PacketType.SET_TRANSPORT }
        assertEquals(1, stList.size)
        assertEquals(addr, stList[0].second)
        val stp = SetTransportPayload.decode(stList[0].first.payload, stList[0].first.payload.size)!!
        assertEquals(TransportMode.UNICAST.ordinal, stp.transportMode)
        assertEquals(1L, stp.epoch)

        // 固定单播后不再探测、不再下发切换指令
        repeat(100) {
            t += 20_000L
            s.onTick(t)
        }
        assertEquals(9, mc.size)
        assertEquals(1, out.count { it.first.type == PacketType.SET_TRANSPORT })

        // 迟到的 MCAST_ACK 不得让会话切回组播
        val lateAck = mcastAckBytes(99L, ack.assignedPeerId, 1L, t)
        s.onPacket(lateAck, lateAck.size, addr)
        assertEquals(TransportMode.UNICAST, s.transportMode())
        assertEquals(1, out.count { it.first.type == PacketType.SET_TRANSPORT })
        assertTrue(s.snapshot().peers.single().mcastConfirmed)
    }

    @Test
    fun autoTransport_newPeerDuringProbing_restartsTimeout_andRequiresAllConfirm() {
        val mc = ArrayList<Packet>()
        val out = ArrayList<Pair<Packet, InetSocketAddress>>()
        var t = 1_000_000_000L
        val s = SourceSession(
            sessionId = 99L, deviceName = "src", clock = { t },
            send = { data, addr -> Packet.decode(data, 0, data.size)?.let { out.add(it to addr) } },
            sendMulticast = { bytes -> Packet.decode(bytes, 0, bytes.size)?.let { mc.add(it) } },
        )
        val addrA = InetSocketAddress("10.0.0.1", 50000)
        val addrB = InetSocketAddress("10.0.0.2", 50001)
        val devA = ByteArray(16) { 1 }
        val devB = ByteArray(16) { 2 }
        val t0 = t
        val hA = helloBytes(devA, 50000)
        s.onPacket(hA, hA.size, addrA)
        val ackA = HelloAckPayload.decode(
            out.last { it.first.type == PacketType.HELLO_ACK && it.second == addrA }.first.payload,
        )!!
        s.onTick(t)
        assertEquals(1, mc.size)

        // 探测进行中第二个接收端加入：探测总超时重新计时
        t = t0 + 50_000L
        val hB = helloBytes(devB, 50001)
        s.onPacket(hB, hB.size, addrB)
        val ackB = HelloAckPayload.decode(
            out.last { it.first.type == PacketType.HELLO_ACK && it.second == addrB }.first.payload,
        )!!
        val resetT = t
        s.onTick(t) // 距上次探测仅 50ms，不重发
        assertEquals(1, mc.size)

        // 只有 A 确认：仍有 B 未确认，不得切组播
        val mackA = mcastAckBytes(99L, ackA.assignedPeerId, 1L, t)
        s.onPacket(mackA, mackA.size, addrA)
        assertEquals(TransportMode.UNICAST, s.transportMode())

        // 原起点 +800ms（距重置仅 750ms）不得超时
        t = t0 + SourceSession.PROBE_TIMEOUT_US
        s.onTick(t)
        assertEquals(2, mc.size)
        assertEquals(TransportMode.UNICAST, s.transportMode())
        assertTrue("重置计时后不得在原 800ms 到点超时", out.none { it.first.type == PacketType.SET_TRANSPORT })

        // 重置后 799999us 仍未超时
        t = resetT + SourceSession.PROBE_TIMEOUT_US - 1_000L
        s.onTick(t)
        assertEquals(TransportMode.UNICAST, s.transportMode())
        assertTrue(out.none { it.first.type == PacketType.SET_TRANSPORT })

        // B 在超时前确认 -> 全部确认，切入组播并逐个单播 SET_TRANSPORT(MULTICAST, epoch=1)
        val mackB = mcastAckBytes(99L, ackB.assignedPeerId, mc.last().seq, t)
        s.onPacket(mackB, mackB.size, addrB)
        assertEquals(TransportMode.MULTICAST, s.transportMode())
        assertEquals(1L, s.snapshot().transportEpoch)
        val sts = out.filter { it.first.type == PacketType.SET_TRANSPORT }
        assertEquals(2, sts.size)
        assertEquals(setOf(addrA, addrB), sts.map { it.second }.toSet())
        assertEquals(
            setOf(ackA.assignedPeerId, ackB.assignedPeerId),
            sts.map { it.first.dstId }.toSet(),
        )
        for ((pkt, _) in sts) {
            val p = SetTransportPayload.decode(pkt.payload, pkt.payload.size)!!
            assertEquals(TransportMode.MULTICAST.ordinal, p.transportMode)
            assertEquals(1L, p.epoch)
        }
    }

    @Test
    fun multicast_newPeer_respectsGrace_probeAckConfirms_andZeroStatsFallback() {
        val mc = ArrayList<Packet>()
        val out = ArrayList<Pair<Packet, InetSocketAddress>>()
        var t = 1_000_000_000L
        val s = SourceSession(
            sessionId = 99L, deviceName = "src", clock = { t },
            send = { data, addr -> Packet.decode(data, 0, data.size)?.let { out.add(it to addr) } },
            sendMulticast = { bytes -> Packet.decode(bytes, 0, bytes.size)?.let { mc.add(it) } },
        )
        val addrA = InetSocketAddress("10.0.0.1", 50000)
        val addrB = InetSocketAddress("10.0.0.2", 50001)
        val t0 = t
        val ackA = enterMulticastViaAck(s, out, mc, t0, ByteArray(16) { 1 }, addrA)
        out.clear()
        mc.clear()

        // 组播模式下每 1s 周期探测
        t = t0 + 1_000_000L
        s.onTick(t)
        assertEquals(1, mc.size)
        val probe1 = mc[0]
        assertEquals(PacketType.MCAST_PROBE, probe1.type)
        assertEquals(99L, probe1.sessionId)
        assertEquals(Protocol.SOURCE_PEER_ID, probe1.peerId)
        assertEquals(Protocol.BROADCAST_ID, probe1.dstId)
        assertEquals(2L, probe1.seq)
        assertEquals(2L, McastProbePayload.decode(probe1.payload, probe1.payload.size)!!.probeSeq)

        // 组播进行中新接收端 B 加入：ACK 带 MULTICAST/组播地址；槽位初始未确认（不重置已有槽位）
        t = t0 + 1_500_000L
        val joinT = t
        val hB = helloBytes(ByteArray(16) { 2 }, 50001)
        s.onPacket(hB, hB.size, addrB)
        val ackB = HelloAckPayload.decode(
            out.last { it.first.type == PacketType.HELLO_ACK && it.second == addrB }.first.payload,
        )!!
        assertEquals(TransportPolicy.AUTO.ordinal, ackB.transportPolicy)
        assertEquals(TransportMode.MULTICAST.ordinal, ackB.transportMode)
        assertEquals(s.multicastGroupId(), ackB.multicastGroup)
        assertEquals(Protocol.AUDIO_PORT, ackB.multicastPort)
        assertTrue(out.none { it.first.type == PacketType.SET_TRANSPORT })
        val peerB0 = s.snapshot().peers.first { it.peerId == ackB.assignedPeerId }
        assertFalse(peerB0.mcastConfirmed)
        assertTrue(s.snapshot().peers.first { it.peerId == ackA.assignedPeerId }.mcastConfirmed)

        // 下一个 1s 探测由 B 回 ACK -> 确认，但已在组播不触发切换
        t = t0 + 2_000_000L
        s.onTick(t)
        assertEquals(2, mc.size)
        val probe2 = mc[1]
        assertEquals(3L, probe2.seq)
        val mackB = mcastAckBytes(99L, ackB.assignedPeerId, probe2.seq, t)
        s.onPacket(mackB, mackB.size, addrB)
        assertTrue(s.snapshot().peers.first { it.peerId == ackB.assignedPeerId }.mcastConfirmed)
        assertTrue(out.none { it.first.type == PacketType.SET_TRANSPORT })

        // 宽限期内（加入后 1.0s < 1.5s）STATS rx=0 不计入失败窗口
        t = joinT + 1_000_000L
        keepAlive(s, ackA.assignedPeerId, addrA, t)
        val pre = statsV2Bytes(99L, ackB.assignedPeerId, t, multicastRxFrames = 0)
        s.onPacket(pre, pre.size, addrB)
        s.onTick(t)
        assertEquals(TransportMode.MULTICAST, s.transportMode())
        // 宽限期刚满（加入后 1.5s）第一个 rx=0 窗口 -> 仍保持组播
        t = joinT + SourceSession.MCAST_GRACE_US
        keepAlive(s, ackA.assignedPeerId, addrA, t)
        val z1 = statsV2Bytes(99L, ackB.assignedPeerId, t, multicastRxFrames = 0)
        s.onPacket(z1, z1.size, addrB)
        s.onTick(t)
        assertEquals(
            "宽限期内 rx=0 不应计数：宽限期后仅一个窗口不得回退",
            TransportMode.MULTICAST,
            s.transportMode(),
        )

        // rx>0 重置零接收窗口计数并确认组播
        t = joinT + 2_500_000L
        keepAlive(s, ackA.assignedPeerId, addrA, t)
        val ok = statsV2Bytes(99L, ackB.assignedPeerId, t, multicastRxFrames = 6)
        s.onPacket(ok, ok.size, addrB)
        s.onTick(t)
        assertEquals(TransportMode.MULTICAST, s.transportMode())
        assertEquals(6, s.snapshot().peers.first { it.peerId == ackB.assignedPeerId }.multicastRxFrames)
        // 之后一个 rx=0 窗口不得立即回退（证明 rx>0 已重置计数）
        t = joinT + 3_500_000L
        keepAlive(s, ackA.assignedPeerId, addrA, t)
        val z2 = statsV2Bytes(99L, ackB.assignedPeerId, t, multicastRxFrames = 0)
        s.onPacket(z2, z2.size, addrB)
        s.onTick(t)
        assertEquals("rx>0 应重置计数：首个零窗口不得回退", TransportMode.MULTICAST, s.transportMode())

        // 第二个连续 rx=0 窗口 -> 回退单播，并逐个单播 SET_TRANSPORT(UNICAST, epoch=2)
        t = joinT + 4_500_000L
        keepAlive(s, ackA.assignedPeerId, addrA, t)
        val z3 = statsV2Bytes(99L, ackB.assignedPeerId, t, multicastRxFrames = 0)
        s.onPacket(z3, z3.size, addrB)
        assertEquals(TransportMode.UNICAST, s.transportMode())
        assertTrue(s.transportFallback())
        val fbSts = out.filter {
            it.first.type == PacketType.SET_TRANSPORT &&
                SetTransportPayload.decode(it.first.payload, it.first.payload.size)!!.transportMode ==
                    TransportMode.UNICAST.ordinal
        }
        assertEquals(2, fbSts.size)
        assertEquals(setOf(addrA, addrB), fbSts.map { it.second }.toSet())
        for ((pkt, _) in fbSts) {
            val p = SetTransportPayload.decode(pkt.payload, pkt.payload.size)!!
            assertEquals(TransportMode.UNICAST.ordinal, p.transportMode)
            assertEquals(2L, p.epoch)
        }
        val snap = s.snapshot()
        assertEquals(TransportMode.UNICAST, snap.transportMode)
        assertTrue(snap.transportFallback)
        assertEquals(2L, snap.transportEpoch)

        // 回退后同一会话不再探测、不再切回（迟到 MCAST_ACK 无效）
        val mcBefore = mc.size
        val stBefore = out.count { it.first.type == PacketType.SET_TRANSPORT }
        t += 2_000_000L
        keepAlive(s, ackA.assignedPeerId, addrA, t)
        val lateAck = mcastAckBytes(99L, ackB.assignedPeerId, 99L, t)
        s.onPacket(lateAck, lateAck.size, addrB)
        s.onTick(t)
        assertEquals(TransportMode.UNICAST, s.transportMode())
        assertEquals("回退后不应继续发送组播探测", mcBefore, mc.size)
        assertEquals("回退后不应再次下发 SET_TRANSPORT", stBefore, out.count { it.first.type == PacketType.SET_TRANSPORT })
    }

    @Test
    fun autoTransport_multicastStopsProbingWhenAllPeersExpire() {
        val mc = ArrayList<Packet>()
        val out = ArrayList<Pair<Packet, InetSocketAddress>>()
        var t = 1_000_000_000L
        val s = SourceSession(
            sessionId = 99L, deviceName = "src", clock = { t },
            send = { data, addr -> Packet.decode(data, 0, data.size)?.let { out.add(it to addr) } },
            sendMulticast = { bytes -> Packet.decode(bytes, 0, bytes.size)?.let { mc.add(it) } },
        )
        val addrA = InetSocketAddress("10.0.0.1", 50000)
        enterMulticastViaAck(s, out, mc, t, ByteArray(16) { 1 }, addrA)
        assertEquals(TransportMode.MULTICAST, s.transportMode())
        val mcAfterSwitch = mc.size
        out.clear()

        // 不再收到任何接收端包：超过 PEER_TIMEOUT 后 onTick 移除全部槽位
        t += SourceSession.PEER_TIMEOUT_US + 100_000L
        s.onTick(t)
        assertEquals(0, s.snapshot().receiverCount)
        assertTrue("无活跃接收端时音频单播目标应为空", s.activeTargets().isEmpty())
        assertEquals("接收端全部超时后不得再发探测包", mcAfterSwitch, mc.size)

        // 之后数秒持续推进时钟：不得继续周期探测，也不得切换/回退传输模式
        repeat(40) {
            t += 100_000L
            s.onTick(t)
        }
        assertEquals("全部接收端移除后应停止组播探测", mcAfterSwitch, mc.size)
        assertEquals(TransportMode.MULTICAST, s.transportMode())
        assertFalse(s.transportFallback())
        assertEquals(0, out.count { it.first.type == PacketType.SET_TRANSPORT })
        assertEquals(1L, s.snapshot().transportEpoch)
    }

    @Test
    fun autoTransport_multicastResumesProbingAfterIdleGapOnNewHello() {
        val mc = ArrayList<Packet>()
        val out = ArrayList<Pair<Packet, InetSocketAddress>>()
        var t = 1_000_000_000L
        val s = SourceSession(
            sessionId = 99L, deviceName = "src", clock = { t },
            send = { data, addr -> Packet.decode(data, 0, data.size)?.let { out.add(it to addr) } },
            sendMulticast = { bytes -> Packet.decode(bytes, 0, bytes.size)?.let { mc.add(it) } },
        )
        val addrA = InetSocketAddress("10.0.0.1", 50000)
        enterMulticastViaAck(s, out, mc, t, ByteArray(16) { 1 }, addrA)
        out.clear()
        // 推进到超过 PEER_TIMEOUT，让唯一接收端在 onTick 中被移除；随后空闲 5 秒不应再产生探测包
        t += SourceSession.PEER_TIMEOUT_US + 100_000L
        s.onTick(t)
        assertEquals(0, s.snapshot().receiverCount)
        repeat(50) {
            t += 100_000L
            s.onTick(t)
        }
        val mcIdle = mc.size
        assertEquals("全部接收端移除后空闲期间不应发送探测包", 1, mcIdle)

        // 新 HELLO 到来：保持组播模式，新槽位初始未确认，下一次 tick 立即恢复探测
        val addrB = InetSocketAddress("10.0.0.2", 50001)
        val hB = helloBytes(ByteArray(16) { 2 }, 50001)
        s.onPacket(hB, hB.size, addrB)
        val ackB = HelloAckPayload.decode(
            out.last { it.first.type == PacketType.HELLO_ACK && it.second == addrB }.first.payload,
        )!!
        assertEquals(TransportMode.MULTICAST.ordinal, ackB.transportMode)
        assertTrue(out.none { it.first.type == PacketType.SET_TRANSPORT })
        s.onTick(t)
        assertEquals("新接收端加入后应恢复组播周期探测", mcIdle + 1, mc.size)
        val probe = mc.last()
        assertEquals(PacketType.MCAST_PROBE, probe.type)
        assertFalse("新槽位初始应为未确认", s.snapshot().peers.single().mcastConfirmed)

        // 新接收端回 ACK：确认组播可达，仍保持组播且不重复下发 SET_TRANSPORT
        val mackB = mcastAckBytes(99L, ackB.assignedPeerId, probe.seq, t)
        s.onPacket(mackB, mackB.size, addrB)
        assertEquals(TransportMode.MULTICAST, s.transportMode())
        assertTrue(s.snapshot().peers.single().mcastConfirmed)
        assertEquals(listOf(addrB), s.activeTargets())
        assertTrue(out.none { it.first.type == PacketType.SET_TRANSPORT })
        assertEquals(1L, s.snapshot().transportEpoch)
    }

    @Test
    fun multicast_newPeerHello_probesPromptlyWithoutWaitingInterval() {
        val mc = ArrayList<Packet>()
        val out = ArrayList<Pair<Packet, InetSocketAddress>>()
        var t = 1_000_000_000L
        val s = SourceSession(
            sessionId = 99L, deviceName = "src", clock = { t },
            send = { data, addr -> Packet.decode(data, 0, data.size)?.let { out.add(it to addr) } },
            sendMulticast = { bytes -> Packet.decode(bytes, 0, bytes.size)?.let { mc.add(it) } },
        )
        val addrA = InetSocketAddress("10.0.0.1", 50000)
        val addrB = InetSocketAddress("10.0.0.2", 50001)
        val ackA = enterMulticastViaAck(s, out, mc, t, ByteArray(16) { 1 }, addrA)
        // 进入组播 1s 后发出周期探测
        t += 1_000_000L
        keepAlive(s, ackA.assignedPeerId, addrA, t)
        s.onTick(t)
        assertEquals(2, mc.size)
        val lastPeriodicT = t

        // 周期探测后仅 100ms 新接收端 HELLO 加入：下一次 tick 立即补发探测，无需等满 1s
        t = lastPeriodicT + 100_000L
        val hB = helloBytes(ByteArray(16) { 2 }, 50001)
        s.onPacket(hB, hB.size, addrB)
        s.onTick(t)
        assertEquals("新接收端加入时应立即发探测包", 3, mc.size)
        assertEquals(PacketType.MCAST_PROBE, mc.last().type)
        assertTrue(
            "已有接收端确认状态不应被新接收端重置",
            s.snapshot().peers.first { it.peerId == ackA.assignedPeerId }.mcastConfirmed,
        )
    }

    @Test
    fun autoTransport_probingAbandonedWhenAllPeersExpire_doesNotPinUnicast() {
        val mc = ArrayList<Packet>()
        val out = ArrayList<Pair<Packet, InetSocketAddress>>()
        var t = 1_000_000_000L
        val s = SourceSession(
            sessionId = 99L, deviceName = "src", clock = { t },
            send = { data, addr -> Packet.decode(data, 0, data.size)?.let { out.add(it to addr) } },
            sendMulticast = { bytes -> Packet.decode(bytes, 0, bytes.size)?.let { mc.add(it) } },
        )
        val addrA = InetSocketAddress("10.0.0.1", 50000)
        val hA = helloBytes(ByteArray(16) { 1 }, 50000)
        s.onPacket(hA, hA.size, addrA)
        val t0 = t
        s.onTick(t)
        assertEquals("HELLO 后应开始探测", 1, mc.size)
        out.clear()

        // 尚未确认前接收端全部超时（超过 PEER_TIMEOUT 且超过 PROBE_TIMEOUT）：
        // 应放弃探测但不固定单播、不递增 transportEpoch、不下发 SET_TRANSPORT
        t = t0 + SourceSession.PEER_TIMEOUT_US + 100_000L
        s.onTick(t)
        assertEquals(0, s.snapshot().receiverCount)
        assertEquals(TransportMode.UNICAST, s.transportMode())
        assertEquals("放弃探测不应固定单播", 0L, s.snapshot().transportEpoch)
        assertFalse(s.transportFallback())
        assertTrue("无接收端时不得下发 SET_TRANSPORT", out.none { it.first.type == PacketType.SET_TRANSPORT })
        assertEquals("放弃探测后不得再发探测包", 1, mc.size)

        // 随后 3 秒无接收端：不得继续探测，也不得自动判定超时固定单播
        repeat(30) {
            t += 100_000L
            s.onTick(t)
        }
        assertEquals(1, mc.size)
        assertEquals(0L, s.snapshot().transportEpoch)
        assertTrue(out.none { it.first.type == PacketType.SET_TRANSPORT })

        // 新接收端 HELLO 仍可重新探测，并经 MCAST_ACK 切入组播
        val addrB = InetSocketAddress("10.0.0.2", 50001)
        val hB = helloBytes(ByteArray(16) { 2 }, 50001)
        s.onPacket(hB, hB.size, addrB)
        val ackB = HelloAckPayload.decode(
            out.last { it.first.type == PacketType.HELLO_ACK && it.second == addrB }.first.payload,
        )!!
        assertEquals(TransportMode.UNICAST.ordinal, ackB.transportMode)
        s.onTick(t)
        assertEquals("新 HELLO 应重新开始探测", 2, mc.size)
        assertEquals(PacketType.MCAST_PROBE, mc.last().type)
        val mackB = mcastAckBytes(99L, ackB.assignedPeerId, mc.last().seq, t)
        s.onPacket(mackB, mackB.size, addrB)
        assertEquals(TransportMode.MULTICAST, s.transportMode())
        assertEquals(1L, s.snapshot().transportEpoch)
        val st = out.last { it.first.type == PacketType.SET_TRANSPORT }
        assertEquals(addrB, st.second)
        val stp = SetTransportPayload.decode(st.first.payload, st.first.payload.size)!!
        assertEquals(TransportMode.MULTICAST.ordinal, stp.transportMode)
        assertEquals(1L, stp.epoch)
        assertEquals(1, s.snapshot().receiverCount)
    }

    @Test
    fun helloAck_v2FieldsReflectQualityPolicy_andMulticastGroupDerivation() {
        // 组播组基址与派生公式：239.255.X.Y，X/Y 落在 1..254
        assertEquals(0xEFFF0000.toInt(), SourceSession.MCAST_GROUP_BASE)
        assertEquals(0xEFFF0101.toInt(), SourceSession.multicastGroupForSession(0L))
        assertEquals(0xEFFF0164.toInt(), SourceSession.multicastGroupForSession(99L))
        assertEquals(0xEFFF0101.toInt(), SourceSession.multicastGroupForSession(254L))
        assertEquals(0xEFFF0102.toInt(), SourceSession.multicastGroupForSession(255L))
        for (sid in listOf(1L, 256L, 0x1234L, -1L, 0x0102030405060708L)) {
            val g = SourceSession.multicastGroupForSession(sid)
            assertEquals(239, (g ushr 24) and 0xFF)
            assertEquals(255, (g ushr 16) and 0xFF)
            assertTrue(((g ushr 8) and 0xFF) in 1..254)
            assertTrue((g and 0xFF) in 1..254)
        }

        // 无损档 + AUTO：ACK 填 PCM/5ms/1536kbps、初始 UNICAST 与派生组播地址
        val out = ArrayList<Pair<Packet, InetSocketAddress>>()
        val t = 2_000_000_000L
        val s = SourceSession(
            sessionId = 99L, deviceName = "src", clock = { t },
            send = { data, addr -> Packet.decode(data, 0, data.size)?.let { out.add(it to addr) } },
            quality = AudioQuality.LOSSLESS,
            transportPolicy = TransportPolicy.AUTO,
        )
        assertEquals(0xEFFF0164.toInt(), s.multicastGroupId())
        assertEquals(Protocol.AUDIO_PORT, s.multicastPort())
        val mcAddr = s.multicastSocketAddress()
        assertEquals("239.255.1.100", mcAddr.address.hostAddress)
        assertEquals(Protocol.AUDIO_PORT, mcAddr.port)
        val addr = InetSocketAddress("10.0.0.1", 50000)
        val h = helloBytes()
        s.onPacket(h, h.size, addr)
        val ack = HelloAckPayload.decode(out.last().first.payload)!!
        assertEquals(HelloAckPayload.FORMAT_PCM, ack.audioFormat)
        assertEquals(5, ack.frameDurationMs)
        assertEquals(1536, ack.bitrateKbps)
        assertEquals(TransportPolicy.AUTO.ordinal, ack.transportPolicy)
        assertEquals(TransportMode.UNICAST.ordinal, ack.transportMode)
        assertEquals(0xEFFF0164.toInt(), ack.multicastGroup)
        assertEquals(Protocol.AUDIO_PORT, ack.multicastPort)
        val snap = s.snapshot()
        assertEquals(HelloAckPayload.FORMAT_PCM, snap.audioFormat)
        assertEquals(5, snap.frameDurationMs)
        assertEquals(1536, snap.bitrateKbps)
        assertEquals(TransportPolicy.AUTO, snap.transportPolicy)
        assertEquals(TransportMode.UNICAST, snap.transportMode)
        assertFalse(snap.transportFallback)
        assertEquals(0xEFFF0164.toInt(), snap.multicastGroup)
        assertEquals(Protocol.AUDIO_PORT, snap.multicastPort)
        assertEquals(0L, snap.transportEpoch)

        // 默认标准档 + 强制单播：ACK 组播字段填 0，但会话仍保留派生组播地址
        val out2 = ArrayList<Pair<Packet, InetSocketAddress>>()
        val s2 = SourceSession(
            sessionId = 99L, deviceName = "src", clock = { t },
            send = { data, target -> Packet.decode(data, 0, data.size)?.let { out2.add(it to target) } },
            transportPolicy = TransportPolicy.UNICAST,
        )
        s2.onPacket(h, h.size, addr)
        val ack2 = HelloAckPayload.decode(out2.last().first.payload)!!
        assertEquals(HelloAckPayload.FORMAT_OPUS, ack2.audioFormat)
        assertEquals(20, ack2.frameDurationMs)
        assertEquals(256, ack2.bitrateKbps)
        assertEquals(TransportPolicy.UNICAST.ordinal, ack2.transportPolicy)
        assertEquals(TransportMode.UNICAST.ordinal, ack2.transportMode)
        assertEquals(0, ack2.multicastGroup)
        assertEquals(0, ack2.multicastPort)
        assertEquals(0xEFFF0164.toInt(), s2.snapshot().multicastGroup)
        assertEquals(Protocol.AUDIO_PORT, s2.snapshot().multicastPort)
    }

    @Test
    fun statsFieldsReflectedInSnapshot_andMcastAckValidation() {
        val out = ArrayList<Pair<Packet, InetSocketAddress>>()
        val t = 3_000_000_000L
        val s = SourceSession(
            sessionId = 99L, deviceName = "src", clock = { t },
            send = { data, addr -> Packet.decode(data, 0, data.size)?.let { out.add(it to addr) } },
        )
        val addrA = InetSocketAddress("10.0.0.1", 50000)
        val addrB = InetSocketAddress("10.0.0.2", 50000)
        val h = helloBytes()
        s.onPacket(h, h.size, addrA)
        val ack = HelloAckPayload.decode(out.last { it.first.type == PacketType.HELLO_ACK }.first.payload)!!
        val peerId = ack.assignedPeerId
        out.clear()

        // STATS v2 字段映射到 PeerInfo
        val stats = statsV2Bytes(
            99L, peerId, t,
            multicastRxFrames = 9, lateFrames = 3, lossFrames = 4, bufferedFrames = 7, rttMs = 25,
        )
        s.onPacket(stats, stats.size, addrA)
        val peer0 = s.snapshot().peers.single()
        assertEquals(25, peer0.rttMs)
        assertEquals(4, peer0.lossFrames)
        assertEquals(3, peer0.lateFrames)
        assertEquals(7, peer0.bufferedFrames)
        assertEquals(9, peer0.multicastRxFrames)
        assertFalse(peer0.mcastConfirmed) // 单播阶段 STATS rx>0 不改变组播确认

        // MCAST_ACK 校验：会话/目标/负载/槽位/地址任一不符均计入拒绝且不改变状态
        val rejected0 = s.snapshot().rejectedPackets
        fun mcastAckWith(
            sessionId: Long = 99L,
            peer: Int = peerId,
            dstId: Int = Protocol.SOURCE_PEER_ID,
            payload: ByteArray = McastAckPayload.encode(McastAckPayload(1L)),
        ): ByteArray = Packet(
            type = PacketType.MCAST_ACK,
            sessionId = sessionId,
            peerId = peer,
            dstId = dstId,
            seq = 1L,
            timestampUs = t,
            payload = payload,
        ).encode()
        var bad = mcastAckWith(sessionId = 100L)
        s.onPacket(bad, bad.size, addrA)
        bad = mcastAckWith(dstId = 5)
        s.onPacket(bad, bad.size, addrA)
        bad = mcastAckWith(payload = ByteArray(2))
        s.onPacket(bad, bad.size, addrA)
        bad = mcastAckWith(peer = 12345)
        s.onPacket(bad, bad.size, addrA)
        bad = mcastAckWith()
        s.onPacket(bad, bad.size, addrB)
        assertEquals(5L, s.snapshot().rejectedPackets - rejected0)
        assertEquals(TransportMode.UNICAST, s.transportMode())
        assertFalse(s.snapshot().peers.single().mcastConfirmed)

        // 合法 MCAST_ACK：确认并在探测中（全部确认）立即切组播
        val good = mcastAckWith()
        s.onPacket(good, good.size, addrA)
        assertEquals(rejected0 + 5L, s.snapshot().rejectedPackets)
        assertEquals(TransportMode.MULTICAST, s.transportMode())
        assertTrue(s.snapshot().peers.single().mcastConfirmed)
        val st = out.last { it.first.type == PacketType.SET_TRANSPORT }.first
        assertEquals(peerId, st.dstId)
        assertEquals(addrA, out.last { it.first.type == PacketType.SET_TRANSPORT }.second)
        val stp = SetTransportPayload.decode(st.payload, st.payload.size)!!
        assertEquals(TransportMode.MULTICAST.ordinal, stp.transportMode)
        assertEquals(1L, stp.epoch)
    }
}
