package com.audiostream.minisync

import com.audiostream.minisync.core.Packet
import com.audiostream.minisync.core.PacketType
import com.audiostream.minisync.core.Protocol
import com.audiostream.minisync.core.TransportMode
import com.audiostream.minisync.transport.UdpPort
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 组播回环集成测试：
 * - 验证 MulticastSocket 组播收发与回环可达；
 * - 验证 sendLoop 的 MULTICAST 音频单发路径与统计；
 * - 验证无组播地址/清除组播地址后 MULTICAST 退回单播扇出、UNICAST 模式正常；
 * - 验证未启动时切换模式返回 false 以及 sendMulticast 参数校验。
 */
class MulticastLoopbackTest {
    /** 组播组地址 (239.255.17.33)，IPv4 四字节打包为 Int。 */
    private val group = (239 shl 24) or (255 shl 16) or (17 shl 8) or 33

    /** 本地接收端封装：启动 UdpPort(0)，把收到的包放入阻塞队列供断言按序号等待。 */
    private class Receiver {
        val port = UdpPort(0)
        private val packets = LinkedBlockingQueue<Packet>()

        fun start() {
            assertTrue("接收端 UdpPort 启动失败", port.start())
            port.onPacket = { data, len, _ ->
                Packet.decode(data, 0, len)?.let { packets.offer(it) }
            }
        }

        /** 在超时内等待指定 seq 的包；其他包被跳过。 */
        fun awaitSeq(seq: Long, timeoutMs: Long = 2000): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val remain = (deadline - System.currentTimeMillis()).coerceAtLeast(1)
                val pkt = packets.poll(remain, TimeUnit.MILLISECONDS) ?: return false
                if (pkt.seq == seq) return true
            }
            return false
        }

        fun stop() = port.stop()
    }

    /** 轮询等待条件成立（用于异步统计断言）。 */
    private fun waitUntil(timeoutMs: Long = 1500, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return true
            Thread.sleep(5)
        }
        return cond()
    }

    /** 构造 AUDIO 包并编码（payload 长度 8，便于快速发送）。 */
    private fun audioPacket(seq: Long): ByteArray = Packet(
        type = PacketType.AUDIO,
        sessionId = 1L,
        peerId = 0,
        dstId = Protocol.BROADCAST_ID,
        seq = seq,
        timestampUs = 1L,
        payload = ByteArray(8),
    ).encode()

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
    fun multicastMode_enqueueFanout_sendsAudioToGroup() {
        val rx = Receiver()
        val tx = UdpPort(0)
        try {
            rx.start()
            val rxPort = rx.port.localPort
            assertTrue("join multicast", rx.port.joinMulticast(group, rxPort))

            assertTrue(tx.start())
            // 真实 SyncEngine 始终注入 fanoutTargets（SourceSession.activeTargets()）；存在活跃接收端时才走组播发送
            tx.fanoutTargets = { listOf(InetSocketAddress("127.0.0.1", rxPort)) }
            tx.setMulticastAddress(group, rxPort)
            assertTrue(tx.setAudioTransport(TransportMode.MULTICAST))
            val pkt = audioPacket(1L)
            assertTrue(tx.enqueueFanout(pkt, pkt.size))
            // 覆盖 sendLoop 的 MULTICAST 分支：真正把音频帧发到组播组并被接收
            assertTrue("sendLoop MULTICAST 路径应将音频发到组播组", rx.awaitSeq(1L))
            // 组播单发成功计入 fanoutFramesSent，且无发送错误
            assertTrue("fanoutFramesSent 应累加", waitUntil(1000) { tx.fanoutFramesSent >= 1L })
            assertEquals(0L, tx.sendErrors)
        } finally {
            tx.stop()
            rx.stop()
        }
    }

    @Test
    fun multicastMode_enqueueFanout_withoutTargets_dropsAudio_untilTargetsPresent() {
        val rx = Receiver()
        val tx = UdpPort(0)
        try {
            rx.start()
            val rxPort = rx.port.localPort
            assertTrue("join multicast", rx.port.joinMulticast(group, rxPort))

            assertTrue(tx.start())
            tx.setMulticastAddress(group, rxPort)
            assertTrue(tx.setAudioTransport(TransportMode.MULTICAST))
            // 模拟全部接收端已超时：SyncEngine 注入的 fanoutTargets 返回空列表
            tx.fanoutTargets = { emptyList() }
            val p1 = audioPacket(1L)
            assertTrue(tx.enqueueFanout(p1, p1.size))
            assertFalse("无活跃接收端时 MULTICAST 不应向组播组发送音频", rx.awaitSeq(1L, 500))
            assertEquals("无目标帧不应计入已发送", 0L, tx.fanoutFramesSent)
            assertEquals(0L, tx.sendErrors)

            // 有活跃接收端后恢复组播发送
            tx.fanoutTargets = { listOf(InetSocketAddress("127.0.0.1", rxPort)) }
            val p2 = audioPacket(2L)
            assertTrue(tx.enqueueFanout(p2, p2.size))
            assertTrue("存在活跃接收端后应恢复组播发送", rx.awaitSeq(2L))
            assertTrue("fanoutFramesSent 应累加", waitUntil(1000) { tx.fanoutFramesSent >= 1L })
            assertEquals(0L, tx.sendErrors)
        } finally {
            tx.stop()
            rx.stop()
        }
    }

    @Test
    fun multicastWithoutGroup_fallsBackToUnicastFanout_andClearResetsTarget() {
        val rx = Receiver()
        val tx = UdpPort(0)
        try {
            rx.start()
            val unicastTarget = InetSocketAddress("127.0.0.1", rx.port.localPort)
            tx.fanoutTargets = { listOf(unicastTarget) }
            assertTrue(tx.start())

            // 1) MULTICAST 未配置组播地址：退回单播扇出，单播接收端应收到
            assertTrue(tx.setAudioTransport(TransportMode.MULTICAST))
            val p1 = audioPacket(1L)
            assertTrue(tx.enqueueFanout(p1, p1.size))
            assertTrue("MULTICAST 无组地址时应退回单播扇出", rx.awaitSeq(1L))
            assertTrue("fanoutFramesSent 应累加", waitUntil(1000) { tx.fanoutFramesSent >= 1L })

            // 2) 先设置再 clearMulticastAddress()：发送目标被清除，sendMulticast 不可用且退回单播扇出
            tx.setMulticastAddress(group, rx.port.localPort)
            tx.clearMulticastAddress()
            val p2 = audioPacket(2L)
            assertFalse("清除组播地址后 sendMulticast 应返回 false", tx.sendMulticast(p2, p2.size))
            assertTrue(tx.enqueueFanout(p2, p2.size))
            assertTrue("清除组播地址后应退回单播扇出", rx.awaitSeq(2L))
            assertTrue(waitUntil(1000) { tx.fanoutFramesSent >= 2L })

            // 3) 切回 UNICAST：仍向单播目标扇出
            assertTrue(tx.setAudioTransport(TransportMode.UNICAST))
            val p3 = audioPacket(3L)
            assertTrue(tx.enqueueFanout(p3, p3.size))
            assertTrue("UNICAST 模式应发到单播目标", rx.awaitSeq(3L))
            assertTrue(waitUntil(1000) { tx.fanoutFramesSent >= 3L })
            assertEquals(0L, tx.sendErrors)
        } finally {
            tx.stop()
            rx.stop()
        }
    }

    @Test
    fun interfaceScore_prefersLanOverCellularAndDeprioritizesTunnels() {
        // Wi-Fi/热点/以太网命名应高于未知接口；蜂窝/VPN/隧道等接口应低于未知接口
        val unknown = UdpPort.interfaceScore("unknown0")
        for (lan in listOf("wlan0", "swlan0", "ap0", "softap0", "wifi0", "eth0", "enp3s0")) {
            assertTrue("应优先局域网接口 $lan", UdpPort.interfaceScore(lan) > unknown)
        }
        for (low in listOf("rmnet_data0", "ccmni0", "ppp0", "tun0", "tap0", "radio0", "dummy0", "p2p0")) {
            assertTrue("应降级非局域网接口 $low", UdpPort.interfaceScore(low) < unknown)
        }
        // 同为高优先级时得分一致（同分按系统枚举顺序决定）
        assertEquals(UdpPort.interfaceScore("wlan0"), UdpPort.interfaceScore("eth0"))
    }

    @Test
    fun preferredMulticastInterface_joinAndSendLoopback() {
        // 选取本机真实 up、非回环、拥有 IPv4 的接口（与 UdpPort 首选逻辑一致）；
        // 本机没有可用接口或不支持组播时跳过，避免环境造成的假失败
        val nif = UdpPort.pickIpv4Interface()
        if (nif == null || !nif.supportsMulticast()) {
            println("MulticastLoopbackTest: 本机无支持组播的非回环 IPv4 接口，跳过首选接口测试")
            return
        }
        val rx = UdpPort(0)
        val tx = UdpPort(0)
        try {
            assertTrue(rx.start())
            // setMulticastInterface(null) 仅恢复启发式选择，不应抛异常
            rx.setMulticastInterface(null)
            rx.setMulticastInterface(nif)
            val port = rx.localPort
            val latch = CountDownLatch(1)
            rx.onPacket = { data, len, _ ->
                Packet.decode(data, 0, len)?.let {
                    if (it.type == PacketType.MCAST_PROBE) latch.countDown()
                }
            }
            assertTrue("在首选接口上加入组播组", rx.joinMulticast(group, port))

            // 发送端在 start() 之前设置首选接口，覆盖 start() 应用首选接口的路径
            tx.setMulticastInterface(nif)
            assertTrue(tx.start())
            tx.setMulticastAddress(group, port)
            val pkt = Packet(
                type = PacketType.MCAST_PROBE, sessionId = 1L, peerId = 0,
                dstId = Protocol.BROADCAST_ID, seq = 7L, payload = ByteArray(4),
            ).encode()
            assertTrue("经首选接口发送组播", tx.sendMulticast(pkt, pkt.size))
            assertTrue("首选接口组播包应被接收", latch.await(2, TimeUnit.SECONDS))
            // 运行中切换/清空首选接口也不应抛异常
            tx.setMulticastInterface(null)
            tx.setMulticastInterface(nif)
        } finally {
            tx.stop()
            rx.stop()
        }
    }

    @Test
    fun setAudioTransport_whenStopped_returnsFalse_andSendMulticastValidatesInput() {
        val tx = UdpPort(0)
        try {
            // 未启动时切换模式返回 false
            assertFalse(tx.setAudioTransport(TransportMode.MULTICAST))
            assertFalse(tx.setAudioTransport(TransportMode.UNICAST))
            assertTrue(tx.start())
            // 启动后可切换
            assertTrue(tx.setAudioTransport(TransportMode.MULTICAST))
            assertTrue(tx.setAudioTransport(TransportMode.UNICAST))
            val pkt = Packet(
                type = PacketType.MCAST_PROBE, sessionId = 1L, peerId = 0,
                dstId = Protocol.BROADCAST_ID, seq = 1L, payload = ByteArray(4),
            ).encode()
            // 未配置组播地址：直接失败
            assertFalse(tx.sendMulticast(pkt, pkt.size))
            // 已配置目标但长度非法：直接失败（不产生实际发送）
            tx.setMulticastAddress(group, 57421)
            assertFalse(tx.sendMulticast(pkt, 0))
            assertFalse(tx.sendMulticast(pkt, pkt.size + 1))
            // 清除目标后再次失败
            tx.clearMulticastAddress()
            assertFalse(tx.sendMulticast(pkt, pkt.size))
        } finally {
            tx.stop()
        }
        // 停止后切换模式返回 false
        assertFalse(tx.setAudioTransport(TransportMode.MULTICAST))
    }
}
