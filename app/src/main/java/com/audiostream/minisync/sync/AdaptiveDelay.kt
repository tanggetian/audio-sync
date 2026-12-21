package com.audiostream.minisync.sync

/**
 * 会话级自适应延迟控制器（源端决策，纯逻辑）。
 *
 * - 初值 160ms，范围 150..500ms；
 * - 快升：needed > D 且距上次抬升 ≥1s → newD = min(500, min(needed, D+40))，epoch+1；
 * - 慢降：所有接收端 suggested ≤ D-60 且无迟到/欠载/丢包连续 9s → max(150, D-20)，epoch+1；
 * - 每次变化 epoch 严格递增，接收端忽略更小 epoch。
 */
class AdaptiveDelayController(
    initialDelayMs: Int = INITIAL_DELAY_MS,
    initialEpoch: Long = 1L,
) {
    data class ReceiverReport(
        val suggestedDelayMs: Int,
        val lateFrames: Int,
        val underruns: Int,
        val lossFrames: Int,
    )

    data class Decision(
        val changed: Boolean,
        val delayMs: Int,
        val epoch: Long,
    )

    var delayMs: Int = initialDelayMs.coerceIn(MIN_DELAY_MS, MAX_DELAY_MS)
        private set

    var epoch: Long = initialEpoch
        private set

    private var lastRiseUs: Long = Long.MIN_VALUE / 2
    private var stableSinceUs: Long = -1L

    fun delayUs(): Long = delayMs * 1000L

    @Synchronized
    fun update(nowUs: Long, reports: List<ReceiverReport>): Decision {
        if (reports.isEmpty()) {
            // 没有活跃接收端/报告不完整：不改变 D，重置稳定计时
            stableSinceUs = -1L
            return Decision(false, delayMs, epoch)
        }

        var maxSuggested = 0
        var anyLateOrUnderrun = false
        var anyLoss = false
        for (r in reports) {
            if (r.suggestedDelayMs > maxSuggested) maxSuggested = r.suggestedDelayMs
            if (r.lateFrames > 0 || r.underruns > 0) anyLateOrUnderrun = true
            if (r.lossFrames > 0) anyLoss = true
        }

        var needed = maxSuggested
        if (anyLateOrUnderrun) {
            needed = maxOf(needed, delayMs + RISE_STEP_MS)
        } else if (anyLoss) {
            needed = maxOf(needed, delayMs + LOSS_TRIGGER_MS)
        }

        if (needed > delayMs) {
            if (nowUs - lastRiseUs >= RISE_INTERVAL_US) {
                val newDelay = minOf(MAX_DELAY_MS, minOf(needed, delayMs + RISE_STEP_MS))
                if (newDelay > delayMs) {
                    delayMs = newDelay
                    epoch++
                    lastRiseUs = nowUs
                    stableSinceUs = -1L
                    return Decision(true, delayMs, epoch)
                }
            }
            // 被每秒一次抬升限流：保持当前 D，且不允许慢降
            stableSinceUs = -1L
            return Decision(false, delayMs, epoch)
        }

        // 阈值不低于下限 150，保证 D 较小时（160..209）慢降仍可触发。
        val allLow = reports.all { it.suggestedDelayMs <= maxOf(MIN_DELAY_MS, delayMs - SLOW_MARGIN_MS) }
        val allClean = reports.all { it.lateFrames <= 0 && it.underruns <= 0 && it.lossFrames <= 0 }
        if (allLow && allClean) {
            if (stableSinceUs < 0) stableSinceUs = nowUs
            if (nowUs - stableSinceUs >= SLOW_HOLD_US) {
                val newDelay = maxOf(MIN_DELAY_MS, delayMs - FALL_STEP_MS)
                if (newDelay != delayMs) {
                    delayMs = newDelay
                    epoch++
                    stableSinceUs = nowUs
                    return Decision(true, delayMs, epoch)
                }
                stableSinceUs = nowUs
            }
            return Decision(false, delayMs, epoch)
        }

        stableSinceUs = -1L
        return Decision(false, delayMs, epoch)
    }

    @Synchronized
    fun reset(initialDelayMs: Int = INITIAL_DELAY_MS, initialEpoch: Long = 1L) {
        delayMs = initialDelayMs.coerceIn(MIN_DELAY_MS, MAX_DELAY_MS)
        epoch = initialEpoch
        lastRiseUs = Long.MIN_VALUE / 2
        stableSinceUs = -1L
    }

    companion object {
        const val MIN_DELAY_MS = 150
        const val INITIAL_DELAY_MS = 160
        const val MAX_DELAY_MS = 500
        const val RISE_STEP_MS = 40
        const val FALL_STEP_MS = 20
        const val LOSS_TRIGGER_MS = 20
        const val SLOW_HOLD_US = 9_000_000L
        const val RISE_INTERVAL_US = 1_000_000L
        const val SLOW_MARGIN_MS = 60
    }
}
