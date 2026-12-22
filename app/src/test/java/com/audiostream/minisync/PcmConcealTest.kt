package com.audiostream.minisync

import com.audiostream.minisync.playback.PcmConceal
import org.junit.Assert.*
import org.junit.Test

/** PcmConceal 丢包隐蔽单元测试：逐级衰减（×1/4、×1/16、静音）与边界长度处理。 */
class PcmConcealTest {
    /** 生成 16bit 小端单样本字节。 */
    private fun s16(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())

    /** 按 16bit 小端读取第 i 个样本。 */
    private fun sample(b: ByteArray, i: Int): Int =
        ((b[i * 2].toInt() and 0xFF) or (b[i * 2 + 1].toInt() shl 8)).toShort().toInt()

    @Test
    fun conceal_decaysByQuarterThenSixteenthThenSilence() {
        val last = byteArrayOf(*s16(1000), *s16(-2000), *s16(12000), *s16(-32768))
        val g1 = PcmConceal.conceal(last, 8, 1)
        assertEquals(250, sample(g1, 0))
        assertEquals(-500, sample(g1, 1))
        assertEquals(3000, sample(g1, 2))
        assertEquals(-8192, sample(g1, 3))
        val g2 = PcmConceal.conceal(last, 8, 2)
        assertEquals(62, sample(g2, 0)) // 1000/16 = 62 截断
        assertEquals(-125, sample(g2, 1))
        for (idx in 3..8) {
            val g = PcmConceal.conceal(last, 8, idx)
            assertArrayEquals(ByteArray(8), g)
        }
    }

    @Test
    fun conceal_handlesShortInputAndOddSize() {
        val out = PcmConceal.conceal(byteArrayOf(0x10), 960, 1)
        assertEquals(960, out.size)
        assertArrayEquals(ByteArray(960), out)
        assertArrayEquals(ByteArray(960), PcmConceal.conceal(ByteArray(0), 960, 0))
    }
}
