package com.audiostream.minisync.sync

/**
 * 漂移校正速率计算 + 调度误差统计（纯逻辑）。
 *
 * StreamResampler 语义：rate > 1 输出更多采样帧（播放变慢），rate < 1 输出更少（播放变快）。
 * 误差 = contentLagUs - targetLagUs（正值 = 提交落后于理想时刻 → 需要加快 → rate < 1）。
 * 死区 30ms 内直接回到 rate=1.0；死区外线性映射到 ±0.1%，并做一阶低通（新值权重 0.25）。
 */
class PlaybackScheduler(
    private val deadZoneUs: Long = 30_000L,
    private val fullScaleUs: Long = 150_000L,
    private val maxRateAdjust: Float = 0.001f,
    private val smoothing: Float = 0.25f,
) {
    @Volatile
    var currentRate: Float = 1.0f
        private set

    @Volatile
    var lastErrorUs: Long = 0L
        private set

    private var smoothedBaseRate: Float = 1.0f
    @Volatile
    private var driftBias: Float = 0f
    private var accumulatedAbsErrorUs: Long = 0L
    private var errorCount: Long = 0L

    @Synchronized
    fun computeRate(contentLagUs: Long, targetLagUs: Long): Float {
        val error = contentLagUs - targetLagUs
        lastErrorUs = error
        if (kotlin.math.abs(error) <= deadZoneUs) {
            smoothedBaseRate = 1.0f
            currentRate = (1.0f + driftBias).coerceIn(1f - maxRateAdjust, 1f + maxRateAdjust)
            return currentRate
        }
        val beyond = kotlin.math.abs(error) - deadZoneUs
        val magnitude = ((deadZoneUs + beyond).toDouble() / fullScaleUs.coerceAtLeast(1L).toDouble())
            .coerceIn(0.0, 1.0)
        val sign = if (error > 0) 1.0 else -1.0
        val raw = (1.0 - sign * magnitude * maxRateAdjust).toFloat()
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

    fun onSubmitted(scheduleErrorUs: Long) {
        synchronized(this) {
            accumulatedAbsErrorUs += kotlin.math.abs(scheduleErrorUs)
            errorCount++
        }
    }

    fun averageAbsErrorUs(): Long = synchronized(this) {
        if (errorCount == 0L) 0L else accumulatedAbsErrorUs / errorCount
    }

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

    companion object {
        private const val DRIFT_STEP = 0.0002f
    }
}
