package com.audiostream.minisync

import com.audiostream.minisync.codec.OpusHeaders
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** Opus 解码 CSD 头构造测试：旧版（API 21–28）标准三件套与 Android 10+ 统一 CSD 的字段布局。 */
class OpusHeadersTest {

    private fun u16le(b: ByteArray, off: Int): Int = (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun u32le(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFF) or
            ((b[off + 1].toLong() and 0xFF) shl 8) or
            ((b[off + 2].toLong() and 0xFF) shl 16) or
            ((b[off + 3].toLong() and 0xFF) shl 24)

    private fun u64le(b: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = v or ((b[off + i].toLong() and 0xFF) shl (8 * i))
        return v
    }

    private fun assertOpusHead(head: ByteArray, channels: Int, preSkip: Int) {
        assertEquals(OpusHeaders.OPUS_HEAD_SIZE, head.size)
        assertArrayEquals("OpusHead".toByteArray(Charsets.US_ASCII), head.copyOfRange(0, 8))
        assertEquals(1, head[8].toInt() and 0xFF)
        assertEquals(channels, head[9].toInt() and 0xFF)
        assertEquals(preSkip, u16le(head, 10))
        assertEquals(48_000L, u32le(head, 12))
        assertEquals(0, u16le(head, 16))
        assertEquals(0, head[18].toInt() and 0xFF)
    }

    @Test
    fun legacyHead_usesZeroPreSkipAndStereoChannels() {
        // 旧版（Android 5.1 OMX.google.opus.decoder）使用 pre-skip=0，避免裁掉实时流首帧样本
        val head = OpusHeaders.buildLegacyOpusHead(2)
        assertOpusHead(head, channels = 2, preSkip = 0)
        assertArrayEquals(head, OpusHeaders.buildOpusHead(2, 0))
    }

    @Test
    fun unifiedHead_keepsOriginalPreSkipForAndroid10Plus() {
        val head = OpusHeaders.buildOpusHead(2)
        assertOpusHead(head, channels = 2, preSkip = 312)
    }

    @Test
    fun zeroDelayBuffers_areEightZeroBytes() {
        assertArrayEquals(ByteArray(8), OpusHeaders.buildZeroU64Le())
    }

    @Test
    fun unifiedCsd_hasExactAopusLayout() {
        val csd = OpusHeaders.buildUnifiedCsd(2)
        assertEquals(83, csd.size)
        assertArrayEquals("AOPUSHDR".toByteArray(Charsets.US_ASCII), csd.copyOfRange(0, 8))
        assertEquals(19L, u64le(csd, 8))
        assertOpusHead(csd.copyOfRange(16, 35), channels = 2, preSkip = 312)
        assertArrayEquals("AOPUSDLY".toByteArray(Charsets.US_ASCII), csd.copyOfRange(35, 43))
        assertEquals(8L, u64le(csd, 43))
        assertEquals(6_500_000L, u64le(csd, 51))
        assertArrayEquals("AOPUSPRL".toByteArray(Charsets.US_ASCII), csd.copyOfRange(59, 67))
        assertEquals(8L, u64le(csd, 67))
        assertEquals(80_000_000L, u64le(csd, 75))
    }
}
