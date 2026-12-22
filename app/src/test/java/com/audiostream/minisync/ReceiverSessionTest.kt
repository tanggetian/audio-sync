package com.audiostream.minisync

import com.audiostream.minisync.core.HelloAckPayload
import com.audiostream.minisync.core.Packet
import com.audiostream.minisync.core.PacketType
import com.audiostream.minisync.core.Protocol
import com.audiostream.minisync.core.PongPayload
import com.audiostream.minisync.core.ReceiverSession
import com.audiostream.minisync.core.SetDelayPayload
import com.audiostream.minisync.core.TransportMode
import com.audiostream.minisync.core.TransportPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress

/** 接收端会话测试：握手、时钟超时重连、3000ms 延迟钳位、播放计数与快速对齐。 */
class ReceiverSessionTest {

    private class Rig {
        var now = 1_000_000_000L
        val sent = ArrayList<Packet>()
        val session = ReceiverSession(
            deviceId = ByteArray(16) { it.toByte() },
            sourceAddr = InetSocketAddress("127.0.0.1", 57421),
            localPort = 57421,
            send = { data, _ -> Packet.decode(data, 0, data.size)?.let { sent.add(it) } },
            clock = { now },
        )

        private fun sourceAddr() = InetSocketAddress("127.0.0.1", 57421)

        fun connect(sessionId: Long = 42L, peerId: Int = 1) {
            session.start(now)
            val ack = Packet(
                type = PacketType.HELLO_ACK,
                sessionId = sessionId,
                peerId = Protocol.SOURCE_PEER_ID,
                dstId = peerId,
                timestampUs = now,
                payload = HelloAckPayload.encode(
                    HelloAckPayload(
                        peerId, 160, 1L,
                        HelloAckPayload.FORMAT_OPUS, 20, 256,
                        TransportPolicy.AUTO.ordinal, TransportMode.UNICAST.ordinal, 0, 0,
                    ),
                ),
            ).encode()
            session.onPacket(ack, ack.size, sourceAddr())
        }

        fun pingCount(): Int = sent.count { it.type == PacketType.PING }

        /** 回显最近一个 PING 的 PONG（对称 RTT=8ms，offset=0），并推进本地时钟到 t4。 */
        fun sendPong() {
            val ping = sent.last { it.type == PacketType.PING }
            val t1 = ping.timestampUs
            val t2 = t1 + 4_000L
            val t3 = t2 + 1_000L
            val t4 = t3 + 4_000L
            now = t4
            val pong = Packet(
                type = PacketType.PONG,
                sessionId = 42L,
                peerId = Protocol.SOURCE_PEER_ID,
                dstId = 1,
                timestampUs = t3,
                payload = PongPayload.encode(PongPayload(t1, t2, t3, 160, 1L)),
            ).encode()
            session.onPacket(pong, pong.size, sourceAddr())
        }

        fun sendSetDelay(delayMs: Int, epoch: Long, dstId: Int = 1) {
            val pkt = Packet(
                type = PacketType.SET_DELAY,
                sessionId = 42L,
                peerId = Protocol.SOURCE_PEER_ID,
                dstId = dstId,
                timestampUs = now,
                payload = SetDelayPayload.encode(SetDelayPayload(delayMs, epoch)),
            ).encode()
            session.onPacket(pkt, pkt.size, sourceAddr())
        }

        fun sendAudio(seq: Long, captureTsUs: Long) {
            val pkt = Packet(
                type = PacketType.AUDIO,
                sessionId = 42L,
                peerId = Protocol.SOURCE_PEER_ID,
                dstId = Protocol.BROADCAST_ID,
                seq = seq,
                timestampUs = captureTsUs,
                payload = ByteArray(8) { 1 },
            ).encode()
            session.onPacket(pkt, pkt.size, sourceAddr())
        }
    }

    @Test
    fun helloAckSendsImmediatePing_andSecondPingQuicklyWhileClockNotReady() {
        val rig = Rig()
        rig.connect()
        assertEquals(1, rig.pingCount())
        rig.now += 60_000L
        rig.session.onTick(rig.now)
        assertEquals("时钟未就绪应在 50ms 内补发 PING 以缩短启动窗口", 2, rig.pingCount())
    }

    @Test
    fun connectedButClockNeverReady_entersReconnectAfterTimeout() {
        val rig = Rig()
        rig.connect()
        var seq = 0L
        // 每 500ms 送入一帧 AUDIO 保持源端存活，但不回 PONG，时钟始终未就绪
        repeat(11) {
            rig.now += 500_000L
            rig.sendAudio(seq++, rig.now)
            rig.session.onTick(rig.now)
        }
        val snap = rig.session.snapshot()
        assertFalse(snap.clockReady)
        assertEquals(ReceiverSession.State.RECONNECTING, snap.state)
        assertEquals(1, snap.reconnectCount)
    }

    @Test
    fun playbackCounters_updatePlayedLateOverflow() {
        val rig = Rig()
        rig.connect()
        assertEquals(0L, rig.session.snapshot().playedFrames)
        rig.session.noteFramePlayed()
        rig.session.noteFramePlayed(3)
        assertEquals(4L, rig.session.snapshot().playedFrames)
        rig.session.notePlaybackLateDrop()
        rig.session.notePlaybackOverflowDrop(2)
        val snap = rig.session.snapshot()
        assertEquals(3L, snap.lateFrames)
        assertEquals(0L, snap.lossFrames)
    }

    @Test
    fun setDelay_acceptsUpTo3000msAndClampsBeyond() {
        val rig = Rig()
        rig.connect()
        rig.sendSetDelay(3000, 2L)
        assertEquals(3000, rig.session.snapshot().delayMs)
        assertEquals(3_000_000L, rig.session.delayUs())
        // 超过 3000ms 的协议值被钳位到 3000；旧 epoch 被忽略
        rig.sendSetDelay(5000, 3L)
        assertEquals(3000, rig.session.snapshot().delayMs)
        assertEquals(3L, rig.session.snapshot().delayEpoch)
        rig.sendSetDelay(200, 2L)
        assertEquals(3000, rig.session.snapshot().delayMs)
    }

    @Test
    fun consumeFastAlign_waitsUntilClockReady() {
        val rig = Rig()
        rig.connect()
        assertFalse("时钟未就绪时不应消费 fastAlign", rig.session.consumeFastAlign())
        rig.sendPong()
        rig.now += 60_000L
        rig.session.onTick(rig.now)
        rig.sendPong()
        assertTrue(rig.session.snapshot().clockReady)
        assertTrue("时钟就绪后应消费一次 fastAlign", rig.session.consumeFastAlign())
        assertFalse(rig.session.consumeFastAlign())
    }

    @Test
    fun fastAlignDiscardExpired_doesNotCountAsLateFrames() {
        val rig = Rig()
        rig.connect()
        rig.sendPong()
        rig.now += 60_000L
        rig.session.onTick(rig.now)
        rig.sendPong()
        assertTrue(rig.session.snapshot().clockReady)
        // 送入一帧相对当前延迟 D 已过期的帧，再快速对齐丢弃
        rig.sendAudio(0L, rig.now - 1_000_000L)
        val dropped = rig.session.discardExpired(rig.now)
        assertEquals(1, dropped)
        val snap = rig.session.snapshot()
        assertEquals(0L, snap.lateFrames)
        assertEquals(0, snap.bufferedFrames)
    }
}
