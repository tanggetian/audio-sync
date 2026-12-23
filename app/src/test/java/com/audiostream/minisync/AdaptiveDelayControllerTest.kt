package com.audiostream.minisync

import com.audiostream.minisync.sync.AdaptiveDelayController
import com.audiostream.minisync.sync.AdaptiveDelayController.ReceiverReport
import com.audiostream.minisync.sync.ReceiverStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 会话级自适应延迟决策测试：快升限速、两段式慢降（首步 9s、续降 3s）与 3000ms 上限。 */
class AdaptiveDelayControllerTest {

    private fun report(
        suggested: Int = 160,
        late: Int = 0,
        underruns: Int = 0,
        loss: Int = 0,
    ) = ReceiverReport(suggested, late, underruns, loss)

    @Test
    fun initialState_is160AndEpoch1() {
        val c = AdaptiveDelayController()
        assertEquals(160, c.delayMs)
        assertEquals(1L, c.epoch)
        assertEquals(160_000L, c.delayUs())
        // 初始值越界被钳位
        assertEquals(150, AdaptiveDelayController(initialDelayMs = 10).delayMs)
        assertEquals(3000, AdaptiveDelayController(initialDelayMs = 9999).delayMs)
    }

    @Test
    fun cleanReportWithEqualSuggested_doesNothing() {
        val c = AdaptiveDelayController()
        val d = c.update(1_000_000L, listOf(report(suggested = 160)))
        assertFalse(d.changed)
        assertEquals(160, c.delayMs)
        assertEquals(1L, c.epoch)
    }

    @Test
    fun fastRise_stepsAtMost40msPerSecondUntilSatisfied() {
        val c = AdaptiveDelayController()
        var t = 1_000_000L
        val r = listOf(report(suggested = 400))
        val expected = listOf(200, 240, 280, 320, 360, 400)
        for ((idx, exp) in expected.withIndex()) {
            val d = c.update(t, r)
            assertTrue("第 $idx 次应抬升", d.changed)
            assertEquals(exp, d.delayMs)
            assertEquals((idx + 2).toLong(), d.epoch)
            t += 1_000_000L
        }
        // 已满足 needed=400 不再抬升
        val d = c.update(t, r)
        assertFalse(d.changed)
        assertEquals(400, c.delayMs)
        // epoch 严格递增
        assertEquals(7L, c.epoch)
    }

    @Test
    fun fastRise_smallNeededRisesOnlyToNeeded() {
        val c = AdaptiveDelayController()
        val d = c.update(1_000_000L, listOf(report(suggested = 175)))
        assertTrue(d.changed)
        assertEquals(175, d.delayMs)
        assertEquals(2L, d.epoch)
    }

    @Test
    fun fastRise_cappedAt3000() {
        val c = AdaptiveDelayController(initialDelayMs = 2980)
        val d = c.update(1_000_000L, listOf(report(suggested = 5000)))
        assertTrue(d.changed)
        assertEquals(3000, d.delayMs)
        // 已在 3000，不再变化
        val d2 = c.update(2_000_000L, listOf(report(suggested = 5000)))
        assertFalse(d2.changed)
        assertEquals(3000, c.delayMs)
    }

    @Test
    fun fastRise_canReach3000msThroughRepeatedSteps() {
        val c = AdaptiveDelayController()
        var t = 1_000_000L
        val r = listOf(report(suggested = 3000))
        var last = c.delayMs
        var steps = 0
        while (c.delayMs < 3000 && steps < 100) {
            val d = c.update(t, r)
            assertTrue(d.changed)
            assertTrue("每次最多抬升 40ms", d.delayMs - last <= 40)
            last = d.delayMs
            t += 1_000_000L
            steps++
        }
        assertEquals(3000, c.delayMs)
        // 从 160 起每步 +40：160,200,...,3000 共 71 步
        assertEquals(71, steps)
        assertFalse(c.update(t, r).changed)
    }

    @Test
    fun fastRise_rateLimitedToOnePerSecond() {
        val c = AdaptiveDelayController()
        val r = listOf(report(suggested = 400))
        assertTrue(c.update(1_000_000L, r).changed)
        assertEquals(200, c.delayMs)
        // 0.5s 后再次调用：不抬升
        assertFalse(c.update(1_500_000L, r).changed)
        assertEquals(200, c.delayMs)
        assertEquals(2L, c.epoch)
        // 满 1s 后可再次抬升
        assertTrue(c.update(2_000_000L, r).changed)
        assertEquals(240, c.delayMs)
        assertEquals(3L, c.epoch)
    }

    @Test
    fun lateOrUnderrun_triggersAtLeast40msRise() {
        val c = AdaptiveDelayController()
        val d = c.update(1_000_000L, listOf(report(suggested = 160, late = 1)))
        assertTrue(d.changed)
        assertEquals(200, d.delayMs)
    }

    @Test
    fun underrun_triggersRise() {
        val c = AdaptiveDelayController()
        val d = c.update(1_000_000L, listOf(report(suggested = 150, underruns = 2)))
        assertEquals(200, d.delayMs)
        assertTrue(d.changed)
    }

    @Test
    fun lossOnly_triggers20msRise() {
        val c = AdaptiveDelayController()
        val d = c.update(1_000_000L, listOf(report(suggested = 160, loss = 3)))
        assertTrue(d.changed)
        assertEquals(180, d.delayMs)
    }

    @Test
    fun isolatedLoss_doesNotRaiseOrBlockSlowFall() {
        val c = AdaptiveDelayController(initialDelayMs = 200)
        val r = listOf(report(suggested = 150, loss = 1))
        // 孤立 1 帧丢包不抬 D，也不重置稳定计时
        assertFalse(c.update(0L, r).changed)
        assertFalse(c.update(5_000_000L, r).changed)
        val d = c.update(9_000_000L, r)
        assertTrue("孤立少量丢包不应阻断 9s 慢降", d.changed)
        assertEquals(180, c.delayMs)
    }

    @Test
    fun worstReceiverAggregation() {
        val c = AdaptiveDelayController()
        val d = c.update(
            1_000_000L,
            listOf(report(suggested = 155), report(suggested = 240), report(suggested = 160)),
        )
        assertTrue(d.changed)
        assertEquals(200, d.delayMs) // min(240, 160+40)
        // 最差接收端 late 触发 D+40
        val d2 = c.update(
            2_000_000L,
            listOf(report(suggested = 150), report(suggested = 150, late = 1)),
        )
        assertTrue(d2.changed)
        assertEquals(240, d2.delayMs)
    }

    @Test
    fun slowDecrease_requires9sStable_clampsAtMin150() {
        val c = AdaptiveDelayController()
        val low = listOf(report(suggested = 100))
        assertFalse(c.update(0L, low).changed)
        assertFalse(c.update(8_999_999L, low).changed)
        assertEquals(160, c.delayMs)
        val d = c.update(9_000_000L, low)
        assertTrue(d.changed)
        assertEquals(150, d.delayMs) // max(150, 160-20)
        assertEquals(2L, d.epoch)
        // 已到下限：连续回落进入 3s 间隔后也不再降低、不增 epoch
        val d2 = c.update(12_000_000L, low)
        assertFalse(d2.changed)
        assertEquals(150, c.delayMs)
        assertEquals(2L, c.epoch)
    }

    @Test
    fun hysteresis_noDecreaseWhenSuggestedAboveFloorThreshold() {
        // D=200 时阈值 = max(150, 200-60) = 150；suggested=151 不满足
        val c = AdaptiveDelayController(initialDelayMs = 200)
        val r = listOf(report(suggested = 151))
        assertFalse(c.update(0L, r).changed)
        assertFalse(c.update(9_000_000L, r).changed)
        assertEquals(200, c.delayMs)
        // suggested=150 刚好满足（<=）
        val r2 = listOf(report(suggested = 150))
        assertFalse(c.update(10_000_000L, r2).changed)
        val d = c.update(19_000_000L, r2)
        assertTrue(d.changed)
        assertEquals(180, d.delayMs)
    }

    @Test
    fun slowDecrease_reachesFloorWithRealReceiverStatsSuggestedRange() {
        // 真实 ReceiverStats 干净窗口输出 suggested=150；从 D=160 应在 9s 后降到 150
        val stats = ReceiverStats()
        stats.onAudioArrived(20)
        val w = stats.endWindow(160)
        assertEquals(150, w.suggestedDelayMs)
        val c = AdaptiveDelayController()
        val rep = listOf(ReceiverReport(w.suggestedDelayMs, w.lateFrames, w.underruns, w.lossFrames))
        assertFalse(c.update(0L, rep).changed)
        assertFalse(c.update(8_999_999L, rep).changed)
        val d = c.update(9_000_000L, rep)
        assertTrue(d.changed)
        assertEquals(150, d.delayMs)
    }

    @Test
    fun slowDecrease_firstStepAfter9s_thenEvery3s() {
        val c = AdaptiveDelayController(initialDelayMs = 200)
        val r = listOf(report(suggested = 150))
        assertFalse(c.update(0L, r).changed)
        assertTrue(c.update(9_000_000L, r).changed)
        assertEquals(180, c.delayMs)
        assertFalse(c.update(11_999_999L, r).changed)
        assertTrue(c.update(12_000_000L, r).changed)
        assertEquals(160, c.delayMs)
        assertTrue(c.update(15_000_000L, r).changed)
        assertEquals(150, c.delayMs)
    }

    @Test
    fun slowDecrease_3000To160_takesAbout432s() {
        val c = AdaptiveDelayController(initialDelayMs = 3000)
        val r = listOf(report(suggested = 150))
        var t = 0L
        assertFalse(c.update(t, r).changed) // 开始 9s 计时
        t = 9_000_000L
        assertTrue(c.update(t, r).changed)
        assertEquals(2980, c.delayMs)
        var steps = 1
        while (c.delayMs > 160) {
            t += 3_000_000L
            val d = c.update(t, r)
            assertTrue(d.changed)
            steps++
            assertTrue(steps <= 200)
        }
        assertEquals(160, c.delayMs)
        assertEquals(142, steps)
        // 首步 9s + 后续 141 步 * 3s = 432s
        assertEquals(432_000_000L, t)
    }

    @Test
    fun slowDecrease_dirtyReportResetsTo9sHold() {
        val c = AdaptiveDelayController(initialDelayMs = 200)
        val clean = listOf(report(suggested = 150))
        assertFalse(c.update(0L, clean).changed)
        assertTrue(c.update(9_000_000L, clean).changed) // 180，进入连续回落
        // 9s 降后 1s 出现一次非低报告（不会抬升 D，但会打断连续回落并重置 9s 门槛）
        assertFalse(
            c.update(
                10_000_000L,
                listOf(report(suggested = 150, late = 0, underruns = 0, loss = 0), report(suggested = 151)),
            ).changed,
        )
        assertFalse(c.update(15_000_000L, clean).changed)
        assertEquals(180, c.delayMs)
        // 若未重置回 9s，15s 起 3s 后（18s）就会再降；正确实现此时不应变化
        assertFalse(c.update(18_000_000L, clean).changed)
        assertEquals(180, c.delayMs)
        assertTrue(c.update(24_000_000L, clean).changed)
        assertEquals(160, c.delayMs)
    }

    @Test
    fun slowDecrease_emptyReportResetsTo9sHold() {
        val c = AdaptiveDelayController(initialDelayMs = 200)
        val clean = listOf(report(suggested = 150))
        assertFalse(c.update(0L, clean).changed)
        assertTrue(c.update(9_000_000L, clean).changed) // 180，进入连续回落
        // 空报告打断连续回落并重置 9s 门槛
        assertFalse(c.update(10_000_000L, emptyList()).changed)
        assertFalse(c.update(10_000_001L, clean).changed) // 重新开始 9s 计时
        assertFalse(c.update(19_000_000L, clean).changed) // 仅过 8.999999s
        assertEquals(180, c.delayMs)
        assertTrue(c.update(19_000_001L, clean).changed)
        assertEquals(160, c.delayMs)
    }

    @Test
    fun slowDecrease_resetClearsContinuingFall() {
        val c = AdaptiveDelayController(initialDelayMs = 200)
        val clean = listOf(report(suggested = 150))
        assertFalse(c.update(0L, clean).changed)
        assertTrue(c.update(9_000_000L, clean).changed) // 180，进入连续回落
        c.reset(initialDelayMs = 200)
        assertEquals(200, c.delayMs)
        assertEquals(1L, c.epoch)
        // reset 后首降重新要求 9s，而不是沿用 3s 续降门槛
        assertFalse(c.update(10_000_000L, clean).changed)
        assertFalse(c.update(18_999_999L, clean).changed)
        assertTrue(c.update(19_000_000L, clean).changed)
        assertEquals(180, c.delayMs)
    }

    @Test
    fun slowDecrease_fastRiseResetsContinuingFall() {
        val c = AdaptiveDelayController(initialDelayMs = 200)
        val clean = listOf(report(suggested = 150))
        assertFalse(c.update(0L, clean).changed)
        assertTrue(c.update(9_000_000L, clean).changed) // 180，进入连续回落
        // 快升打断连续回落
        val rise = c.update(10_000_000L, listOf(report(suggested = 300)))
        assertTrue(rise.changed)
        assertEquals(220, c.delayMs) // min(300, 180+40)
        // 快升后首降重新要求 9s（从 11s 起计时，到 20s），而不是 3s（14s）
        assertFalse(c.update(11_000_000L, clean).changed)
        assertFalse(c.update(14_000_000L, clean).changed)
        assertEquals(220, c.delayMs)
        assertTrue(c.update(20_000_000L, clean).changed)
        assertEquals(200, c.delayMs)
    }

    @Test
    fun hysteresis_notLowEnoughOrDirtyResetsStableTimer() {
        val c = AdaptiveDelayController()
        val low = listOf(report(suggested = 100))
        c.update(0L, low)
        // 被晚/欠载/丢包打断：会触发快升
        val d = c.update(5_000_000L, listOf(report(suggested = 150, late = 1)))
        assertTrue(d.changed)
        assertEquals(200, d.delayMs)
        // 新 D=200，需要 suggested <= 140 才算低；140 连续 9s 才降
        val low2 = listOf(report(suggested = 140))
        assertFalse(c.update(6_000_000L, low2).changed)
        assertFalse(c.update(14_999_999L, low2).changed)
        val d2 = c.update(15_000_000L, low2)
        assertTrue(d2.changed)
        assertEquals(180, d2.delayMs)
    }

    @Test
    fun stabilityReset_byEmptyReportsAndByNotLowReport() {
        val c = AdaptiveDelayController()
        val low = listOf(report(suggested = 100))
        c.update(0L, low)
        // 空报告重置稳定计时
        assertFalse(c.update(5_000_000L, emptyList()).changed)
        assertFalse(c.update(6_000_000L, low).changed)
        assertFalse(c.update(14_000_000L, low).changed) // 距 6s 仅 8s
        assertTrue(c.update(15_000_000L, low).changed)
        assertEquals(150, c.delayMs)

        // 中途 suggested 不够低 → 重置
        val c2 = AdaptiveDelayController()
        c2.update(0L, low)
        c2.update(4_000_000L, listOf(report(suggested = 151)))
        c2.update(5_000_000L, low)
        assertFalse(c2.update(13_000_000L, low).changed)
        assertTrue(c2.update(14_000_000L, low).changed)
        assertEquals(150, c2.delayMs)
    }

    @Test
    fun reportsEmpty_neverDecrease() {
        val c = AdaptiveDelayController()
        repeat(20) { i ->
            assertFalse(c.update(i * 1_000_000L, emptyList()).changed)
        }
        assertEquals(160, c.delayMs)
        assertEquals(1L, c.epoch)
    }

    @Test
    fun reset_restoresInitialState() {
        val c = AdaptiveDelayController()
        c.update(1_000_000L, listOf(report(suggested = 400)))
        assertEquals(200, c.delayMs)
        c.reset()
        assertEquals(160, c.delayMs)
        assertEquals(1L, c.epoch)
        // reset 后首次抬升不受旧 lastRise 影响
        assertTrue(c.update(1_000_000L, listOf(report(suggested = 400))).changed)
        assertEquals(200, c.delayMs)
    }
}
