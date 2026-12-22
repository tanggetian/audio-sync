package com.audiostream.minisync

import com.audiostream.minisync.codec.AdpcmDecoder
import com.audiostream.minisync.codec.AdpcmEncoder
import com.audiostream.minisync.codec.AdpcmAudioCodec
import com.audiostream.minisync.codec.AudioCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/** ADPCM 兜底编解码测试：帧尺寸、误差/相关性、自包含重同步与积压丢弃计数。 */
class PcmCodecTest {

    private val format = AudioCodec.Format(
        sampleRate = 48_000,
        channelCount = 2,
        bitrate = 384_000,
        frameDurationMs = 20,
    )

    private fun readS16(buf: ByteArray, sampleIndex: Int): Int {
        val lo = buf[sampleIndex * 2].toInt() and 0xFF
        val hi = buf[sampleIndex * 2 + 1].toInt() and 0xFF
        return if (hi and 0x80 != 0) ((hi shl 8) or lo) - 0x10000 else (hi shl 8) or lo
    }

    private fun writeS16(buf: ByteArray, sampleIndex: Int, v: Int) {
        buf[sampleIndex * 2] = (v and 0xFF).toByte()
        buf[sampleIndex * 2 + 1] = ((v shr 8) and 0xFF).toByte()
    }

    private fun stereoFrames(byteSize: Int): Int = byteSize / 4
    private fun monoUpmix(upmix: ByteArray, size: Int) = upmix.copyOf(size)

    private fun sineStereo(frames: Int, leftFreq: Double, rightFreq: Double, amp: Int = 16000): ByteArray {
        val out = ByteArray(frames * 4)
        for (f in 0 until frames) {
            val t = f / 48_000.0
            val l = (sin(2 * PI * leftFreq * t) * amp).toInt()
            val r = (sin(2 * PI * rightFreq * t) * (amp / 2)).toInt()
            writeS16(out, f * 2, l)
            writeS16(out, f * 2 + 1, r)
        }
        return out
    }

    @Test
    fun adpcm_roundTrip_20msStereo_hasExpectedSizesAndLowError() {
        val input = sineStereo(960, 440.0, 660.0)
        assertEquals(3840, input.size)

        val enc = AdpcmEncoder(48_000)
        val compressed = enc.encode(input, input.size)
        assertNotNull(compressed)
        assertEquals(963, compressed!!.size)

        val dec = AdpcmDecoder(48_000)
        val decoded = dec.decode(compressed, compressed.size)
        assertNotNull(decoded)
        assertEquals(3840, decoded!!.size)

        // 误差与相关性
        val n = 960 * 2
        var sigPower = 0.0
        var errPower = 0.0
        var dot = 0.0
        var sig2 = 0.0
        var dec2 = 0.0
        for (i in 0 until n) {
            val s = readS16(input, i).toDouble()
            val d = readS16(decoded, i).toDouble()
            val e = d - s
            sigPower += s * s
            errPower += e * e
            dot += s * d
            sig2 += s * s
            dec2 += d * d
        }
        val errRms = sqrt(errPower / n)
        val sigRms = sqrt(sigPower / n)
        val corr = dot / (sqrt(sig2) * sqrt(dec2) + 1e-9)
        assertTrue("重建 RMS=$sigRms 误差 RMS=$errRms 过大", errRms < sigRms * 0.35)
        assertTrue("相关性 $corr 过低", corr > 0.85)
    }

    @Test
    fun adpcm_negativeHalfWave_preservesSign() {
        val input = ByteArray(960 * 4)
        for (i in 0 until 960 * 2) writeS16(input, i, -8000)
        val enc = AdpcmEncoder(48_000)
        val compressed = enc.encode(input, input.size)!!
        val dec = AdpcmDecoder(48_000)
        val decoded = dec.decode(compressed, compressed.size)!!
        var sum = 0.0
        for (i in 0 until 960 * 2) sum += readS16(decoded, i)
        val avg = sum / (960 * 2)
        assertTrue("全负半周输入解码均值应为负，实际 $avg", avg < -4000.0)
    }

    @Test
    fun adpcm_silenceStaysSilent() {
        val input = ByteArray(3840)
        val compressed = AdpcmEncoder(48_000).encode(input, input.size)!!
        val decoded = AdpcmDecoder(48_000).decode(compressed, compressed.size)!!
        assertEquals(3840, decoded.size)
        // IMA ADPCM 无零码字：静音会带 bounded 量化噪声（初始 step=7 → 最大 ±3）
        for (i in 0 until 960 * 2) {
            val v = readS16(decoded, i)
            assertTrue("静音解码样本 $i 噪声过大: $v", abs(v) <= 8)
        }
    }

    @Test
    fun adpcmEncoderDecoder_resetGivesDeterministicResult() {
        val input = sineStereo(480, 300.0, 500.0)
        val enc = AdpcmEncoder(48_000)
        val a = enc.encode(input, input.size)!!
        enc.reset()
        val b = enc.encode(input, input.size)!!
        assertTrue(a.contentEquals(b))
        val dec = AdpcmDecoder(48_000)
        val da = dec.decode(a, a.size)!!
        dec.reset()
        val db = dec.decode(a, a.size)!!
        assertTrue(da.contentEquals(db))
    }

    @Test
    fun adpcmAudioCodec_feedAndPollContract() {
        val codec = AdpcmAudioCodec(format)
        assertTrue(codec.isAdpcm)
        assertTrue(codec.init())

        val frame1 = sineStereo(960, 440.0, 440.0)
        val frame2 = sineStereo(960, 880.0, 880.0)
        assertTrue(codec.feed(frame1, frame1.size, 111_000L))
        assertTrue(codec.feed(frame2, frame2.size, 131_000L))

        val out1 = codec.pollOutput()
        assertNotNull(out1)
        assertEquals(963, out1!!.size)
        assertEquals(960, out1.sampleCount)
        assertEquals(111_000L, out1.captureTimestampUs)
        val out2 = codec.pollOutput()!!
        assertEquals(131_000L, out2.captureTimestampUs)
        assertNull(codec.pollOutput())

        // 空输入不产出输出但返回 true
        assertTrue(codec.feed(ByteArray(0), 0, 150_000L))
        assertNull(codec.pollOutput())

        codec.release()
        assertTrue(codec.feed(frame1, frame1.size, 200_000L) == false)
    }

    @Test
    fun adpcmAudioCodec_outputBacklogCappedAt8_keepsLatest() {
        val codec = AdpcmAudioCodec(format)
        codec.init()
        val pcm = ByteArray(3840)
        for (i in 0 until 10) {
            assertTrue(codec.feed(pcm, pcm.size, i * 20_000L))
        }
        var count = 0
        var firstTs = -1L
        while (true) {
            val o = codec.pollOutput() ?: break
            if (count == 0) firstTs = o.captureTimestampUs
            count++
        }
        assertEquals(8, count)
        // 丢最旧 2 帧，保留第 3..10 帧（时间戳从 40ms 开始）
        assertEquals(40_000L, firstTs)
        assertEquals("ADPCM 积压丢弃应计数并上报", 2L, codec.outputBacklogDropped)
    }

    @Test
    fun adpcmDecoder_rejectsEmptyOrHeaderOnlyInput() {
        val dec = AdpcmDecoder(48_000)
        assertNull(dec.decode(ByteArray(0), 0))
        assertNull(dec.decode(ByteArray(3), 3))
    }

    @Test
    fun adpcmCodec_sizeComputationsMatchFrameDurations() {
        // 48k 立体声 20ms = 960 采样帧 = 1920 个 16bit 采样 = 3840 字节
        assertEquals(960, stereoFrames(3840))
        // 4bit/采样 → 1920 半字节 = 960 字节
        val enc = AdpcmEncoder(48_000)
        val out = enc.encode(ByteArray(3840), 3840)
        assertNotNull(out)
        assertEquals(963, out!!.size) // 3 字节帧内状态头 + 960 字节 nibble
        // 解码恢复 3840 字节
        val dec = AdpcmDecoder(48_000).decode(out, out.size)
        assertEquals(3840, dec!!.size)
    }

    @Test
    fun adpcmDecoder_frameIsSelfContained_droppedOrResetResyncs() {
        val enc = AdpcmEncoder(48_000)
        val f1 = enc.encode(sineStereo(960, 440.0, 660.0), 3840)!!
        val f2 = enc.encode(sineStereo(960, 520.0, 780.0), 3840)!!
        val f3 = enc.encode(sineStereo(960, 600.0, 900.0), 3840)!!

        val seqDec = AdpcmDecoder(48_000)
        seqDec.decode(f1, f1.size)
        val d2Seq = seqDec.decode(f2, f2.size)!!
        val d3Seq = seqDec.decode(f3, f3.size)!!

        // 丢帧后重启：从 f2 直接开始应得到与顺序解码 f2 完全一致的结果
        val dropDec = AdpcmDecoder(48_000)
        val d2Drop = dropDec.decode(f2, f2.size)!!
        assertArrayEquals("丢帧后 f2 应与顺序解码一致", d2Seq, d2Drop)
        // 中途 reset（重连）后解 f3 也应一致
        dropDec.reset()
        val d3Reset = dropDec.decode(f3, f3.size)!!
        assertArrayEquals("reset 后 f3 应与顺序解码一致", d3Seq, d3Reset)
    }
}
