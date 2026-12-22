package com.audiostream.minisync

import com.audiostream.minisync.sync.ClockSync
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 时钟同步测试：offset/RTT 公式、平滑收敛、跳变拒绝、RTT 放宽与 reset。 */
class ClockSyncTest {

    private val base = 1_000_000_000L

    /** 构造一次对称往返：上行 upUs、源处理 procUs、下行 downUs；sourceOffset = 源时钟 - 本地时钟。 */
    private fun roundTrip(
        sync: ClockSync,
        t1: Long,
        upUs: Long = 4_000L,
        procUs: Long = 1_000L,
        downUs: Long = 4_000L,
        sourceOffset: Long = 500_000L,
    ): ClockSync.Sample? {
        val t2 = t1 + upUs + sourceOffset
        val t3 = t2 + procUs
        val t4 = t3 + downUs - sourceOffset
        return sync.addSample(t1, t2, t3, t4)
    }

    @Test
    fun offsetFormula_symmetricRoundTrip_isExact() {
        val sync = ClockSync()
        val s = roundTrip(sync, t1 = base, sourceOffset = 500_000L)
        assertNotNull(s)
        assertEquals(500_000L, s!!.offsetUs)
        assertEquals(8_000L, s.rttUs) // (up+down)=8000, proc 不计入
        assertEquals(500_000L, s.smoothedOffsetUs)
        assertEquals(500_000L, sync.offsetUs())
        assertFalse(sync.isReady())
        assertEquals(1, sync.sampleCount())
    }

    @Test
    fun offsetFormula_asymmetricDelayHasHalfDifferenceError() {
        val sync = ClockSync()
        // 上行 10ms，下行 2ms → NTP offset 偏 +4ms
        val s = roundTrip(sync, t1 = base, upUs = 10_000L, downUs = 2_000L, sourceOffset = -300_000L)
        assertNotNull(s)
        assertEquals(-300_000L + (10_000L - 2_000L) / 2, s!!.offsetUs)
    }

    @Test
    fun readyAfterTwoValidSamples_andSmoothingApplied() {
        val sync2 = ClockSync()
        roundTrip(sync2, base, sourceOffset = 400_000L)
        assertFalse(sync2.isReady())
        // 第二个样本 480ms：中位数 440ms，平滑 = (400*3 + 440)/4 = 410ms
        val s2 = roundTrip(sync2, base + 1_000_000L, sourceOffset = 480_000L)
        assertNotNull(s2)
        assertTrue(sync2.isReady())
        assertEquals(480_000L, s2!!.offsetUs) // 本次原始样本
        assertEquals(410_000L, s2.smoothedOffsetUs) // 中位数 440 与当前 400 平滑
        assertEquals(410_000L, sync2.offsetUs())
    }

    @Test
    fun rttAbove200msOrNegative_isRejected() {
        val sync = ClockSync()
        // 下行 250ms → RTT 254ms > 200ms
        assertNull(roundTrip(sync, base, downUs = 250_000L))
        assertEquals(0, sync.sampleCount())
        assertNull(sync.addSample(1000, 2000, 5000, 3000)) // (t4-t1)-(t3-t2) = 2000-3000 < 0
        assertEquals(0, sync.sampleCount())
        // 恰好 200ms 可接受
        val ok = roundTrip(sync, base, upUs = 100_000L, procUs = 0L, downUs = 100_000L)
        assertNotNull(ok)
        assertEquals(200_000L, ok!!.rttUs)
        assertEquals(1, sync.sampleCount())
    }

    @Test
    fun rttAbove200ms_isAcceptedAfterRepeatedRejectsUntilReady() {
        val sync = ClockSync()
        assertNull(roundTrip(sync, base, downUs = 250_000L))
        assertNull(roundTrip(sync, base + 1_000_000L, downUs = 250_000L))
        val s1 = roundTrip(sync, base + 2_000_000L, downUs = 250_000L)
        assertNotNull("连续 RTT>200ms 拒绝后应放宽以完成粗同步", s1)
        // 放宽样本会打断连续超限计数，需要重新累计 2 次拒绝
        assertNull(roundTrip(sync, base + 3_000_000L, downUs = 250_000L))
        assertNull(roundTrip(sync, base + 4_000_000L, downUs = 250_000L))
        val s2 = roundTrip(sync, base + 5_000_000L, downUs = 250_000L)
        assertNotNull(s2)
        assertTrue(sync.isReady())
        assertEquals(2, sync.sampleCount())
    }

    @Test
    fun rttAboveRelaxedLimit_isRejectedEvenAfterRejects() {
        val sync = ClockSync()
        assertNull(roundTrip(sync, base, downUs = 250_000L))
        assertNull(roundTrip(sync, base + 1_000_000L, downUs = 250_000L))
        assertNull("放宽上限为 1s，RTT>1s 即使已累计拒绝仍应丢弃", roundTrip(sync, base + 2_000_000L, downUs = 1_200_000L))
        assertEquals(0, sync.sampleCount())
        assertNotNull(roundTrip(sync, base + 3_000_000L, downUs = 250_000L))
        assertEquals(1, sync.sampleCount())
    }

    @Test
    fun reset_clearsRttRejectStreak() {
        val sync = ClockSync()
        assertNull(roundTrip(sync, base, downUs = 250_000L))
        assertNull(roundTrip(sync, base + 1_000_000L, downUs = 250_000L))
        sync.reset()
        assertNull("reset 后应重新累计连续拒绝", roundTrip(sync, base + 2_000_000L, downUs = 250_000L))
        assertNull(roundTrip(sync, base + 3_000_000L, downUs = 250_000L))
        assertEquals(0, sync.sampleCount())
        assertNotNull(roundTrip(sync, base + 4_000_000L, downUs = 250_000L))
        assertEquals(1, sync.sampleCount())
    }

    @Test
    fun medianOfWindowAndSmoothingConverge() {
        val sync = ClockSync()
        // 两个 100ms 样本
        roundTrip(sync, base, sourceOffset = 100_000L)
        roundTrip(sync, base + 1_000_000L, sourceOffset = 100_000L)
        // 之后连续 40ms 样本：窗口 7 个最终全是 40ms，平滑值应向 40ms 收敛
        var t = base + 2_000_000L
        repeat(60) {
            roundTrip(sync, t, sourceOffset = 40_000L)
            t += 1_000_000L
        }
        assertTrue("平滑值应收敛到 40ms 附近，实际 ${sync.offsetUs()}", kotlin.math.abs(sync.offsetUs() - 40_000L) <= 2_000L)
        // 最近 7 个样本已被挤出，中位数=40ms
    }

    @Test
    fun medianWindowCapsAtSeven() {
        val sync = ClockSync()
        val offsets = longArrayOf(0, 10_000, 20_000, 30_000, 40_000, 50_000, 60_000)
        var t = base
        for (o in offsets) {
            roundTrip(sync, t, sourceOffset = o)
            t += 1_000_000L
        }
        assertEquals(7, sync.sampleCount())
        assertEquals(8_000L, sync.rttUs()) // RTT 中位数（窗口固定 7）
    }

    @Test
    fun rejectedJump_isDroppedAndCounted() {
        val sync = ClockSync()
        var t = base
        // 7 个 0ms 样本（窗口满，中位数 0）
        repeat(7) {
            roundTrip(sync, t, sourceOffset = 0L)
            t += 1_000_000L
        }
        assertTrue(sync.isReady())
        assertEquals(0L, sync.offsetUs())
        // 连续加入 300ms 样本：第 4 个使窗口内 4 个离群值 → 中位数跳变到 300ms，应被丢弃
        repeat(3) {
            val s = roundTrip(sync, t, sourceOffset = 300_000L)
            assertNotNull(s) // 前 3 个中位数仍为 0，被接受（平滑值几乎不变）
            t += 1_000_000L
        }
        val rejected = roundTrip(sync, t, sourceOffset = 300_000L)
        assertNull(rejected)
        assertEquals(1L, sync.rejectedCount())
        assertTrue("平滑值应仍接近 0，实际 ${sync.offsetUs()}", kotlin.math.abs(sync.offsetUs()) < 5_000L)
        assertEquals(7, sync.sampleCount())
    }

    @Test
    fun reset_clearsEverything() {
        val sync = ClockSync()
        roundTrip(sync, base, sourceOffset = 123_000L)
        roundTrip(sync, base + 1_000_000L, sourceOffset = 123_000L)
        assertTrue(sync.isReady())
        sync.reset()
        assertFalse(sync.isReady())
        assertEquals(0, sync.sampleCount())
        assertEquals(0L, sync.offsetUs())
        assertEquals(0L, sync.rttUs())
        assertEquals(0L, sync.rejectedCount())
        // reset 后重新两样本可用
        roundTrip(sync, base, sourceOffset = 50_000L)
        roundTrip(sync, base + 1_000_000L, sourceOffset = 50_000L)
        assertTrue(sync.isReady())
        assertEquals(50_000L, sync.offsetUs())
    }
}
