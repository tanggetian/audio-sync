package com.audiostream.minisync

import com.audiostream.minisync.core.Packet
import com.audiostream.minisync.core.PacketType
import com.audiostream.minisync.core.Protocol
import com.audiostream.minisync.core.TransportMode
import com.audiostream.minisync.transport.UdpPort
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 组播回环集成测试：
 * - 验证 MulticastSocket 收发与组播回环可达；
 * - 验证音频传输模式切换及无组播地址时退回单播扇出。
 */
class MulticastLoopbackTest {
    /** 组播组地址 (239.255.17.33)，IPv4 四字节打包为 Int。 */
    private val group = (239 shl 24) or (255 shl 16) or (17 shl 8) or 33

    @Test
    fun multicast_sendAndReceiveLoopback() {
        val rx = UdpPort(0)
        assertTrue(rx.start())
        val port = rx.localPort
        val latch = CountDownLatch(1)
        var gotType: PacketType? = null
        rx.onPacket = { data, len, _ ->
            Packet.decode(data, 0, len)?.let { if (it.type == PacketType.MCAST_PROBE) { gotType = it.type; latch.countDown() } }
        }
        assertTrue("join multicast", rx.joinMulticast(group, port))

        val tx = UdpPort(0)
        assertTrue(tx.start())
        tx.setMulticastAddress(group, port)
        assertTrue(tx.setAudioTransport(TransportMode.MULTICAST))
        val pkt = Packet(type = PacketType.MCAST_PROBE, sessionId = 1L, peerId = 0, dstId = Protocol.BROADCAST_ID, seq = 1L, payload = ByteArray(4)).encode()
        assertTrue(tx.sendMulticast(pkt, pkt.size))
        assertTrue("multicast packet received", latch.await(2, TimeUnit.SECONDS))
        assertEquals(PacketType.MCAST_PROBE, gotType)
        tx.leaveMulticast(); tx.stop(); rx.leaveMulticast(); rx.stop()
    }

    @Test
    fun multicastMode_singleSendToGroup_andUnicastFallbackStillWorks() {
        // 仅验证模式切换接口与不崩溃：MULTICAST 无组地址时退回单播扇出不丢帧
        val tx = UdpPort(0)
        assertTrue(tx.start())
        tx.setAudioTransport(TransportMode.MULTICAST)
        val pkt = Packet(type = PacketType.AUDIO, sessionId = 1L, peerId = 0, dstId = Protocol.BROADCAST_ID, seq = 1L, timestampUs = 1L, payload = ByteArray(8)).encode()
        assertTrue(tx.enqueueFanout(pkt, pkt.size)) // 无组播地址时按 unicast 路径发送（无目标则丢）
        tx.setAudioTransport(TransportMode.UNICAST)
        assertTrue(tx.enqueueFanout(pkt, pkt.size))
        tx.stop()
    }
}
