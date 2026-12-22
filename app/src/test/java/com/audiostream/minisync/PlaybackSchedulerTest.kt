package com.audiostream.minisync

import com.audiostream.minisync.sync.PlaybackScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 播放速率调度测试：漂移校正、欠载/积压双向偏置与限幅。 */
class PlaybackSchedulerTest {

    private fun assertFloat(expected: Double, actual: Float, delta: Double, msg: String = "") {
        assertEquals(msg, expected, actual.toDouble(), delta)
    }

    @Test
    fun deadZone_returnsExactlyOne() {
        val s = PlaybackScheduler()
        assertFloat(1.0, s.computeRate(160_000L, 160_000L), 0.0)
        assertFloat(1.0, s.computeRate(190_000L, 160_000L), 0.0) // +30ms 边界
        assertFloat(1.0, s.computeRate(130_000L, 160_000L), 0.0) // -30ms 边界
        assertFloat(1.0, s.currentRate, 0.0)
    }

    @Test
    fun lateSubmission_speedsUpSlightly() {
        val s = PlaybackScheduler()
        // 落后 40ms（误差 +40ms）：raw = 1 - (40/150)*0.001 = 0.9997333...
        // 一阶低通：1.0*0.75 + raw*0.25 = 0.99993333
        val rate = s.computeRate(200_000L, 160_000L)
        assertTrue("落后应加速 rate<1，实际 $rate", rate < 1.0f)
        assertFloat(0.9999333, rate, 5e-7)
        assertEquals(40_000L, s.lastErrorUs)
    }

    @Test
    fun earlySubmission_slowsDownSlightly() {
        val s = PlaybackScheduler()
        val rate = s.computeRate(120_000L, 160_000L)
        assertTrue("超前应减速 rate>1，实际 $rate", rate > 1.0f)
        assertFloat(1.0000667, rate, 5e-7)
    }

    @Test
    fun rateSmoothing_convergesAndClampsToPointOnePercent() {
        val s = PlaybackScheduler()
        var rate = 1.0f
        repeat(200) { rate = s.computeRate(160_000L + 150_000L, 160_000L) }
        // 满量程误差 150ms → raw = 0.999
        assertFloat(0.999, rate, 1e-5)
        // 超大误差仍被钳位在 ±0.1%
        repeat(200) { rate = s.computeRate(160_000L + 5_000_000L, 160_000L) }
        assertTrue(rate >= 0.999f)
        assertFloat(0.999, rate, 1e-5)
        repeat(200) { rate = s.computeRate(160_000L - 5_000_000L, 160_000L) }
        assertTrue(rate <= 1.001f)
        assertFloat(1.001, rate, 1e-5)
    }

    @Test
    fun returningToDeadZone_resetsRateToExactlyOne() {
        val s = PlaybackScheduler()
        repeat(20) { s.computeRate(300_000L, 160_000L) }
        assertTrue(s.currentRate < 1.0f)
        assertFloat(1.0, s.computeRate(165_000L, 160_000L), 0.0)
    }

    @Test
    fun averageAbsScheduleError() {
        val s = PlaybackScheduler()
        assertEquals(0L, s.averageAbsErrorUs())
        s.onSubmitted(10_000L)
        s.onSubmitted(-20_000L)
        s.onSubmitted(30_000L)
        assertEquals(20_000L, s.averageAbsErrorUs())
        s.reset()
        assertEquals(0L, s.averageAbsErrorUs())
        assertFloat(1.0, s.currentRate, 0.0)
    }

    @Test
    fun sinkUnderrunAndBackpressure_biasRateBothDirections() {
        val s = PlaybackScheduler()
        assertFloat(1.0, s.computeRate(160_000L, 160_000L), 0.0)
        s.reportSinkUnderrun()
        assertFloat(1.0002, s.computeRate(160_000L, 160_000L), 1e-6)
        // 多次欠载累积并钳位在上限 1.001
        repeat(20) { s.reportSinkUnderrun() }
        assertFloat(1.001, s.computeRate(160_000L, 160_000L), 1e-6)
        // 队列积压反向修正并钳位在下限 0.999
        repeat(40) { s.reportSinkBackpressure() }
        assertFloat(0.999, s.computeRate(160_000L, 160_000L), 1e-6)
        // reset 清空漂移偏置
        s.reset()
        assertFloat(1.0, s.computeRate(160_000L, 160_000L), 0.0)
    }
}
