package com.audiostream.minisync.sync

import com.audiostream.minisync.core.AppLog

/**
 * NTP 风格时钟同步（纯逻辑）。
 *
 * 约定 offset = 源时钟 - 本地时钟。
 * PING 发出 t1；源收到 t2、回复 t3；本地收到 t4。
 *   RTT    = (t4 - t1) - (t3 - t2)
 *   offset = ((t2 - t1) + (t3 - t4)) / 2
 *
 * 只接受 0 <= RTT <= 200ms 的样本；若启动阶段连续 2 次因 RTT 超限被拒且尚未就绪，
 * 放宽到 1s 以内以完成粗同步。窗口 7 个样本取中位数，再与当前估计做一阶平滑
 * （新值权重 1/4）。首 2 个有效样本后可用于调度。
 * 异常跳变：新中位数与当前估计差 >150ms 且与上一样本中位数差 >150ms 时丢弃。
 */
class ClockSync(
    private val windowSize: Int = 7,
    private val maxRttUs: Long = MAX_RTT_US,
    private val relaxedMaxRttUs: Long = RELAXED_MAX_RTT_US,
) {
    data class Sample(
        /** 本次样本的原始 offset（源 - 本地，us）。 */
        val offsetUs: Long,
        /** 本次往返 RTT（us）。 */
        val rttUs: Long,
        /** 平滑后的当前 offset 估计（us）。 */
        val smoothedOffsetUs: Long,
    )

    private val offsets = ArrayDeque<Long>()
    private val rtts = ArrayDeque<Long>()
    private var currentOffsetUs = 0L
    private var lastMedianUs = 0L
    private var hasEstimate = false
    private var ready = false
    private var rejected = 0L
    private var rttRejects = 0

    @Synchronized
    fun addSample(t1: Long, t2: Long, t3: Long, t4: Long): Sample? {
        val rtt = (t4 - t1) - (t3 - t2)
        if (rtt < 0L) return null
        if (rtt > maxRttUs) {
            val canRelax = !ready && rttRejects >= RELAX_AFTER_REJECTS && rtt <= relaxedMaxRttUs
            if (!canRelax) {
                if (!ready) rttRejects++
                return null
            }
        }
        // 有效样本打断连续超限计数
        rttRejects = 0

        val offset = ((t2 - t1) + (t3 - t4)) / 2

        // 先在不修改窗口的前提下计算候选中位数（拒绝异常样本时不破坏窗口）
        val candidateWindow = ArrayList<Long>(offsets.size + 1)
        candidateWindow.addAll(offsets)
        candidateWindow.add(offset)
        while (candidateWindow.size > windowSize) candidateWindow.removeAt(0)
        val candidateMedian = median(candidateWindow)
        if (ready) {
            val jumpFromCurrent = kotlin.math.abs(candidateMedian - currentOffsetUs)
            val jumpFromLast = kotlin.math.abs(candidateMedian - lastMedianUs)
            if (jumpFromCurrent > JUMP_REJECT_US && jumpFromLast > JUMP_REJECT_US) {
                rejected++
                AppLog.w(TAG, "时钟样本跳变过大被丢弃：候选=${candidateMedian / 1000}ms 当前=${currentOffsetUs / 1000}ms")
                return null
            }
        }

        offsets.addLast(offset)
        rtts.addLast(rtt)
        while (offsets.size > windowSize) {
            offsets.removeFirst()
            rtts.removeFirst()
        }

        if (!hasEstimate) {
            currentOffsetUs = candidateMedian
            hasEstimate = true
        } else {
            // 一阶平滑：新中位数权重 1/4
            currentOffsetUs = (currentOffsetUs * 3 + candidateMedian) / 4
        }
        lastMedianUs = candidateMedian
        if (offsets.size >= MIN_SAMPLES) ready = true

        if (offsets.size == MIN_SAMPLES || offsets.size % 4 == 0) {
            AppLog.i(
                TAG,
                "时钟样本#${offsets.size} 中位偏移=${candidateMedian / 1000}ms RTT=${rtt / 1000}ms " +
                    "平滑=${currentOffsetUs / 1000}ms",
            )
        }
        return Sample(offsetUs = offset, rttUs = rtt, smoothedOffsetUs = currentOffsetUs)
    }

    /** 是否已有足够样本（>=2）可用于播放调度。 */
    @Synchronized
    fun isReady(): Boolean = ready

    /** 当前平滑后的偏移估计（源时钟 - 本地时钟，us）。 */
    @Synchronized
    fun offsetUs(): Long = currentOffsetUs

    /** 最近窗口内 RTT 中位数（us）。 */
    @Synchronized
    fun rttUs(): Long = median(rtts)

    @Synchronized
    fun sampleCount(): Int = offsets.size

    @Synchronized
    fun rejectedCount(): Long = rejected

    @Synchronized
    fun reset() {
        offsets.clear()
        rtts.clear()
        currentOffsetUs = 0L
        lastMedianUs = 0L
        hasEstimate = false
        ready = false
        rejected = 0L
        rttRejects = 0
    }

    private fun median(values: Collection<Long>): Long {
        if (values.isEmpty()) return 0L
        val sorted = values.sorted()
        val n = sorted.size
        return if (n % 2 == 1) {
            sorted[n / 2]
        } else {
            val a = sorted[n / 2 - 1]
            val b = sorted[n / 2]
            a + (b - a) / 2
        }
    }

    companion object {
        private const val TAG = "ClockSync"
        const val MIN_SAMPLES = 2
        const val MAX_RTT_US = 200_000L
        const val RELAXED_MAX_RTT_US = 1_000_000L
        const val RELAX_AFTER_REJECTS = 2
        const val JUMP_REJECT_US = 150_000L
    }
}
