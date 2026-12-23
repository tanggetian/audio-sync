package com.audiostream.syncl

import com.audiostream.minisync.core.HelloAckPayload
import com.audiostream.minisync.core.MonotonicClock
import com.audiostream.minisync.core.Packet
import com.audiostream.minisync.core.PacketType
import com.audiostream.minisync.core.PongPayload
import com.audiostream.minisync.core.Protocol
import com.audiostream.minisync.core.ReceiverSession
import com.audiostream.minisync.core.TransportMode
import com.audiostream.minisync.core.TransportPolicy
import com.audiostream.syncl.transport.UdpPort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 接收端真实 UDP 回环集成测试（本机 127.0.0.1）：
 * - 验证 UdpPort 收发与端口绑定；
 * - 使用测试内“假源端”完成 HELLO/HELLO_ACK → PING/PONG 时钟同步 → AUDIO 入抖动缓冲 → pollDueFrame 取出；
 * - 验证接口评分规则（局域网优先、蜂窝/VPN 降权）。
 */
class ReceiverUdpLoopbackTest {

    private fun waitUntil(timeoutMs: Long = 2500, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return true
            Thread.sleep(5)
        }
        return cond()
    }

    @Test
    fun udpPort_sendToAndReceiveLoopback() {
        val rx = UdpPort(0)
        val tx = UdpPort(0)
        try {
            assertTrue("接收 UdpPort 启动失败", rx.start())
            assertTrue("发送 UdpPort 启动失败", tx.start())
            val received = LinkedBlockingQueue<Packet>()
            rx.onPacket = { data, len, _ -> Packet.decode(data, 0, len)?.let { received.offer(it) } }
            val pkt = Packet(
                type = PacketType.PING,
                sessionId = 9L,
                peerId = 3,
                dstId = Protocol.SOURCE_PEER_ID,
                seq = 7L,
                timestampUs = 123_456L,
            ).encode()
            assertTrue(tx.sendTo(pkt, pkt.size, InetSocketAddress("127.0.0.1", rx.localPort)))
            val got = received.poll(2, TimeUnit.SECONDS)
            assertNotNull("未收到回环包", got)
            assertEquals(PacketType.PING, got!!.type)
            assertEquals(9L, got.sessionId)
            assertEquals(7L, got.seq)
            assertTrue(rx.receivedPackets >= 1L)
            assertEquals(0L, tx.sendErrors)
        } finally {
            tx.stop()
            rx.stop()
        }
    }

    @Test
    fun receiverSession_handshakeClockSyncAndAudio_overRealUdp() {
        val fake = FakeSource()
        fake.start()
        val rx = UdpPort(0)
        var session: ReceiverSession? = null
        try {
            assertTrue(rx.start())
            val sourceAddr = InetSocketAddress("127.0.0.1", fake.port)
            val s = ReceiverSession(
                deviceId = ByteArray(16) { (it + 1).toByte() },
                sourceAddr = sourceAddr,
                localPort = rx.localPort,
                send = { data, target -> rx.sendTo(data, data.size, target) },
                clock = { MonotonicClock.nowUs() },
                preferredDelayMs = 0,
            )
            session = s
            rx.onPacket = { data, len, from -> s.onPacket(data, len, from) }
            s.start(MonotonicClock.nowUs())

            // 驱动会话 tick，直到握手完成且时钟同步就绪（两个有效 PONG 样本）
            val ready = waitUntil(2500) {
                s.onTick(MonotonicClock.nowUs())
                val snap = s.snapshot()
                snap.state == ReceiverSession.State.CONNECTED && snap.clockReady
            }
            assertTrue("握手与时钟同步未在超时内完成，snapshot=${s.snapshot()}", ready)
            assertTrue("假源端应收到 HELLO", fake.seen.contains(PacketType.HELLO))
            assertTrue("假源端应收到 PING", fake.seen.contains(PacketType.PING))
            val snap = s.snapshot()
            assertEquals(3, snap.myPeerId)
            assertEquals(160, snap.delayMs)
            assertEquals(77L, snap.sessionId)

            // 发送两帧 20ms Opus 音频（payload 仅需非空，协议层入抖动缓冲即可）
            val now = MonotonicClock.nowUs()
            val offset = s.offsetUs()
            val delayUs = s.delayUs()
            // 采集时间戳映射到本地时钟后，理想播放时刻约为当前 +20ms（已到提前 30ms 解码触发点）
            val ts = now + offset - delayUs + 20_000L
            val payload = ByteArray(120) { 0x5A }
            fake.sendAudio(sessionId = 77L, peerId = 3, seq = 0L, timestampUs = ts, payload = payload)
            fake.sendAudio(sessionId = 77L, peerId = 3, seq = 1L, timestampUs = ts + 20_000L, payload = payload)
            assertTrue("音频帧未进入会话", waitUntil(1500) { s.snapshot().receivedFrames >= 2L })
            val snap2 = s.snapshot()
            assertTrue("抖动缓冲应有待播放帧", snap2.bufferedFrames >= 1)
            assertEquals("Opus", s.codecName())

            val due = s.pollDueFrame(MonotonicClock.nowUs(), 0L)
            assertNotNull("到期帧应能取出", due)
            assertEquals(0L, due!!.seq)
            assertEquals(120, due.data.size)
        } finally {
            try { session?.stop() } catch (_: Throwable) {}
            rx.stop()
            fake.stop()
        }
    }

    @Test
    fun interfaceScore_prefersLanOverCellularAndDeprioritizesTunnels() {
        val unknown = UdpPort.interfaceScore("unknown0")
        for (lan in listOf("wlan0", "swlan0", "ap0", "softap0", "wifi0", "eth0", "enp3s0")) {
            assertTrue("应优先局域网接口 $lan", UdpPort.interfaceScore(lan) > unknown)
        }
        for (low in listOf("rmnet_data0", "ccmni0", "ppp0", "tun0", "tap0", "radio0", "dummy0", "p2p0")) {
            assertTrue("应降级非局域网接口 $low", UdpPort.interfaceScore(low) < unknown)
        }
        assertEquals(UdpPort.interfaceScore("wlan0"), UdpPort.interfaceScore("eth0"))
    }

    /**
     * 测试用假源端：回环 UDP 套接字，响应 HELLO（HELLO_ACK）、PING（PONG），并可主动下发 AUDIO。
     * 不参与生产代码，仅验证接收端真实收发线程与协议状态机协作。
     */
    private class FakeSource {
        private val socket = DatagramSocket(0, java.net.InetAddress.getByName("127.0.0.1"))
        private val running = AtomicBoolean(true)
        private val thread = Thread({ loop() }, "fake-source").apply { isDaemon = true }
        val seen: MutableSet<PacketType> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        @Volatile private var client: InetSocketAddress? = null
        val port: Int get() = socket.localPort

        fun start() = thread.start()

        fun stop() {
            running.set(false)
            try { socket.close() } catch (_: Throwable) {}
            try { thread.join(500) } catch (_: Throwable) {}
        }

        /** 向最近一次 HELLO 来源地址发送 AUDIO 帧（仅用于本机回环测试）。 */
        fun sendAudio(sessionId: Long, peerId: Int, seq: Long, timestampUs: Long, payload: ByteArray) {
            val target = client ?: error("尚未收到 HELLO")
            val bytes = Packet(
                type = PacketType.AUDIO,
                sessionId = sessionId,
                peerId = Protocol.SOURCE_PEER_ID,
                dstId = peerId,
                seq = seq,
                timestampUs = timestampUs,
                payload = payload,
            ).encode()
            socket.send(DatagramPacket(bytes, bytes.size, target))
        }

        private fun loop() {
            val buf = ByteArray(2048)
            while (running.get()) {
                try {
                    socket.soTimeout = 200
                    val dp = DatagramPacket(buf, buf.size)
                    socket.receive(dp)
                    val from = dp.socketAddress as? InetSocketAddress ?: continue
                    val pkt = Packet.decode(buf.copyOf(dp.length), 0, dp.length) ?: continue
                    seen.add(pkt.type)
                    when (pkt.type) {
                        PacketType.HELLO -> {
                            client = from
                            val ack = Packet(
                                type = PacketType.HELLO_ACK,
                                sessionId = SESSION_ID,
                                peerId = Protocol.SOURCE_PEER_ID,
                                dstId = ASSIGNED_PEER_ID,
                                timestampUs = pkt.timestampUs,
                                payload = HelloAckPayload.encode(
                                    HelloAckPayload(
                                        assignedPeerId = ASSIGNED_PEER_ID,
                                        delayMs = 160,
                                        delayEpoch = 1L,
                                        audioFormat = HelloAckPayload.FORMAT_OPUS,
                                        frameDurationMs = 20,
                                        bitrateKbps = 256,
                                        transportPolicy = TransportPolicy.UNICAST.ordinal,
                                        transportMode = TransportMode.UNICAST.ordinal,
                                        multicastGroup = 0,
                                        multicastPort = 0,
                                    ),
                                ),
                            ).encode()
                            sendTo(from, ack)
                        }
                        PacketType.PING -> {
                            val t1 = pkt.timestampUs
                            val pong = Packet(
                                type = PacketType.PONG,
                                sessionId = SESSION_ID,
                                peerId = Protocol.SOURCE_PEER_ID,
                                dstId = ASSIGNED_PEER_ID,
                                timestampUs = t1,
                                payload = PongPayload.encode(
                                    PongPayload(
                                        echoT1 = t1,
                                        // 回环处理耗时极短：t2/t3 取 t1 可保证 RTT=(t4-t1)>=0 被接收端接受
                                        t2 = t1,
                                        t3 = t1,
                                        delayMs = 160,
                                        delayEpoch = 1L,
                                    ),
                                ),
                            ).encode()
                            sendTo(from, pong)
                        }
                        else -> {
                            // STATS 等控制包：记录类型即可
                        }
                    }
                } catch (_: SocketTimeoutException) {
                } catch (_: Throwable) {
                    if (!running.get()) break
                }
            }
        }

        private fun sendTo(target: InetSocketAddress, bytes: ByteArray) {
            socket.send(DatagramPacket(bytes, bytes.size, target))
        }

        companion object {
            const val SESSION_ID = 77L
            const val ASSIGNED_PEER_ID = 3
        }
    }
}
