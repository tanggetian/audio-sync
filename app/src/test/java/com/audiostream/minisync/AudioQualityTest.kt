package com.audiostream.minisync

import com.audiostream.minisync.codec.AudioCodec
import com.audiostream.minisync.codec.RawPcmCodec
import com.audiostream.minisync.core.AudioQuality
import com.audiostream.minisync.core.Packet
import com.audiostream.minisync.core.PacketType
import com.audiostream.minisync.core.Protocol
import com.audiostream.minisync.core.SourceSession
import com.audiostream.minisync.core.TransportPolicy
import com.audiostream.minisync.source.SourcePipeline
import com.audiostream.minisync.transport.UdpPort
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/**
 * 音质档位与源端 PCM 拆帧测试。
 *
 * - 档位参数与设计表一致（默认标准档、无损 5ms/1536kbps、各 Opus 码率）；
 * - 无损档 SourcePipeline 把 20ms 采集帧拆成 4 个 5ms/960B 子帧并按 5ms 步进打时间戳；
 * - 不足 960B 的残片/短帧不产出子帧；采集队列溢出计入 captureDropped。
 *
 * 注：非 PCM 档的 Opus 路径无法在 JVM 单测覆盖——OpusEncoder 构造即创建 MediaCodec.BufferInfo，
 * 在 android.jar stub 下抛 RuntimeException("Stub!")；该限制与本次改动无关（既有行为）。
 */
class AudioQualityTest {

    /**
     * JVM 回环夹具：真实 UdpPort + 本地 DatagramSocket 接收端，用于捕获 SourcePipeline 发出的 AUDIO 包。
     */
    private class PipelineRig(
        quality: AudioQuality,
        format: AudioCodec.Format = SourcePipeline.DEFAULT_FORMAT,
    ) : Closeable {
        val receiver = DatagramSocket(InetSocketAddress("127.0.0.1", 0))
        val udp = UdpPort(0)
        val session = SourceSession(
            sessionId = 7L,
            deviceName = "test-source",
            clock = { 0L },
            send = { _, _ -> },
        )
        val pipeline: SourcePipeline

        init {
            receiver.soTimeout = RECEIVE_TIMEOUT_MS
            assertTrue("UdpPort 启动失败", udp.start())
            // fanout 目标固定指向本地接收 socket，便于断言实际发出的 AUDIO 包内容
            val target = InetSocketAddress("127.0.0.1", receiver.localPort)
            udp.fanoutTargets = { listOf(target) }
            pipeline = SourcePipeline(session, udp, format, quality)
            assertTrue("SourcePipeline 启动失败", pipeline.start())
        }

        /** 按到达顺序接收 count 个 UDP 包并解码为协议包。 */
        fun receivePackets(count: Int): List<Packet> {
            val out = ArrayList<Packet>(count)
            repeat(count) {
                val buf = ByteArray(Protocol.MAX_PACKET_BYTES)
                val dp = DatagramPacket(buf, buf.size)
                receiver.receive(dp)
                val pkt = Packet.decode(buf, 0, dp.length)
                assertNotNull("收到无法解码的 UDP 包（" + dp.length + " 字节）", pkt)
                out.add(pkt!!)
            }
            return out
        }

        /** 断言在给定超时内不再有音频包到达（证明只产出预期数量的子帧）。 */
        fun assertNoMorePackets(timeoutMs: Int = 200) {
            val oldTimeout = receiver.soTimeout
            receiver.soTimeout = timeoutMs
            try {
                val buf = ByteArray(Protocol.MAX_PACKET_BYTES)
                val dp = DatagramPacket(buf, buf.size)
                receiver.receive(dp)
                fail("不应再收到音频包，却收到 " + dp.length + " 字节")
            } catch (_: SocketTimeoutException) {
                // 预期超时：没有多余音频包
            } finally {
                receiver.soTimeout = oldTimeout
            }
        }

        /** 等待编码线程完成计数更新（入队在先、计数在后，需短暂轮询避免竞态）。 */
        fun awaitEncodedFrames(expected: Long) {
            val deadline = System.currentTimeMillis() + 1_000L
            while (pipeline.encodedFrames < expected && System.currentTimeMillis() < deadline) {
                Thread.sleep(5)
            }
            assertEquals(expected, pipeline.encodedFrames)
        }

        /** 先停管线再停 UDP 端口，最后关闭本地接收 socket。 */
        override fun close() {
            pipeline.stop()
            udp.stop()
            receiver.close()
        }
    }

    @Test
    fun qualityTable_matchesDesign() {
        assertEquals(4, AudioQuality.entries.size)
        assertEquals(AudioQuality.STANDARD, AudioQuality.DEFAULT)
        assertEquals(5, AudioQuality.LOSSLESS.frameDurationMs)
        assertEquals(1536, AudioQuality.LOSSLESS.bitrateKbps)
        assertTrue(AudioQuality.LOSSLESS.isPcm)
        assertEquals(384_000, AudioQuality.HIGH.opusBitrateBps)
        assertEquals(256_000, AudioQuality.STANDARD.opusBitrateBps)
        assertEquals(128_000, AudioQuality.LOW.opusBitrateBps)
        assertFalse(AudioQuality.STANDARD.isPcm)
        assertEquals(AudioQuality.DEFAULT, AudioQuality.fromKey("bogus"))
        assertEquals(TransportPolicy.AUTO, TransportPolicy.DEFAULT)
    }

    @Test
    fun pcmPipeline_splits20msFrameInto4SubframesWith5msTimestamps() {
        PipelineRig(AudioQuality.LOSSLESS).use { rig ->
            val p = rig.pipeline
            // 无损档应使用 RawPcmCodec：PCM 标记、5ms 帧长、1536kbps 展示码率
            assertTrue(p.isPcm)
            assertFalse(p.isAdpcm)
            assertEquals(5, p.frameDurationMs)
            assertEquals("PCM", p.codecName)
            assertEquals(1536, p.bitrateKbps)

            // 20ms 采集帧（3840B）应拆成 4 个 5ms 子帧（每帧 960B）
            val frame = ByteArray(3840) { (it % 251).toByte() }
            val baseTs = 5_000_000L
            p.onCapturedFrame(frame, frame.size, baseTs)

            val packets = rig.receivePackets(4)
            packets.forEachIndexed { i, pkt ->
                assertEquals(PacketType.AUDIO, pkt.type)
                assertEquals(Protocol.FLAG_PCM, pkt.flags)
                assertEquals(i.toLong(), pkt.seq)
                // 子帧时间戳按 5ms 步进：captureTsUs + i * 5000us
                assertEquals(baseTs + i * 5_000L, pkt.timestampUs)
                assertEquals(RawPcmCodec.FRAME_BYTES, pkt.payload.size)
                assertArrayEquals(frame.copyOfRange(i * 960, (i + 1) * 960), pkt.payload)
            }
            rig.awaitEncodedFrames(4L)
            rig.assertNoMorePackets()
        }
    }

    @Test
    fun pcmPipeline_pacesSubframesEvenlyInsteadOfBursting() {
        PipelineRig(AudioQuality.LOSSLESS).use { rig ->
            val frame = ByteArray(3840)
            rig.pipeline.onCapturedFrame(frame, frame.size, 5_000_000L)
            // 记录 4 个子帧到达接收端的时刻：按 5ms 节流应跨约 15ms，不能在同一轮突发到达
            val times = LongArray(4)
            val buf = ByteArray(Protocol.MAX_PACKET_BYTES)
            repeat(4) { i ->
                val dp = DatagramPacket(buf, buf.size)
                rig.receiver.receive(dp)
                times[i] = System.nanoTime()
            }
            val spanMs = (times[3] - times[0]) / 1_000_000L
            assertTrue("PCM 子帧应均匀发送（首尾跨度应 >= 10ms），实际 ${spanMs}ms", spanMs >= 10L)
            rig.awaitEncodedFrames(4L)
        }
    }

    @Test
    fun pcmPipeline_emitsOnlyFull960BChunks() {
        PipelineRig(AudioQuality.LOSSLESS).use { rig ->
            val p = rig.pipeline
            // 短帧（不足 960B）不产出任何子帧
            p.onCapturedFrame(ByteArray(500), 500, 100_000L)
            // 2000B 帧只拆出 2 个完整 960B 子帧，尾部 80B 残片丢弃
            val frame = ByteArray(2000) { (it % 251).toByte() }
            val baseTs = 2_000_000L
            p.onCapturedFrame(frame, frame.size, baseTs)

            val packets = rig.receivePackets(2)
            packets.forEachIndexed { i, pkt ->
                assertEquals(Protocol.FLAG_PCM, pkt.flags)
                assertEquals(baseTs + i * 5_000L, pkt.timestampUs)
                assertEquals(960, pkt.payload.size)
                assertArrayEquals(frame.copyOfRange(i * 960, (i + 1) * 960), pkt.payload)
            }
            rig.assertNoMorePackets()
        }
    }

    @Test
    fun pcmPipeline_queueOverflowCountsCaptureDropped() {
        val rig = PipelineRig(AudioQuality.LOSSLESS)
        try {
            val frame = ByteArray(3840)
            // 连续投递 200 帧（共 800 个子帧），远超 16 帧采集队列上限，必然触发挤出丢弃
            repeat(200) { rig.pipeline.onCapturedFrame(frame, frame.size, it * 20_000L) }
            assertTrue("采集队列溢出应计入 captureDropped", rig.pipeline.captureDropped > 0L)
        } finally {
            rig.close()
        }
    }

    companion object {
        /** 回环收包超时上限（ms），足够编码线程完成拆帧与 fanout 发送。 */
        private const val RECEIVE_TIMEOUT_MS = 2_000
    }
}
