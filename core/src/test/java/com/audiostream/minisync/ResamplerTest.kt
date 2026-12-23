package com.audiostream.minisync

import com.audiostream.minisync.sync.StreamResampler
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 流式重采样器测试：输出连续性、相位与边界处理。 */
class ResamplerTest {

    private fun pcm(constantLeft: Int, constantRight: Int, frames: Int): ByteArray {
        val out = ByteArray(frames * 4)
        for (f in 0 until frames) {
            writeSample(out, f * 2, constantLeft)
            writeSample(out, f * 2 + 1, constantRight)
        }
        return out
    }

    private fun writeSample(buf: ByteArray, sampleIndex: Int, v: Int) {
        buf[sampleIndex * 2] = (v and 0xFF).toByte()
        buf[sampleIndex * 2 + 1] = ((v shr 8) and 0xFF).toByte()
    }

    private fun readSample(buf: ByteArray, sampleIndex: Int): Int {
        val lo = buf[sampleIndex * 2].toInt() and 0xFF
        val hi = buf[sampleIndex * 2 + 1].toInt() and 0xFF
        return if (hi and 0x80 != 0) ((hi shl 8) or lo) - 0x10000 else (hi shl 8) or lo
    }

    @Test
    fun rateOne_isIdentityAndResetsPhase() {
        val r = StreamResampler(2)
        val input = ByteArray(3840) { (it * 13 + 7).toByte() }
        val out = r.process(input, input.size, 1.0f)
        assertArrayEquals(input, out)
    }

    @Test
    fun stereoChannels_areIndependent() {
        val r = StreamResampler(2)
        val input = pcm(10000, -10000, 960)
        val out = r.process(input, input.size, 0.95f)
        val outFrames = out.size / 4
        assertTrue(outFrames > 900)
        for (f in 0 until outFrames) {
            val l = readSample(out, f * 2)
            val rr = readSample(out, f * 2 + 1)
            assertEquals("L 声道被污染", 10000.0, l.toDouble(), 1.0)
            assertEquals("R 声道被污染", -10000.0, rr.toDouble(), 1.0)
        }
    }

    @Test
    fun negativeSamples_stayNegative() {
        val r = StreamResampler(2)
        val input = pcm(-8000, -8000, 480)
        val out = r.process(input, input.size, 0.97f)
        val outFrames = out.size / 4
        assertTrue(outFrames > 400)
        for (f in 0 until outFrames) {
            assertTrue(readSample(out, f * 2) < 0)
            assertTrue(readSample(out, f * 2 + 1) < 0)
        }
    }

    @Test
    fun rateGreaterThanOne_outputsMoreFrames_andLongTermRateMatches() {
        val r = StreamResampler(2)
        val framesPerChunk = 960
        val input = pcm(1000, 2000, framesPerChunk)
        var totalOutFrames = 0
        val chunks = 100
        for (i in 0 until chunks) {
            val out = r.process(input, input.size, 1.001f)
            totalOutFrames += out.size / 4
            // 每帧输出只能是 960 或 961 个采样帧（±1）
            assertTrue(out.size / 4 in 959..962)
        }
        val expected = framesPerChunk * chunks * 1.001
        assertTrue(
            "长期输出帧数 $totalOutFrames 应接近 $expected",
            kotlin.math.abs(totalOutFrames - expected) <= 2.0,
        )
        // 输出总时长比输入更长（播放变慢）
        assertTrue(totalOutFrames > framesPerChunk * chunks)
    }

    @Test
    fun rateLessThanOne_outputsFewerFramesLongTerm() {
        val r = StreamResampler(2)
        val framesPerChunk = 960
        val input = pcm(500, -500, framesPerChunk)
        var totalOutFrames = 0
        val chunks = 100
        for (i in 0 until chunks) {
            val out = r.process(input, input.size, 0.999f)
            totalOutFrames += out.size / 4
        }
        val expected = framesPerChunk * chunks * 0.999
        assertTrue(
            "长期输出帧数 $totalOutFrames 应接近 $expected",
            kotlin.math.abs(totalOutFrames - expected) <= 2.0,
        )
        assertTrue(totalOutFrames < framesPerChunk * chunks)
    }

    @Test
    fun reset_makesOutputDeterministic() {
        val r = StreamResampler(2)
        val input = ByteArray(3840) { (it * 3).toByte() }
        r.process(input, input.size, 1.0005f)
        r.process(input, input.size, 1.0005f)
        r.reset()
        val afterReset = r.process(input, input.size, 1.0005f)
        val fresh = StreamResampler(2).process(input, input.size, 1.0005f)
        assertArrayEquals(fresh, afterReset)
    }

    @Test
    fun monoWorks() {
        val r = StreamResampler(1)
        val input = ByteArray(960 * 2)
        for (i in 0 until 960) writeSample(input, i, -3000)
        val out = r.process(input, input.size, 0.98f)
        val outFrames = out.size / 2
        assertTrue(outFrames in 930..950)
        for (f in 0 until outFrames) assertEquals(-3000.0, readSample(out, f).toDouble(), 1.0)
    }
}
