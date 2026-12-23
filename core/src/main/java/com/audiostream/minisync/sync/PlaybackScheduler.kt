/**
 * 播放调度：根据内容落后量计算重采样速率修正，并统计提交调度误差。
 */
package com.audiostream.minisync.sync

/**
 * 漂移校正速率计算 + 调度误差统计（纯逻辑）。
 *
 * StreamResampler 语义：rate > 1 输出更多采样帧（播放变慢），rate < 1 输出更少（播放变快）。
 * 误差 = contentLagUs - targetLagUs（正值 = 提交落后于理想时刻 → 需要加快 → rate < 1）。
 * 死区 30ms 内直接回到 rate=1.0；死区外线性映射到 ±0.1%，并做一阶低通（新值权重 0.25）。
 */
class PlaybackScheduler(
    /** 调度误差死区（us）：误差绝对值不超过该值时不进行时间校正。 */
    private val deadZoneUs: Long = 30_000L,
    /** 达到最大速率修正所需的误差满量程（us），用于线性映射。 */
    private val fullScaleUs: Long = 150_000L,
    /** 允许的最大速率修正幅度（相对基准 1.0 的比例）。 */
    private val maxRateAdjust: Float = 0.001f,
    /** 一阶低通平滑系数（新目标速率的权重）。 */
    private val smoothing: Float = 0.25f,
) {
    /** 当前输出给 StreamResampler 的速率修正（1.0 为原速）；@Volatile 便于音频线程无锁读取。 */
    @Volatile
    var currentRate: Float = 1.0f
        private set

    /** 最近一次 computeRate 的调度误差（contentLag - targetLag，us），诊断用。 */
    @Volatile
    var lastErrorUs: Long = 0L
        private set

    /** 平滑后的基础速率修正（不含 driftBias）；仅在同步锁内修改。 */
    private var smoothedBaseRate: Float = 1.0f
    /** 由欠载/积压事件累积的漂移偏置，补偿持续性缓冲偏差；@Volatile 便于读取。 */
    @Volatile
    private var driftBias: Float = 0f
    /** 已记录提交帧的调度误差绝对值累计（us），统计用；仅在同步锁内修改。 */
    private var accumulatedAbsErrorUs: Long = 0L
    /** 已统计的提交帧数。 */
    private var errorCount: Long = 0L

    /** 根据内容落后量计算漂移修正速率：死区内回原速（叠加 driftBias），死区外线性映射并低通平滑；@Synchronized 线程安全。 */
    @Synchronized
    fun computeRate(contentLagUs: Long, targetLagUs: Long): Float {
        // 误差 = 内容实际落后量 - 目标落后量；正值表示提交落后，需要加快播放
        val error = contentLagUs - targetLagUs
        lastErrorUs = error
        // 死区内认为无需时间校正，仅保留持续漂移偏置
        if (kotlin.math.abs(error) <= deadZoneUs) {
            smoothedBaseRate = 1.0f
            currentRate = (1.0f + driftBias).coerceIn(1f - maxRateAdjust, 1f + maxRateAdjust)
            return currentRate
        }
        // 超出死区的部分线性映射到 fullScaleUs 处理的满量程，并夹在 [0,1]
        val beyond = kotlin.math.abs(error) - deadZoneUs
        val magnitude = ((deadZoneUs + beyond).toDouble() / fullScaleUs.coerceAtLeast(1L).toDouble())
            .coerceIn(0.0, 1.0)
        val sign = if (error > 0) 1.0 else -1.0
        // 正值误差 → rate < 1（输出更少采样，播放加快）；负值误差 → rate > 1（播放放慢）
        val raw = (1.0 - sign * magnitude * maxRateAdjust).toFloat()
        // 一阶低通平滑目标速率，抑制单次误差抖动
        smoothedBaseRate = (smoothedBaseRate * (1f - smoothing) + raw * smoothing)
            .coerceIn(1f - maxRateAdjust, 1f + maxRateAdjust)
        currentRate = (smoothedBaseRate + driftBias).coerceIn(1f - maxRateAdjust, 1f + maxRateAdjust)
        return currentRate
    }

    /** 播放欠载：内容缓冲不足，略微放慢播放（rate 上调）以积累缓冲。 */
    @Synchronized
    fun reportSinkUnderrun() {
        driftBias = (driftBias + DRIFT_STEP).coerceAtMost(maxRateAdjust)
        currentRate = (smoothedBaseRate + driftBias).coerceIn(1f - maxRateAdjust, 1f + maxRateAdjust)
    }

    /** 播放队列积压：消费偏慢，略微加快播放（rate 下调）以释放队列。 */
    @Synchronized
    fun reportSinkBackpressure() {
        driftBias = (driftBias - DRIFT_STEP).coerceAtLeast(-maxRateAdjust)
        currentRate = (smoothedBaseRate + driftBias).coerceIn(1f - maxRateAdjust, 1f + maxRateAdjust)
    }

    /** 记录一次提交的调度误差绝对值，用于累计平均误差（synchronized(this) 保护累加）。 */
    fun onSubmitted(scheduleErrorUs: Long) {
        synchronized(this) {
            accumulatedAbsErrorUs += kotlin.math.abs(scheduleErrorUs)
            errorCount++
        }
    }

    /** 返回已提交帧的平均绝对调度误差（us）；无样本时返回 0。 */
    fun averageAbsErrorUs(): Long = synchronized(this) {
        if (errorCount == 0L) 0L else accumulatedAbsErrorUs / errorCount
    }

    /** 复位速率、漂移偏置与误差统计到初始状态。 */
    fun reset() {
        currentRate = 1.0f
        lastErrorUs = 0L
        synchronized(this) {
            smoothedBaseRate = 1.0f
            driftBias = 0f
            accumulatedAbsErrorUs = 0L
            errorCount = 0L
        }
    }

    /** 漂移偏置调整步长常量。 */
    companion object {
        /** 每次欠载/积压事件对 driftBias 的单步调整量（速率倍数）。 */
        private const val DRIFT_STEP = 0.0002f
    }
}
