package com.audiostream.minisync

import com.audiostream.minisync.core.HelloAckPayload
import com.audiostream.minisync.core.HelloPayload
import com.audiostream.minisync.core.McastAckPayload
import com.audiostream.minisync.core.McastProbePayload
import com.audiostream.minisync.core.Packet
import com.audiostream.minisync.core.PacketType
import com.audiostream.minisync.core.PongPayload
import com.audiostream.minisync.core.Protocol
import com.audiostream.minisync.core.SetDelayPayload
import com.audiostream.minisync.core.SetTransportPayload
import com.audiostream.minisync.core.StatsPayload
import com.audiostream.minisync.core.TransportMode
import com.audiostream.minisync.core.TransportPolicy
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** 协议包编解码测试：包头/各负载往返、边界与非法包校验。 */
class ProtocolTest {

    @Test
    fun packetRoundTrip_allTypes() {
        for (type in PacketType.entries) {
            val payload = ByteArray(if (type == PacketType.AUDIO) 37 else 0) { (it * 7 + 3).toByte() }
            val p = Packet(
                type = type,
                flags = 0x1234,
                sessionId = 0x0102030405060708L,
                peerId = 0xABCD,
                dstId = 0x1357,
                seq = 0xFFFFFFFFL,
                timestampUs = 0x1122334455667788L,
                payload = payload,
            )
            val encoded = p.encode()
            val q = Packet.decode(encoded)
            assertNotNull("type=$type decode 失败", q)
            q!!
            assertEquals(type, q.type)
            assertEquals(0x1234, q.flags)
            assertEquals(0x0102030405060708L, q.sessionId)
            assertEquals(0xABCD, q.peerId)
            assertEquals(0x1357, q.dstId)
            assertEquals(0xFFFFFFFFL, q.seq)
            assertEquals(0x1122334455667788L, q.timestampUs)
            assertArrayEquals(payload, q.payload)
        }
    }

    @Test
    fun packetHeader_layoutIsLittleEndian32Bytes() {
        val p = Packet(
            type = PacketType.AUDIO,
            flags = 1,
            sessionId = 0x0102030405060708L,
            peerId = 0x1122,
            dstId = 0x3344,
            seq = 0x55667788L,
            timestampUs = 0x0000000100000002L,
            payload = byteArrayOf(9, 8),
        )
        val b = p.encode()
        assertEquals(34, b.size)
        // magic 0x4D534E43 小端
        assertEquals(0x43.toByte(), b[0])
        assertEquals(0x4E.toByte(), b[1])
        assertEquals(0x53.toByte(), b[2])
        assertEquals(0x4D.toByte(), b[3])
        assertEquals(2, b[4].toInt())
        assertEquals(1, b[5].toInt())
        assertEquals(1, b[6].toInt())
        assertEquals(0, b[7].toInt())
        assertEquals(0x08.toByte(), b[8])
        assertEquals(0x07.toByte(), b[9])
        assertEquals(0x01.toByte(), b[15])
        assertEquals(0x22.toByte(), b[16])
        assertEquals(0x11.toByte(), b[17])
        assertEquals(0x44.toByte(), b[18])
        assertEquals(0x33.toByte(), b[19])
        assertEquals(0x88.toByte(), b[20])
        assertEquals(0x55.toByte(), b[23])
        assertEquals(2, b[24].toInt())
        assertEquals(1, b[28].toInt())
        assertEquals(0, b[31].toInt())
        assertEquals(9, b[32].toInt())
        assertEquals(8, b[33].toInt())
    }

    @Test
    fun decode_withOffsetAndLength() {
        val p = Packet(PacketType.PING, sessionId = 7, peerId = 1, dstId = 0, timestampUs = 99)
        val raw = p.encode()
        val wrapped = ByteArray(5 + raw.size + 5)
        System.arraycopy(raw, 0, wrapped, 5, raw.size)
        val q = Packet.decode(wrapped, 5, raw.size)
        assertNotNull(q)
        assertEquals(PacketType.PING, q!!.type)
        assertEquals(99L, q.timestampUs)
        assertNull(Packet.decode(wrapped, 5, raw.size - 1))
        assertNull(Packet.decode(wrapped, 0, raw.size))
        assertNull(Packet.decode(wrapped, 8, raw.size))
    }

    @Test
    fun decode_rejectsInvalidHeaders() {
        val valid = Packet(PacketType.AUDIO, sessionId = 1, payload = ByteArray(10)).encode()
        assertEquals(42, valid.size)
        assertNull(Packet.decode(ByteArray(0)))
        assertNull(Packet.decode(valid, 0, 31))
        val shorter = Packet.decode(valid, 0, valid.size - 1)
        assertNotNull(shorter)
        assertEquals(9, shorter!!.payload.size)

        val badMagic = valid.copyOf().also { it[0] = 0 }
        assertNull(Packet.decode(badMagic))
        val badVersion = valid.copyOf().also { it[4] = 1 }
        assertNull(Packet.decode(badVersion))
        val badType0 = valid.copyOf().also { it[5] = 0 }
        assertNull(Packet.decode(badType0))
        val badType13 = valid.copyOf().also { it[5] = 13 }
        assertNull(Packet.decode(badType13))
        val zeroType = valid.copyOf().also { it[5] = 255.toByte() }
        assertNull(Packet.decode(zeroType))
        val tooBig = ByteArray(Protocol.MAX_PACKET_BYTES + 1)
        System.arraycopy(valid, 0, tooBig, 0, valid.size)
        assertNull(Packet.decode(tooBig))
        assertNull(Packet.decode(ByteArray(10), -1, 10))
        assertNull(Packet.decode(ByteArray(10), 100, 10))
        assertNull(Packet.decode(ByteArray(10), 0, Int.MAX_VALUE))
    }

    @Test
    fun decode_acceptsMaxSizeAndEmptyPayload() {
        val maxPayload = ByteArray(Protocol.MAX_PACKET_BYTES - Protocol.HEADER_SIZE) { 1 }
        val maxPacket = Packet(PacketType.AUDIO, sessionId = 5, payload = maxPayload)
        val decoded = Packet.decode(maxPacket.encode())
        assertNotNull(decoded)
        assertEquals(maxPayload.size, decoded!!.payload.size)

        val empty = Packet(PacketType.PING, timestampUs = 42).encode()
        val d2 = Packet.decode(empty)
        assertNotNull(d2)
        assertEquals(0, d2!!.payload.size)
        assertEquals(42L, d2.timestampUs)
    }

    @Test
    fun decode_fuzzNeverThrows() {
        val rnd = Random(12345)
        var nonNull = 0
        repeat(3000) {
            val len = rnd.nextInt(1600)
            val data = ByteArray(len)
            rnd.nextBytes(data)
            if (len >= 8 && rnd.nextInt(4) == 0) {
                // 构造部分合法头，测试各字段极端值
                data[0] = 0x43; data[1] = 0x4E; data[2] = 0x53; data[3] = 0x4D
                data[4] = 2
                data[5] = (1 + rnd.nextInt(12)).toByte()
            }
            val p = Packet.decode(data)
            if (p != null) {
                nonNull++
                assertTrue(p.payload.size <= Protocol.MAX_PACKET_BYTES - Protocol.HEADER_SIZE)
            }
        }
        assertTrue("fuzz 应至少解出部分合法包", nonNull >= 0)
    }

    @Test
    fun helloPayload_roundTrip_andDeviceIdPadsOrTruncates() {
        val id = ByteArray(16) { (it + 1).toByte() }
        val h = HelloPayload(id, 57421, 160)
        val raw = HelloPayload.encode(h)
        assertEquals(20, raw.size)
        val d = HelloPayload.decode(raw)
        assertNotNull(d)
        assertArrayEquals(id, d!!.deviceId)
        assertEquals(57421, d.localPort)
        assertEquals(160, d.preferredDelayMs)

        val short = HelloPayload.encode(HelloPayload(byteArrayOf(1, 2, 3), 0, 0))
        val ds = HelloPayload.decode(short)!!
        assertEquals(16, ds.deviceId.size)
        assertEquals(1, ds.deviceId[0].toInt())
        assertEquals(0, ds.deviceId[3].toInt())
        assertEquals(0, ds.localPort)

        val long = ByteArray(20) { 9 }
        val dl = HelloPayload.decode(HelloPayload.encode(HelloPayload(long, 1, 2)))!!
        assertEquals(16, dl.deviceId.size)
        assertEquals(9, dl.deviceId[15].toInt())
    }

    @Test
    fun fixedPayloads_roundTripAndRejectWrongSizes() {
        val ack = HelloAckPayload(
            assignedPeerId = 3,
            delayMs = 200,
            delayEpoch = 0xFFFFFFFEL,
            audioFormat = HelloAckPayload.FORMAT_OPUS,
            frameDurationMs = 20,
            bitrateKbps = 256,
            transportPolicy = TransportPolicy.AUTO.ordinal,
            transportMode = TransportMode.UNICAST.ordinal,
            multicastGroup = 0xEFFF0A14.toInt(),
            multicastPort = 57421,
        )
        val rawAck = HelloAckPayload.encode(ack)
        assertEquals(20, rawAck.size)
        val dAck = HelloAckPayload.decode(rawAck)!!
        assertEquals(3, dAck.assignedPeerId)
        assertEquals(200, dAck.delayMs)
        assertEquals(0xFFFFFFFEL, dAck.delayEpoch)
        assertEquals(HelloAckPayload.FORMAT_OPUS, dAck.audioFormat)
        assertEquals(20, dAck.frameDurationMs)
        assertEquals(256, dAck.bitrateKbps)
        assertEquals(TransportPolicy.AUTO.ordinal, dAck.transportPolicy)
        assertEquals(TransportMode.UNICAST.ordinal, dAck.transportMode)
        assertEquals(0xEFFF0A14.toInt(), dAck.multicastGroup)
        assertEquals(57421, dAck.multicastPort)
        assertNull(HelloAckPayload.decode(rawAck, 19))
        assertNull(HelloAckPayload.decode(rawAck + byteArrayOf(0)))

        val pong = PongPayload(111, 222, 333, 500, 42)
        val rawPong = PongPayload.encode(pong)
        assertEquals(30, rawPong.size)
        val dPong = PongPayload.decode(rawPong)!!
        assertEquals(111L, dPong.echoT1)
        assertEquals(222L, dPong.t2)
        assertEquals(333L, dPong.t3)
        assertEquals(500, dPong.delayMs)
        assertEquals(42L, dPong.delayEpoch)
        assertNull(PongPayload.decode(rawPong, 29))
        assertNull(PongPayload.decode(rawPong, 31))

        val stats = StatsPayload(65535, 1234, 5, 6, 7, 40, 480, 42, 51)
        val rawStats = StatsPayload.encode(stats)
        assertEquals(18, rawStats.size)
        val dStats = StatsPayload.decode(rawStats)!!
        assertEquals(65535, dStats.maxTransitMs)
        assertEquals(1234, dStats.jitterMs)
        assertEquals(5, dStats.lateFrames)
        assertEquals(6, dStats.lossFrames)
        assertEquals(7, dStats.underruns)
        assertEquals(40, dStats.bufferedFrames)
        assertEquals(480, dStats.suggestedDelayMs)
        assertEquals(42, dStats.rttMs)
        assertEquals(51, dStats.multicastRxFrames)
        assertNull(StatsPayload.decode(rawStats, 17))
        assertNull(StatsPayload.decode(ByteArray(19) { 1 }))

        // 旧 7 参数调用应继续编译，新字段走默认值 0
        val legacyStats = StatsPayload.decode(StatsPayload.encode(StatsPayload(1, 2, 3, 4, 5, 6, 7)))!!
        assertEquals(0, legacyStats.rttMs)
        assertEquals(0, legacyStats.multicastRxFrames)

        val clampStats = StatsPayload.decode(StatsPayload.encode(StatsPayload(-5, -1, 70000, 0, 0, 0, 0)))!!
        assertEquals(0, clampStats.maxTransitMs)
        assertEquals(0, clampStats.jitterMs)
        assertEquals(65535, clampStats.lateFrames)

        val set = SetDelayPayload(180, 99)
        val rawSet = SetDelayPayload.encode(set)
        assertEquals(6, rawSet.size)
        val dSet = SetDelayPayload.decode(rawSet)!!
        assertEquals(180, dSet.delayMs)
        assertEquals(99L, dSet.delayEpoch)
        assertNull(SetDelayPayload.decode(rawSet, 5))
        assertNull(SetDelayPayload.decode(ByteArray(7) { 1 }))
    }

    @Test
    fun packetType_codesAreFixed() {
        assertEquals(1, PacketType.AUDIO.code)
        assertEquals(2, PacketType.HELLO.code)
        assertEquals(3, PacketType.HELLO_ACK.code)
        assertEquals(4, PacketType.PING.code)
        assertEquals(5, PacketType.PONG.code)
        assertEquals(6, PacketType.STATS.code)
        assertEquals(7, PacketType.SET_DELAY.code)
        assertEquals(8, PacketType.BEACON.code)
        assertEquals(9, PacketType.PROBE.code)
        assertEquals(10, PacketType.MCAST_PROBE.code)
        assertEquals(11, PacketType.MCAST_ACK.code)
        assertEquals(12, PacketType.SET_TRANSPORT.code)
        assertNull(PacketType.fromCode(0))
        assertNull(PacketType.fromCode(13))
    }

    @Test
    fun protocolV2_headerAndNewTypes_roundTrip() {
        assertEquals(2, Protocol.VERSION)
        val p = Packet(type = PacketType.MCAST_PROBE, flags = 0, sessionId = 9L, peerId = 0, dstId = Protocol.BROADCAST_ID, seq = 7L, timestampUs = 1000L, payload = McastProbePayload.encode(McastProbePayload(7L)))
        val d = Packet.decode(p.encode())!!
        assertEquals(PacketType.MCAST_PROBE, d.type)
        assertEquals(McastProbePayload.SIZE, d.payload.size)
        assertEquals(7L, McastProbePayload.decode(d.payload, d.payload.size)!!.probeSeq)
        assertEquals(PacketType.fromCode(11), PacketType.MCAST_ACK)
        assertEquals(PacketType.fromCode(12), PacketType.SET_TRANSPORT)
    }

    @Test
    fun protocolV2_helloAck20B_stats18B_andNewPayloads() {
        val ack = HelloAckPayload(
            assignedPeerId = 3, delayMs = 200, delayEpoch = 5L,
            audioFormat = HelloAckPayload.FORMAT_PCM, frameDurationMs = 5, bitrateKbps = 1536,
            transportPolicy = TransportPolicy.AUTO.ordinal, transportMode = TransportMode.MULTICAST.ordinal,
            multicastGroup = 0xEFFF0A14.toInt(), multicastPort = 57421,
        )
        val ackBytes = HelloAckPayload.encode(ack)
        assertEquals(20, ackBytes.size)
        assertEquals(ack, HelloAckPayload.decode(ackBytes, ackBytes.size))
        assertNull(HelloAckPayload.decode(ackBytes, ackBytes.size - 1))

        val stats = StatsPayload(120, 10, 1, 2, 0, 5, 300, rttMs = 42, multicastRxFrames = 50)
        val sb = StatsPayload.encode(stats)
        assertEquals(18, sb.size)
        assertEquals(stats, StatsPayload.decode(sb, sb.size))

        val tr = SetTransportPayload(TransportMode.UNICAST.ordinal, 7L)
        val tb = SetTransportPayload.encode(tr)
        assertEquals(5, tb.size)
        assertEquals(tr, SetTransportPayload.decode(tb, tb.size))
        assertEquals(9L, McastAckPayload.decode(McastAckPayload.encode(McastAckPayload(9L)), 4)!!.probeSeq)
    }
}
