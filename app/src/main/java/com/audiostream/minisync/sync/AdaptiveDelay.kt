package com.audiostream.minisync.sync

/**
 * 会话级自适应延迟控制器（源端决策，纯逻辑）。
 *
 * - 初值 160ms，范围 150..3000ms（MAX_DELAY_MS 可覆盖抖动/拥塞较大的弱网场景）；
 * - 快升：needed > D 且距上次抬升 ≥1s → newD = min(MAX_DELAY_MS, min(needed, D+40))，epoch+1；
 *   其中仅当单窗口聚合丢包数 ≥ [LOSS_RISE_THRESHOLD_FRAMES] 才按丢包抬升，孤立少量丢包不抬 D 也不阻断慢降；
 * - 慢降（两段式）：所有接收端 suggested ≤ D-60 且无迟到/欠载/丢包，首次连续 9s 后
 *   max(150, D-20)；其后连续保持干净时每 3s 再降 20ms；被脏/空/低报告或抬升打断后重新要求 9s；
 * - 每次变化 epoch 严格递增，接收端忽略更小 epoch。
 */
class AdaptiveDelayController(
    initialDelayMs: Int = INITIAL_DELAY_MS,
    initialEpoch: Long = 1L,
) {
    /** 单个接收端上报的自适应延迟报告（来自 STATS）。 */
    data class ReceiverReport(
        /** 接收端建议的延迟（ms），通常由 maxTransit + 90 与事件抬升算出。 */
        val suggestedDelayMs: Int,
        /** 本窗口迟到帧数。 */
        val lateFrames: Int,
        /** 本窗口欠载次数。 */
        val underruns: Int,
        /** 本窗口丢包帧数。 */
        val lossFrames: Int,
    )

    /** 一次 update 的决策结果。 */
    data class Decision(
        /** 本次调用是否真正改变了延迟 D（需要向各接收端发送 SET_DELAY）。 */
        val changed: Boolean,
        /** 决策后的延迟 D（ms）。 */
        val delayMs: Int,
        /** 决策后的延迟版本号。 */
        val epoch: Long,
    )

    /** 当前会话级延迟 D（ms），取值范围 MIN_DELAY_MS..MAX_DELAY_MS。 */
    var delayMs: Int = initialDelayMs.coerceIn(MIN_DELAY_MS, MAX_DELAY_MS)
        private set

    /** 延迟版本号，每次 D 变更严格递增。 */
    var epoch: Long = initialEpoch
        private set

    /** 上次抬升时间（用于限制每秒最多抬升一次）。 */
    private var lastRiseUs: Long = Long.MIN_VALUE / 2

    /** 本次“稳定且低报告”连续计时的起点；-1 表示未计时。 */
    private var stableSinceUs: Long = -1L

    /** 是否处于连续慢降阶段：首步 9s 后为 true，后续按 3s 门槛续降；被打断/重置后清零。 */
    private var continuingFall: Boolean = false

    /** 当前延迟换算为微秒（供播放时间轴使用）。 */
    fun delayUs(): Long = delayMs * 1000L

    /**
     * 聚合所有活跃接收端报告并更新 D。
     * 新报告为空、有新报告缺失或有接收端拥挤/异常时都会重置慢降稳定计时。
     */
    @Synchronized
    fun update(nowUs: Long, reports: List<ReceiverReport>): Decision {
        if (reports.isEmpty()) {
            // 没有活跃接收端/报告不完整：不改变 D，重置稳定计时与连续慢降状态
            stableSinceUs = -1L
            continuingFall = false
            return Decision(false, delayMs, epoch)
        }

        var maxSuggested = 0
        var anyLateOrUnderrun = false
        var totalLoss = 0
        for (r in reports) {
            if (r.suggestedDelayMs > maxSuggested) maxSuggested = r.suggestedDelayMs
            if (r.lateFrames > 0 || r.underruns > 0) anyLateOrUnderrun = true
            totalLoss += r.lossFrames.coerceAtLeast(0)
        }
        // 孤立少量丢包（如组播正常零星丢帧）不抬 D：增大缓冲无法挽回已丢帧，只会让延迟不断爬升
        val lossBurst = totalLoss >= LOSS_RISE_THRESHOLD_FRAMES

        var needed = maxSuggested
        if (anyLateOrUnderrun) {
            needed = maxOf(needed, delayMs + RISE_STEP_MS)
        } else if (lossBurst) {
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
                    // 快升由脏/高报告触发，打断连续慢降
                    continuingFall = false
                    return Decision(true, delayMs, epoch)
                }
            }
            // 被每秒一次抬升限流：保持当前 D，且不允许慢降
            stableSinceUs = -1L
            continuingFall = false
            return Decision(false, delayMs, epoch)
        }

        // 阈值不低于下限 150，保证 D 较小时（160..209）慢降仍可触发。
        val allLow = reports.all { it.suggestedDelayMs <= maxOf(MIN_DELAY_MS, delayMs - SLOW_MARGIN_MS) }
        // 只有迟到/欠载或成批丢包才算脏窗口；孤立少量丢包不阻断慢降（否则组播零星丢帧会让 D 永不回落）
        val allClean = reports.all { it.lateFrames <= 0 && it.underruns <= 0 } && !lossBurst
        if (allLow && allClean) {
            if (stableSinceUs < 0) stableSinceUs = nowUs
            // 首步/重置后需连续干净 9s；已进入连续慢降后每 3s 可再降一步
            val holdUs = if (continuingFall) SLOW_HOLD_CONTINUE_US else SLOW_HOLD_US
            if (nowUs - stableSinceUs >= holdUs) {
                val newDelay = maxOf(MIN_DELAY_MS, delayMs - FALL_STEP_MS)
                if (newDelay != delayMs) {
                    delayMs = newDelay
                    epoch++
                    stableSinceUs = nowUs
                    continuingFall = true
                    return Decision(true, delayMs, epoch)
                }
                // 已到下限：本轮无法再降，重新按 9s 门槛计时
                stableSinceUs = nowUs
                continuingFall = false
            }
            return Decision(false, delayMs, epoch)
        }

        // 脏/低报告打断稳定计时与连续慢降，下次慢降重新要求 9s
        stableSinceUs = -1L
        continuingFall = false
        return Decision(false, delayMs, epoch)
    }

    /** 重置到初始延迟与版本号（新会话/源端重启时调用）。 */
    @Synchronized
    fun reset(initialDelayMs: Int = INITIAL_DELAY_MS, initialEpoch: Long = 1L) {
        delayMs = initialDelayMs.coerceIn(MIN_DELAY_MS, MAX_DELAY_MS)
        epoch = initialEpoch
        lastRiseUs = Long.MIN_VALUE / 2
        stableSinceUs = -1L
        continuingFall = false
    }

    companion object {
        /** 延迟下限（ms）。 */
        const val MIN_DELAY_MS = 150

        /** 初始延迟（ms）。 */
        const val INITIAL_DELAY_MS = 160

        /** 延迟上限（ms）：3000ms，允许高抖动/多接收端/弱网场景主动拉高延迟换取连续性。 */
        const val MAX_DELAY_MS = 3000

        /** 快升步进（ms/次，每秒最多一次）。 */
        const val RISE_STEP_MS = 40

        /** 慢降步进（ms/次；首步需 9s，之后连续干净时每 3s 一次）。 */
        const val FALL_STEP_MS = 20

        /** 仅丢包（无迟到/欠载）时的抬升步进（ms）。 */
        const val LOSS_TRIGGER_MS = 20

        /** 单窗口聚合丢包达到该帧数才视为丢包异常（抬 D / 阻断慢降），避免孤立零星丢包导致延迟失控。 */
        const val LOSS_RISE_THRESHOLD_FRAMES = 3

        /** 慢降首次（或被打断/重置后）要求的连续稳定时长（us）。 */
        const val SLOW_HOLD_US = 9_000_000L

        /** 已进入连续慢降后，后续每一步要求的间隔（us）。 */
        const val SLOW_HOLD_CONTINUE_US = 3_000_000L

        /** 两次快升之间的最小间隔（us）。 */
        const val RISE_INTERVAL_US = 1_000_000L

        /** 慢降判定余量：suggested 需不超过 max(下限, D - 该值)。 */
        const val SLOW_MARGIN_MS = 60
    }
}
