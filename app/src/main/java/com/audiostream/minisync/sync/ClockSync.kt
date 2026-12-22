/**
 * 时钟同步：基于 NTP 式四时间戳样本估计源时钟与本地时钟的偏移（纯逻辑，可单测）。
 */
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
    /** 中位数滑动窗口的样本数上限（超出后淘汰最旧样本）。 */
    private val windowSize: Int = 7,
    /** 常规可接受的 RTT 上限（us）；超过则丢弃本次样本。 */
    private val maxRttUs: Long = MAX_RTT_US,
    /** 启动未就绪阶段放宽后的 RTT 上限（us）。 */
    private val relaxedMaxRttUs: Long = RELAXED_MAX_RTT_US,
) {
    /**
     * 单次时钟同步计算结果：原始偏移、往返时延与平滑后的偏移估计。
     */
    data class Sample(
        /** 本次样本的原始 offset（源 - 本地，us）。 */
        val offsetUs: Long,
        /** 本次往返 RTT（us）。 */
        val rttUs: Long,
        /** 平滑后的当前 offset 估计（us）。 */
        val smoothedOffsetUs: Long,
    )

    /** 滑动窗口内的 offset 样本（源 - 本地，us），与 rtts 同步增删；仅在 @Synchronized 内访问。 */
    private val offsets = ArrayDeque<Long>()
    /** 滑动窗口内的 RTT 样本（us），与 offsets 一一对应；仅在 @Synchronized 内访问。 */
    private val rtts = ArrayDeque<Long>()
    /** 当前平滑后的 offset 估计（us，源 - 本地）。 */
    private var currentOffsetUs = 0L
    /** 上一个有效样本对应的窗口 offset 中位数（us），用于异常跳变判定。 */
    private var lastMedianUs = 0L
    /** 是否已建立首个 offset 估计（首个有效样本直接取中位数）。 */
    private var hasEstimate = false
    /** 有效样本数是否达到 MIN_SAMPLES；就绪后才可用于调度并启用跳变拒绝。 */
    private var ready = false
    /** 因异常跳变被丢弃的样本累计数（统计用）。 */
    private var rejected = 0L
    /** 启动未就绪阶段连续因 RTT 超限被拒的次数，用于触发放宽阈值。 */
    private var rttRejects = 0

    /** 加入一次四时间戳样本（t1 本地发出、t2 源收到、t3 源回复、t4 本地收到）；不合格返回 null；@Synchronized 线程安全。 */
    @Synchronized
    fun addSample(t1: Long, t2: Long, t3: Long, t4: Long): Sample? {
        // RTT 扣除源端处理耗时 (t3 - t2)；为负说明时间戳异常，直接丢弃
        val rtt = (t4 - t1) - (t3 - t2)
        if (rtt < 0L) return null
        // 常规超限直接拒绝；仅启动未就绪且连续超限达到阈值时允许放宽到 relaxedMaxRttUs
        if (rtt > maxRttUs) {
            val canRelax = !ready && rttRejects >= RELAX_AFTER_REJECTS && rtt <= relaxedMaxRttUs
            if (!canRelax) {
                if (!ready) rttRejects++
                return null
            }
        }
        // 有效样本打断连续超限计数
        rttRejects = 0

        // offset = 源时钟 - 本地时钟（NTP 四时间戳公式）
        val offset = ((t2 - t1) + (t3 - t4)) / 2

        // 先在不修改窗口的前提下计算候选中位数（拒绝异常样本时不破坏窗口）
        val candidateWindow = ArrayList<Long>(offsets.size + 1)
        candidateWindow.addAll(offsets)
        candidateWindow.add(offset)
        while (candidateWindow.size > windowSize) candidateWindow.removeAt(0)
        val candidateMedian = median(candidateWindow)
        // 就绪后拒绝与当前估计及上一个中位数都大幅偏离的跳变样本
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

        // 日志限频：前 MIN_SAMPLES 个样本及之后每 4 个样本打印一次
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

    /** 当前窗口内的有效样本数。 */
    @Synchronized
    fun sampleCount(): Int = offsets.size

    /** 累计被异常跳变规则丢弃的样本数。 */
    @Synchronized
    fun rejectedCount(): Long = rejected

    /** 清空样本窗口与全部估计、统计状态，回到首次启动状态。 */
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

    /** 计算集合中位数（偶数个取中间两值均值）；空集合返回 0；调用方需保证线程安全。 */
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

    /** 时钟同步的阈值常量与日志标签。 */
    companion object {
        /** 日志标签。 */
        private const val TAG = "ClockSync"
        /** 可用于调度所需的最少有效样本数。 */
        const val MIN_SAMPLES = 2
        /** 常规可接受的最大 RTT（us）。 */
        const val MAX_RTT_US = 200_000L
        /** 启动粗同步阶段放宽后的 RTT 上限（us）。 */
        const val RELAXED_MAX_RTT_US = 1_000_000L
        /** 未就绪时连续 RTT 超限达到此次数后启用放宽上限。 */
        const val RELAX_AFTER_REJECTS = 2
        /** 异常跳变判定阈值（us）：与当前估计及上一个中位数的偏差均超过该值才拒绝。 */
        const val JUMP_REJECT_US = 150_000L
    }
}
