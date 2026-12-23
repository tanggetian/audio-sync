package com.audiostream.syncl

import com.audiostream.minisync.codec.AdpcmDecoder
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

/**
 * IMA ADPCM 解码测试：帧尺寸、误差/相关性、自包含重同步与边界输入。
 * 接收端只包含解码器；测试内保留与发送端一致的参考编码器用于生成测试帧（不随 APK 发布）。
 */
class PcmCodecTest {

    /** 与发送端 AdpcmEncoder 完全一致的参考编码器（4:1 IMA ADPCM，3 字节状态头）。 */
    private class ReferenceEncoder {
        private var predictor = 0
        private var index = 0

        fun encode(pcm: ByteArray, size: Int): ByteArray? {
            val safeSize = size.coerceIn(0, pcm.size)
            val sampleCount = safeSize / 2
            if (sampleCount <= 0) return null
            val nibbleBytes = (sampleCount + 1) / 2
            val out = ByteArray(3 + nibbleBytes)
            out[0] = (predictor and 0xFF).toByte()
            out[1] = ((predictor shr 8) and 0xFF).toByte()
            out[2] = index.toByte()
            var sampleIdx = 0
            var i = 0
            while (i + 1 < safeSize) {
                val sample = (pcm[i].toInt() and 0xFF) or ((pcm[i + 1].toInt() and 0xFF) shl 8)
                val signedSample = if (sample and 0x8000 != 0) sample - 0x10000 else sample
                val diff = (signedSample - predictor).coerceIn(-32768, 32767)
                var bestCode = 0
                var bestErr = Int.MAX_VALUE
                for (c in 0 until 16) {
                    val effIdx = (index + (c shr 2)).coerceIn(0, 88)
                    val effStep = AdpcmDecoder.STEP_TABLE[effIdx]
                    var mag = if (c and 1 != 0) effStep else effStep shr 1
                    if (c and 4 != 0) mag *= 2
                    if (c and 8 != 0) mag *= 4
                    val recon = if (c and 2 != 0) -mag else mag
                    val err = abs(recon - diff)
                    if (err < bestErr) {
                        bestErr = err
                        bestCode = c
                    }
                }
                val code = bestCode
                val effIdx = (index + (code shr 2)).coerceIn(0, 88)
                val effStep = AdpcmDecoder.STEP_TABLE[effIdx]
                var recon = if (code and 1 != 0) effStep else effStep shr 1
                if (code and 4 != 0) recon *= 2
                if (code and 8 != 0) recon *= 4
                predictor = (predictor + (if (code and 2 != 0) -recon else recon)).coerceIn(-32768, 32767)
                index = (index + AdpcmDecoder.STEP_INDEX[code and 0x0F]).coerceIn(0, 88)
                val nibble = code and 0x0F
                val bytePos = 3 + (sampleIdx shr 1)
                if (sampleIdx and 1 == 0) {
                    out[bytePos] = nibble.toByte()
                } else {
                    out[bytePos] = ((out[bytePos].toInt() and 0x0F) or (nibble shl 4)).toByte()
                }
                sampleIdx++
                i += 2
            }
            return out
        }
    }

    private fun readS16(buf: ByteArray, sampleIndex: Int): Int {
        val lo = buf[sampleIndex * 2].toInt() and 0xFF
        val hi = buf[sampleIndex * 2 + 1].toInt() and 0xFF
        return if (hi and 0x80 != 0) ((hi shl 8) or lo) - 0x10000 else (hi shl 8) or lo
    }

    private fun writeS16(buf: ByteArray, sampleIndex: Int, v: Int) {
        buf[sampleIndex * 2] = (v and 0xFF).toByte()
        buf[sampleIndex * 2 + 1] = ((v shr 8) and 0xFF).toByte()
    }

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

        val compressed = ReferenceEncoder().encode(input, input.size)
        assertNotNull(compressed)
        assertEquals(963, compressed!!.size)

        val dec = AdpcmDecoder(48_000)
        val decoded = dec.decode(compressed, compressed.size)
        assertNotNull(decoded)
        assertEquals(3840, decoded!!.size)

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
        val compressed = ReferenceEncoder().encode(input, input.size)!!
        val decoded = AdpcmDecoder(48_000).decode(compressed, compressed.size)!!
        var sum = 0.0
        for (i in 0 until 960 * 2) sum += readS16(decoded, i)
        val avg = sum / (960 * 2)
        assertTrue("全负半周输入解码均值应为负，实际 $avg", avg < -4000.0)
    }

    @Test
    fun adpcm_silenceStaysSilent() {
        val input = ByteArray(3840)
        val compressed = ReferenceEncoder().encode(input, input.size)!!
        val decoded = AdpcmDecoder(48_000).decode(compressed, compressed.size)!!
        assertEquals(3840, decoded.size)
        // IMA ADPCM 无零码字：静音会带 bounded 量化噪声（初始 step=7 → 最大 ±3）
        for (i in 0 until 960 * 2) {
            val v = readS16(decoded, i)
            assertTrue("静音解码样本 $i 噪声过大: $v", abs(v) <= 8)
        }
    }

    @Test
    fun adpcmDecoder_resetGivesDeterministicResult() {
        val input = sineStereo(480, 300.0, 500.0)
        val a = ReferenceEncoder().encode(input, input.size)!!
        val dec = AdpcmDecoder(48_000)
        val da = dec.decode(a, a.size)!!
        dec.reset()
        val db = dec.decode(a, a.size)!!
        assertTrue(da.contentEquals(db))
    }

    @Test
    fun adpcmDecoder_rejectsEmptyOrHeaderOnlyInput() {
        val dec = AdpcmDecoder(48_000)
        assertNull(dec.decode(ByteArray(0), 0))
        assertNull(dec.decode(ByteArray(3), 3))
        // size 小于等于帧头长度或为负时按空输入处理，不越界抛异常
        assertNull(dec.decode(ByteArray(10), -5))
        assertNull(dec.decode(ByteArray(10), 3))
    }

    @Test
    fun adpcmDecoder_fullFrameSize() {
        // 4bit/采样：960 字节 nibble + 3 字节帧头 = 963 字节 → 还原 3840 字节 PCM（20ms/48k/立体声/16bit）
        val frame = ByteArray(963)
        val decoded = AdpcmDecoder(48_000).decode(frame, frame.size)!!
        assertEquals(3840, decoded.size)
    }

    @Test
    fun adpcmDecoder_decodesKnownStateHeader() {
        // 帧头：predictor=1000（LE16: E8 03），index=0；负载 0x70 → 先低半字节 0 再高半字节 7
        val frame = byteArrayOf(0xE8.toByte(), 0x03, 0x00, 0x70)
        val out = AdpcmDecoder(48_000).decode(frame, frame.size)!!
        assertEquals(4, out.size)
        // 码字 0：effStep=7，recon=3，符号 + → 1003；索引 -1 夹到 0
        // 码字 7（0b0111）：effIdx=0+1=1 → step=8，recon=8*2=16，符号 - → 987；索引 +8 → 8
        assertEquals(1003, readS16(out, 0))
        assertEquals(987, readS16(out, 1))

        // 负 predictor 帧头：-8000（LE16: C0 E0），码字 0 → -7997、-7994
        val neg = byteArrayOf(0xC0.toByte(), 0xE0.toByte(), 0x00, 0x00)
        val negOut = AdpcmDecoder(48_000).decode(neg, neg.size)!!
        assertEquals(-7997, readS16(negOut, 0))
        assertEquals(-7994, readS16(negOut, 1))
    }

    @Test
    fun adpcmDecoder_frameIsSelfContained_droppedOrResetResyncs() {
        val enc = ReferenceEncoder()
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
