package com.audiostream.minisync

import com.audiostream.minisync.codec.AdpcmAudioCodec
import com.audiostream.minisync.codec.AudioCodec
import com.audiostream.minisync.codec.OpusEncoder
import com.audiostream.minisync.codec.RawPcmCodec
import org.junit.Assert.*
import org.junit.Test

class RawPcmCodecTest {
    private val format = AudioCodec.Format(48_000, 2, 1_536_000, 20)

    @Test
    fun rawPcm_accepts5msSubframesWithGivenTimestamp() {
        val codec = RawPcmCodec(format)
        assertTrue(codec.init())
        assertTrue(codec.isPcm)
        assertFalse(codec.isAdpcm)
        assertEquals(5, codec.frameDurationMs)
        val input = ByteArray(3840) { (it % 251).toByte() }
        for (i in 0 until 4) {
            val chunk = input.copyOfRange(i * 960, (i + 1) * 960)
            assertTrue(codec.feed(chunk, chunk.size, 1_000_000L + i * 5_000L))
        }
        val outs = generateSequence { codec.pollOutput() }.toList()
        assertEquals(4, outs.size)
        outs.forEachIndexed { i, f ->
            assertEquals(960, f.size)
            assertEquals(960, f.data.size)
            assertEquals(240, f.sampleCount)
            assertEquals(1_000_000L + i * 5_000L, f.captureTimestampUs)
            assertArrayEquals(input.copyOfRange(i * 960, (i + 1) * 960), f.data)
        }
        assertNull(codec.pollOutput())
    }

    @Test
    fun rawPcm_backlogCapAndRelease() {
        val codec = RawPcmCodec(format)
        codec.init()
        val sub = ByteArray(960)
        repeat(16) { assertTrue(codec.feed(sub, sub.size, it * 5_000L)) } // 16 个 5ms 帧，上限 8
        assertEquals(8L, codec.outputBacklogDropped)
        var count = 0
        while (codec.pollOutput() != null) count++
        assertEquals(8, count)
        codec.release()
        assertFalse(codec.feed(sub, sub.size, 200_000L))
    }

    @Test
    fun rawPcm_ignoresEmptyAndShortInput() {
        val codec = RawPcmCodec(format)
        codec.init()
        assertTrue(codec.feed(ByteArray(0), 0, 0L))
        assertTrue(codec.feed(ByteArray(100), 100, 0L))
        assertNull(codec.pollOutput())
        assertTrue(codec.feed(ByteArray(960), 960, 0L))
        assertEquals(960, codec.pollOutput()!!.size)
    }

    @Test
    fun audioCodec_frameDurationDefaults() {
        assertEquals(20, AdpcmAudioCodec(format).frameDurationMs)
        assertEquals(
            listOf(384_000, 256_000, 96_000),
            OpusEncoder.bitrateCandidates(384_000),
        )
        assertEquals(listOf(256_000, 96_000), OpusEncoder.bitrateCandidates(256_000))
        assertEquals(listOf(128_000, 96_000), OpusEncoder.bitrateCandidates(128_000))
    }
}
