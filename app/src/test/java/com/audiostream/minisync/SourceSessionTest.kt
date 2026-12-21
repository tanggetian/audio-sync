package com.audiostream.minisync

import com.audiostream.minisync.core.HelloAckPayload
import com.audiostream.minisync.core.HelloPayload
import com.audiostream.minisync.core.Packet
import com.audiostream.minisync.core.PacketType
import com.audiostream.minisync.core.Protocol
import com.audiostream.minisync.core.SourceSession
import com.audiostream.minisync.core.StatsPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress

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

    private fun helloBytes(): ByteArray = Packet(
        type = PacketType.HELLO,
        sessionId = 0L,
        peerId = Protocol.INVALID_PEER_ID,
        dstId = 0,
        payload = HelloPayload.encode(HelloPayload(deviceId, 50000, 0)),
    ).encode()

    private fun pingBytes(peerId: Int): ByteArray = Packet(
        type = PacketType.PING,
        sessionId = 99L,
        peerId = peerId,
        dstId = Protocol.SOURCE_PEER_ID,
        timestampUs = now,
    ).encode()

    private fun statsBytes(peerId: Int, suggested: Int = 300): ByteArray = Packet(
        type = PacketType.STATS,
        sessionId = 99L,
        peerId = peerId,
        dstId = Protocol.SOURCE_PEER_ID,
        timestampUs = now,
        payload = StatsPayload.encode(StatsPayload(120, 10, 1, 0, 0, 5, suggested)),
    ).encode()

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
}
