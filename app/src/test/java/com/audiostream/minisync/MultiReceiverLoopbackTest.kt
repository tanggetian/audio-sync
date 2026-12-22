package com.audiostream.minisync

import com.audiostream.minisync.core.Packet
import com.audiostream.minisync.core.PacketType
import com.audiostream.minisync.core.PongPayload
import com.audiostream.minisync.core.Protocol
import com.audiostream.minisync.core.ReceiverSession
import com.audiostream.minisync.core.SetDelayPayload
import com.audiostream.minisync.core.SourceSession
import com.audiostream.minisync.core.StatsPayload
import com.audiostream.minisync.sync.JitterBuffer
import com.audiostream.minisync.sync.PlaybackTimeline
import com.audiostream.minisync.transport.UdpPort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicLong

/**
 * 真实 UDP 回环集成测试：1 源 + 多接收端。
 * 共享模拟时钟按 20ms 步进，每步 sleep 3ms 让 socket 线程投递。
 */
/** 真实 UDP 回环测试：多接收端扇出、定向控制隔离、重连与 SET_DELAY 传播。 */
class MultiReceiverLoopbackTest {

    private val sharedNow = AtomicLong(0)

    private fun sourceClock(): Long = SOURCE_BASE + sharedNow.get()

    private class SourceNode(val udp: UdpPort, val session: SourceSession)

    private class ReceiverNode(
        val udp: UdpPort,
        val session: ReceiverSession,
        val base: Long,
    ) {
        private var sharedNowRef: AtomicLong = AtomicLong(0)
        fun bindClock(ref: AtomicLong) {
            sharedNowRef = ref
        }
        fun clockNow(): Long = base + sharedNowRef.get()
    }

    private fun createSource(sessionId: Long = SourceSession.newSessionId()): SourceNode {
        val udp = UdpPort(0)
        assertTrue("源端 UdpPort 启动失败", udp.start())
        val session = SourceSession(
            sessionId = sessionId,
            deviceName = "test-source",
            clock = { SOURCE_BASE + sharedNow.get() },
            send = { data, addr -> udp.sendTo(data, data.size, addr) },
        )
        val node = SourceNode(udp, session)
        udp.onPacket = { d, l, f -> node.session.onPacket(d, l, f) }
        udp.fanoutTargets = { node.session.activeTargets() }
        return node
    }

    private fun createReceiver(index: Int, sourcePort: Int, start: Boolean = true): ReceiverNode {
        val udp = UdpPort(0)
        assertTrue("接收端 UdpPort 启动失败", udp.start())
        val base = RECEIVER_BASE0 + index * 100_000_000L
        val clock = { base + sharedNow.get() }
        lateinit var session: ReceiverSession
        session = ReceiverSession(
            deviceId = ByteArray(16) { (index + 1).toByte() },
            sourceAddr = InetSocketAddress("127.0.0.1", sourcePort),
            localPort = udp.localPort,
            send = { data, addr -> udp.sendTo(data, data.size, addr) },
            clock = clock,
        )
        udp.onPacket = { d, l, f -> session.onPacket(d, l, f) }
        if (start) session.start(clock())
        return ReceiverNode(udp, session, base).also { it.bindClock(sharedNow) }
    }

    private fun step20(
        source: SourceNode?,
        receivers: List<ReceiverNode>,
        tickSource: Boolean,
        tickReceivers: Boolean,
        onStep: ((Long) -> Unit)?,
    ) {
        sharedNow.addAndGet(20_000L)
        val now = sharedNow.get()
        if (tickSource && source != null) source.session.onTick(SOURCE_BASE + now)
        if (tickReceivers) for (r in receivers) r.session.onTick(r.base + now)
        onStep?.invoke(now)
        Thread.sleep(3)
    }

    private fun pump(
        ms: Long,
        source: SourceNode? = null,
        receivers: List<ReceiverNode> = emptyList(),
        tickSource: Boolean = true,
        tickReceivers: Boolean = true,
        onStep: ((Long) -> Unit)? = null,
    ) {
        val steps = (ms / 20).toInt()
        repeat(steps) { step20(source, receivers, tickSource, tickReceivers, onStep) }
    }

    private fun pumpUntil(
        maxMs: Long,
        source: SourceNode? = null,
        receivers: List<ReceiverNode> = emptyList(),
        tickSource: Boolean = true,
        tickReceivers: Boolean = true,
        onStep: ((Long) -> Unit)? = null,
        cond: () -> Boolean,
    ): Boolean {
        val steps = (maxMs / 20).toInt()
        for (i in 0 until steps) {
            step20(source, receivers, tickSource, tickReceivers, onStep)
            if (cond()) return true
        }
        return cond()
    }

    private fun waitUntil(timeoutMs: Long = 1500, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return true
            Thread.sleep(5)
        }
        return cond()
    }

    private fun sendAudio(source: SourceNode, seq: Long, payloadBytes: Int = 960) {
        val payload = ByteArray(payloadBytes) { ((seq + it) and 0x7F).toByte() }
        val pkt = source.session.buildAudioPacket(
            seq = seq,
            captureTsUs = SOURCE_BASE + sharedNow.get(),
            flags = 0,
            payload = payload,
        )
        assertTrue("enqueueFanout 失败", source.udp.enqueueFanout(pkt, pkt.size))
    }

    private fun handshake(source: SourceNode, receivers: List<ReceiverNode>) {
        pump(1200, source, receivers)
        for (r in receivers) {
            val s = r.session.snapshot()
            assertEquals("握手后应为 CONNECTED", ReceiverSession.State.CONNECTED, s.state)
            assertTrue("握手后时钟应就绪", s.clockReady)
        }
    }

    @Test
    fun handshake_andFanout_oneSourceThreeReceivers() {
        val source = createSource()
        val receivers = (0..2).map { createReceiver(it, source.udp.localPort) }
        try {
            handshake(source, receivers)
            val snaps = receivers.map { it.session.snapshot() }
            for (s in snaps) {
                assertEquals(source.session.sessionId, s.sessionId)
                assertEquals(160, s.delayMs)
                assertTrue(s.clockReady)
            }
            val peerIds = snaps.map { it.myPeerId }
            assertEquals(listOf(1, 2, 3), peerIds.sorted())
            assertEquals(3, peerIds.toSet().size)
            assertEquals(3, source.session.snapshot().receiverCount)

            var seq = 0L
            val total = 20
            pump(400, source, receivers) {
                sendAudio(source, seq)
                seq++
            }
            assertEquals(total.toLong(), seq)
            assertTrue(
                "3 端均应收到 $total 帧",
                waitUntil(1500) { receivers.all { it.session.snapshot().receivedFrames >= total.toLong() } },
            )
            for (r in receivers) {
                val s = r.session.snapshot()
                assertEquals("receivedFrames", total.toLong(), s.receivedFrames)
                assertEquals("不应有丢包", 0L, s.lossFrames)
                assertTrue("缓冲帧数应保留在抖动缓冲", s.bufferedFrames >= 1)
            }
        } finally {
            receivers.forEach { it.udp.stop() }
            source.udp.stop()
        }
    }

    @Test
    fun directedControl_isolation() {
        val source = createSource()
        val rA = createReceiver(0, source.udp.localPort)
        val rB = createReceiver(1, source.udp.localPort)
        try {
            handshake(source, listOf(rA, rB))
            val peerA = rA.session.snapshot().myPeerId
            val peerB = rB.session.snapshot().myPeerId
            assertNotEquals(peerA, peerB)

            // 发给 A 的 SET_DELAY 投递到 B：B 必须忽略
            val payload = SetDelayPayload.encode(SetDelayPayload(delayMs = 220, delayEpoch = 5))
            val toA = Packet(
                type = PacketType.SET_DELAY,
                sessionId = source.session.sessionId,
                peerId = Protocol.SOURCE_PEER_ID,
                dstId = peerA,
                timestampUs = sourceClock(),
                payload = payload,
            ).encode()
            assertTrue(source.udp.sendTo(toA, toA.size, InetSocketAddress("127.0.0.1", rB.udp.localPort)))
            Thread.sleep(80)
            val bSnap = rB.session.snapshot()
            assertEquals(160, bSnap.delayMs)
            assertEquals(1L, bSnap.delayEpoch)

            // 同一包投递到 A：生效
            assertTrue(source.udp.sendTo(toA, toA.size, InetSocketAddress("127.0.0.1", rA.udp.localPort)))
            assertTrue(
                "A 应应用 SET_DELAY",
                waitUntil(1000) { rA.session.snapshot().delayMs == 220 && rA.session.snapshot().delayEpoch == 5L },
            )
            val aSnap = rA.session.snapshot()
            assertEquals(220, aSnap.delayMs)
            assertEquals(5L, aSnap.delayEpoch)
            // B 仍未变化
            assertEquals(160, rB.session.snapshot().delayMs)
            assertEquals(1L, rB.session.snapshot().delayEpoch)
        } finally {
            rA.udp.stop(); rB.udp.stop(); source.udp.stop()
        }
    }

    @Test
    fun statsTriggersDelayRise_andSetDelayPropagation() {
        val source = createSource()
        val receivers = (0..2).map { createReceiver(it, source.udp.localPort) }
        try {
            handshake(source, receivers)
            val peerA = receivers[0].session.snapshot().myPeerId
            val stats = StatsPayload(
                maxTransitMs = 120,
                jitterMs = 10,
                lateFrames = 1,
                lossFrames = 0,
                underruns = 0,
                bufferedFrames = 5,
                suggestedDelayMs = 200,
            )
            val pkt = Packet(
                type = PacketType.STATS,
                sessionId = source.session.sessionId,
                peerId = peerA,
                dstId = Protocol.SOURCE_PEER_ID,
                timestampUs = receivers[0].clockNow(),
                payload = StatsPayload.encode(stats),
            ).encode()
            assertTrue(
                receivers[0].udp.sendTo(pkt, pkt.size, InetSocketAddress("127.0.0.1", source.udp.localPort)),
            )
            Thread.sleep(40)
            // 只推进源端评估（避免接收端自然 STATS 覆盖手工报告）
            pump(1100, source, receivers, tickSource = true, tickReceivers = false)
            assertTrue(
                "源端应抬升延迟到 200ms 并广播 SET_DELAY",
                waitUntil(1500) {
                    receivers.all {
                        val s = it.session.snapshot()
                        s.delayMs == 200 && s.delayEpoch == 2L
                    }
                },
            )
            val src = source.session.snapshot()
            assertEquals(200, src.delayMs)
            assertEquals(2L, src.epoch)
            for (r in receivers) {
                val s = r.session.snapshot()
                assertEquals(200, s.delayMs)
                assertEquals(2L, s.delayEpoch)
            }
        } finally {
            receivers.forEach { it.udp.stop() }
            source.udp.stop()
        }
    }

    @Test
    fun sessionIsolation_ignoresWrongSessionAndWrongDst() {
        val source = createSource()
        val r = createReceiver(0, source.udp.localPort)
        try {
            handshake(source, listOf(r))
            val before = r.session.snapshot()
            val peer = before.myPeerId
            val sid = source.session.sessionId
            val otherDst = if (peer == 2) 3 else 2
            val payload = ByteArray(960) { 7 }

            fun inject(pkt: Packet) {
                val bytes = pkt.encode()
                assertTrue(source.udp.sendTo(bytes, bytes.size, InetSocketAddress("127.0.0.1", r.udp.localPort)))
            }

            // 错误 session 的 AUDIO
            inject(
                Packet(
                    type = PacketType.AUDIO, sessionId = sid + 1, peerId = Protocol.SOURCE_PEER_ID,
                    dstId = peer, seq = 0, timestampUs = sourceClock(), payload = payload,
                ),
            )
            // 正确 session 但 dstId 非本机、非广播的 AUDIO
            inject(
                Packet(
                    type = PacketType.AUDIO, sessionId = sid, peerId = Protocol.SOURCE_PEER_ID,
                    dstId = otherDst, seq = 0, timestampUs = sourceClock(), payload = payload,
                ),
            )
            // 错误 dstId 的 SET_DELAY
            inject(
                Packet(
                    type = PacketType.SET_DELAY, sessionId = sid, peerId = Protocol.SOURCE_PEER_ID,
                    dstId = otherDst, timestampUs = sourceClock(),
                    payload = SetDelayPayload.encode(SetDelayPayload(300, 9)),
                ),
            )
            // 错误 session 的 PONG
            inject(
                Packet(
                    type = PacketType.PONG, sessionId = sid + 1, peerId = Protocol.SOURCE_PEER_ID,
                    dstId = peer, timestampUs = sourceClock(),
                    payload = PongPayload.encode(PongPayload(1L, 2L, 3L, 300, 9)),
                ),
            )
            Thread.sleep(100)
            val afterBad = r.session.snapshot()
            assertEquals(before.receivedFrames, afterBad.receivedFrames)
            assertEquals(0, afterBad.bufferedFrames)
            assertEquals(before.delayMs, afterBad.delayMs)
            assertEquals(before.delayEpoch, afterBad.delayEpoch)

            // 正向对照：正确 session + 本机 dstId 的 AUDIO 应被接收
            inject(
                Packet(
                    type = PacketType.AUDIO, sessionId = sid, peerId = Protocol.SOURCE_PEER_ID,
                    dstId = peer, seq = 0, timestampUs = sourceClock(), payload = payload,
                ),
            )
            assertTrue(
                "合法 AUDIO 应被接收",
                waitUntil(1000) { r.session.snapshot().receivedFrames == before.receivedFrames + 1 },
            )
            assertEquals(1, r.session.snapshot().bufferedFrames)
        } finally {
            r.udp.stop(); source.udp.stop()
        }
    }

    @Test
    fun lateJoin_receivesOnlyCurrentFrames() {
        val source = createSource()
        val existing = (0..2).map { createReceiver(it, source.udp.localPort) }
        var late: ReceiverNode? = null
        try {
            handshake(source, existing)
            var seq = 0L
            pump(500, source, existing) {
                sendAudio(source, seq)
                seq++
            }
            assertTrue(waitUntil(1000) { existing.all { it.session.snapshot().receivedFrames >= 20L } })

            val joinSourceTs = SOURCE_BASE + sharedNow.get()
            val lateNode = createReceiver(3, source.udp.localPort)
            late = lateNode
            val polled = ArrayList<Triple<JitterBuffer.Frame, Long, Long>>() // frame, nowLocal, offset

            pump(1500, source, existing + lateNode, onStep = {
                sendAudio(source, seq)
                seq++
                val nowLocal = lateNode.base + sharedNow.get()
                val f = lateNode.session.pollDueFrame(nowLocal, 0L)
                if (f != null) {
                    val off = lateNode.session.offsetUs()
                    polled.add(Triple(f, nowLocal, off))
                }
            })
            assertTrue(
                "迟到加入端应完成握手/同步",
                waitUntil(1000) {
                    val s = lateNode.session.snapshot()
                    s.state == ReceiverSession.State.CONNECTED && s.clockReady
                },
            )
            assertTrue("迟到加入端应收到帧", lateNode.session.snapshot().receivedFrames > 0)
            assertTrue("迟到加入端应能 poll 出若干帧（实际 ${polled.size}）", polled.size >= 5)
            assertEquals(
                "pollDueFrame 仅取出解码，不应计入已播放帧",
                0L,
                lateNode.session.snapshot().playedFrames,
            )
            for ((frame, nowLocal, offset) in polled) {
                assertTrue(
                    "迟到加入端不应收到加入前的旧帧: frameTs=${frame.captureTsUs} joinTs=$joinSourceTs",
                    frame.captureTsUs >= joinSourceTs,
                )
                val ideal = PlaybackTimeline.idealPlayUs(
                    frame.captureTsUs, offset, 160_000L, 0L,
                )
                // 允许延迟在轮询瞬间变化带来的 60ms 容差
                assertTrue(
                    "帧应在解码提前量附近取出: now=$nowLocal ideal=$ideal",
                    nowLocal >= ideal - PlaybackTimeline.DECODE_LEAD_US - 60_000L &&
                        nowLocal <= ideal + PlaybackTimeline.MAX_LATE_US + 60_000L,
                )
            }
        } finally {
            late?.udp?.stop()
            existing.forEach { it.udp.stop() }
            source.udp.stop()
        }
    }

    @Test
    fun sourceRestart_triggersReconnectAndNewSession() {
        val source = createSource()
        val r = createReceiver(0, source.udp.localPort)
        try {
            handshake(source, listOf(r))
            var seq = 0L
            pump(400, source, listOf(r)) {
                sendAudio(source, seq)
                seq++
            }
            assertTrue(waitUntil(1000) { r.session.snapshot().receivedFrames >= 20L })
            val oldSid = source.session.sessionId
            val oldSnap = r.session.snapshot()
            assertTrue("旧会话应留有缓冲帧", oldSnap.bufferedFrames > 0)

            // 停止旧源端处理（模拟源端重启空窗）
            source.udp.onPacket = null
            source.udp.fanoutTargets = { emptyList() }
            pump(2700, source, listOf(r), tickSource = false, tickReceivers = true)
            val mid = r.session.snapshot()
            assertEquals("源端失联后应进入 RECONNECTING", ReceiverSession.State.RECONNECTING, mid.state)
            assertEquals(1, mid.reconnectCount)
            assertEquals("重连应清空旧会话抖动缓冲", 0, mid.bufferedFrames)

            val newSid = SourceSession.newSessionId()
            assertNotEquals(oldSid, newSid)
            val newSession = SourceSession(
                sessionId = newSid,
                deviceName = "test-source-2",
                clock = { SOURCE_BASE + sharedNow.get() },
                send = { data, addr -> source.udp.sendTo(data, data.size, addr) },
            )
            source.udp.onPacket = { d, l, f -> newSession.onPacket(d, l, f) }
            source.udp.fanoutTargets = { newSession.activeTargets() }
            val newNode = SourceNode(source.udp, newSession)

            val ok = pumpUntil(3000, newNode, listOf(r), cond = {
                val s = r.session.snapshot()
                s.state == ReceiverSession.State.CONNECTED && s.clockReady && s.sessionId == newSid
            })
            assertTrue("新源端会话应完成重连与时钟同步", ok)
            val end = r.session.snapshot()
            assertEquals(ReceiverSession.State.CONNECTED, end.state)
            assertEquals(newSid, end.sessionId)
            assertTrue(end.clockReady)
            assertEquals(1, end.reconnectCount)
            assertEquals(oldSnap.sessionGeneration + 1, end.sessionGeneration)
            assertEquals("新会话不应残留旧帧", 0, end.bufferedFrames)
            assertEquals(0L, end.receivedFrames)
        } finally {
            r.udp.stop(); source.udp.stop()
        }
    }

    @Test
    fun receiverTimeout_noSourceEntersReconnecting() {
        val source = createSource()
        val r = createReceiver(0, source.udp.localPort)
        try {
            handshake(source, listOf(r))
            var seq = 0L
            pump(300, source, listOf(r)) {
                sendAudio(source, seq)
                seq++
            }
            assertTrue(waitUntil(1000) { r.session.snapshot().receivedFrames >= 15L })
            val oldGen = r.session.snapshot().sessionGeneration
            val oldReconnect = r.session.snapshot().reconnectCount

            // 断开源端处理
            source.udp.onPacket = null
            pump(2600, source, listOf(r), tickSource = false, tickReceivers = true)
            val snap = r.session.snapshot()
            assertEquals(ReceiverSession.State.RECONNECTING, snap.state)
            assertEquals(0, snap.bufferedFrames)
            assertEquals(oldReconnect + 1, snap.reconnectCount)

            // 继续推进：应持续重发 HELLO（源端口仍能收到包）
            val before = source.udp.receivedPackets
            pump(700, source, listOf(r), tickSource = false, tickReceivers = true)
            val after = source.udp.receivedPackets
            assertTrue("重连期间应每 300ms 重发 HELLO: before=$before after=$after", after >= before + 2)

            // 源端重新接线后应恢复
            source.udp.onPacket = { d, l, f -> source.session.onPacket(d, l, f) }
            source.udp.fanoutTargets = { source.session.activeTargets() }
            val ok = pumpUntil(3000, source, listOf(r), cond = {
                val s = r.session.snapshot()
                s.state == ReceiverSession.State.CONNECTED && s.clockReady
            })
            assertTrue("源端恢复后接收端应重新连接并时钟就绪", ok)
            val end = r.session.snapshot()
            assertEquals(ReceiverSession.State.CONNECTED, end.state)
            assertTrue(end.clockReady)
            assertEquals(oldGen + 1, end.sessionGeneration)
            assertEquals(oldReconnect + 1, end.reconnectCount)
        } finally {
            r.udp.stop(); source.udp.stop()
        }
    }

    companion object {
        private const val SOURCE_BASE = 1_000_000_000L
        private const val RECEIVER_BASE0 = 2_000_000_000L
    }
}
