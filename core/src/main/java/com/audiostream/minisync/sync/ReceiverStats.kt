package com.audiostream.minisync.sync

import com.audiostream.minisync.core.SequenceGapDetector

/**
 * 接收端统计（纯逻辑）：维护 1 秒窗口增量（用于上报 STATS）与累计值（用于 UI）。
 *
 * suggestedDelayMs = clamp(maxTransitMs + 90, MIN_DELAY_MS, MAX_DELAY_MS)
 *   若窗口 lateFrames>0 或 underruns>0 → max(suggested, 当前D + 40)
 *   否则若窗口 lossFrames >= LOSS_RISE_THRESHOLD_FRAMES（连续/成批丢包）→ max(suggested, 当前D + 20)
 *   最终 clamp 到 150..3000（与 AdaptiveDelayController 的上下限保持一致）。
 * 说明：孤立少量丢包（如组播正常零星丢帧）不能靠增大缓冲挽回，不应抬 D 导致延迟失控。
 */
class ReceiverStats(
    /** 建议延迟下限（ms），与发送端自适应延迟下限一致。 */
    private val minDelayMs: Int = MIN_DELAY_MS,
    /** 建议延迟上限（ms），与发送端自适应延迟上限一致（3000ms）。 */
    private val maxDelayMs: Int = MAX_DELAY_MS,
) {
    /** 一个统计窗口（1 秒）的结算结果，用于构造 STATS 包与 UI 展示。 */
    data class Window(
        val maxTransitMs: Int,
        val jitterMs: Int,
        val lateFrames: Int,
        val lossFrames: Int,
        val underruns: Int,
        val bufferedFrames: Int,
        val suggestedDelayMs: Int,
        /** 最近一次上报的 RTT（ms），窗口间保持（无新上报沿用旧值）。STATS v2 字段。 */
        val rttMs: Int = 0,
        /** 本窗口内收到的组播数据帧数。STATS v2 字段。 */
        val multicastRxFrames: Int = 0,
    )

    /** 会话累计计数（不随窗口结算清零，仅 reset 清零）。 */
    data class Cumulative(
        val lossFrames: Long,
        val lateFrames: Long,
        val underruns: Long,
    )

    /** 按音频 seq 高水位估算丢包的检测器。 */
    private val gapDetector = SequenceGapDetector()

    private var winMaxTransitMs = 0
    private var winMinTransitMs = Int.MAX_VALUE
    private var winHasTransit = false
    private var winLate = 0
    private var winLoss = 0
    private var winUnderruns = 0
    private var winMulticastFrames = 0
    private var bufferedFrames = 0
    /** 最近一次上报的 RTT（ms）；窗口结算不清零，仅 reset 清零。 */
    private var lastRttMs = 0

    private var cumLoss = 0L
    private var cumLate = 0L
    private var cumUnderruns = 0L

    /** 记录音频 seq，按高水位检测缺口；返回新增缺失帧数并计入窗口/累计。 */
    @Synchronized
    fun onAudioSeq(seq: Long): Int {
        val gap = gapDetector.onSeq(seq)
        if (gap <= 0L) return 0
        val g = gap.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        winLoss = saturatingAdd(winLoss, g)
        cumLoss = saturatingAdd(cumLoss, gap)
        return g
    }

    /** 记录一帧到达时的传输时延（毫秒，到达本地时刻 - 采集本地等价时刻）。 */
    @Synchronized
    fun onAudioArrived(transitMs: Long) {
        val t = transitMs.coerceIn(0L, 0xFFFFL).toInt()
        winHasTransit = true
        if (t > winMaxTransitMs) winMaxTransitMs = t
        if (t < winMinTransitMs) winMinTransitMs = t
    }

    /** 记录迟到/播放溢出丢弃的帧数。 */
    @Synchronized
    fun onLateFrames(count: Int) {
        if (count <= 0) return
        winLate = saturatingAdd(winLate, count)
        cumLate = saturatingAdd(cumLate, count.toLong())
    }

    /** 记录欠载次数。 */
    @Synchronized
    fun onUnderruns(count: Int = 1) {
        if (count <= 0) return
        winUnderruns = saturatingAdd(winUnderruns, count)
        cumUnderruns = saturatingAdd(cumUnderruns, count.toLong())
    }

    /** 记录发送 STATS 时的缓冲帧数。 */
    @Synchronized
    fun setBufferedFrames(n: Int) {
        bufferedFrames = n.coerceAtLeast(0)
    }

    /** 记录最近一次 RTT（ms），按 u16 范围 0..0xFFFF 裁剪；窗口结算时携带该值上报。 */
    @Synchronized
    fun setRttMs(ms: Int) {
        lastRttMs = ms.coerceIn(0, 0xFFFF)
    }

    /** 记录当前窗口收到的组播数据帧数（非正数忽略，累加饱和到 Int.MAX_VALUE；编码 STATS 时再按 u16 裁剪）。 */
    @Synchronized
    fun onMulticastFrames(count: Int = 1) {
        if (count <= 0) return
        winMulticastFrames = saturatingAdd(winMulticastFrames, count)
    }

    /**
     * 结算当前 1 秒窗口并重置窗口增量（累计值保留）。
     * @param currentDelayMs 当前会话延迟 D（ms）
     * @param sinkLatencyMs 本机播放输出端总延迟（ms，0 表示未知或低延迟设备）。
     *   旧机（如 Android 5.1）音频输出通路延迟可能超过 100ms，必须计入建议延迟下限
     *   （D ≥ 输出延迟 + 最大传输耗时 + 解码提前量 30ms + 调度余量 10ms），
     *   否则发送端会把 D 降到低于旧机物理输出延迟，导致本机始终慢于其他接收端。
     */
    @Synchronized
    fun endWindow(currentDelayMs: Int, sinkLatencyMs: Int = 0): Window {
        val maxTransit = if (winHasTransit) winMaxTransitMs else 0
        val jitter = if (winHasTransit) (winMaxTransitMs - winMinTransitMs).coerceAtLeast(0) else 0
        var suggested = (maxTransit + 90).coerceIn(minDelayMs, maxDelayMs)
        // 高输出延迟设备下限：maxTransit + 输出延迟 + 40ms（30ms 提前解码 + 10ms 调度余量）；
        // 输出延迟 ≤ 50ms 时 maxTransit+90 已覆盖，保持原项目行为不变。
        if (sinkLatencyMs > 0) {
            val sink = sinkLatencyMs.coerceAtMost(MAX_SINK_LATENCY_MS)
            val withSink = maxTransit + sink + SINK_MARGIN_MS
            if (withSink > suggested) suggested = withSink
        }
        if (winLate > 0 || winUnderruns > 0) {
            suggested = maxOf(suggested, currentDelayMs + 40)
        } else if (winLoss >= LOSS_RISE_THRESHOLD_FRAMES) {
            suggested = maxOf(suggested, currentDelayMs + 20)
        }
        suggested = suggested.coerceIn(minDelayMs, maxDelayMs)
        val window = Window(
            maxTransitMs = maxTransit,
            jitterMs = jitter,
            lateFrames = winLate,
            lossFrames = winLoss,
            underruns = winUnderruns,
            bufferedFrames = bufferedFrames,
            suggestedDelayMs = suggested,
            rttMs = lastRttMs,
            multicastRxFrames = winMulticastFrames,
        )
        winMaxTransitMs = 0
        winMinTransitMs = Int.MAX_VALUE
        winHasTransit = false
        winLate = 0
        winLoss = 0
        winUnderruns = 0
        // 组播接收帧数为窗口增量，结算后清零；RTT 为最近上报值，跨窗口保持
        winMulticastFrames = 0
        return window
    }

    /**
     * 延迟 D 变更后开启新的评估窗口：清空本窗口迟到/丢帧/欠载计数，避免旧 D 下的窗口事件
     * 导致下一次 STATS 在新 D 上再次抬升。累计值与传输时延保留，持续丢包会在后续窗口重新计入。
     * 注意：不清组播窗口计数（延迟 D 变更不影响组播健康判断，避免误报组播失败）。
     */
    @Synchronized
    fun resetWindowCounters() {
        winLate = 0
        winLoss = 0
        winUnderruns = 0
    }

    /** 读取会话累计计数。 */
    @Synchronized
    fun cumulative(): Cumulative = Cumulative(cumLoss, cumLate, cumUnderruns)

    /** 重置全部窗口/累计状态与丢包检测器（新会话/重连时调用）。 */
    @Synchronized
    fun reset() {
        gapDetector.reset()
        winMaxTransitMs = 0
        winMinTransitMs = Int.MAX_VALUE
        winHasTransit = false
        winLate = 0
        winLoss = 0
        winUnderruns = 0
        winMulticastFrames = 0
        bufferedFrames = 0
        lastRttMs = 0
        cumLoss = 0
        cumLate = 0
        cumUnderruns = 0
    }

    private fun saturatingAdd(a: Int, b: Int): Int =
        if (b > Int.MAX_VALUE - a) Int.MAX_VALUE else a + b

    private fun saturatingAdd(a: Long, b: Long): Long =
        if (b > Long.MAX_VALUE - a) Long.MAX_VALUE else a + b

    /** 建议延迟上下限与成批丢包阈值（与发送端自适应延迟控制器保持一致）。 */
    companion object {
        /** 延迟下限（ms）。 */
        const val MIN_DELAY_MS = 150
        /** 延迟上限（ms）。 */
        const val MAX_DELAY_MS = 3000
        /** 单窗口丢包达到该帧数才建议抬升延迟，避免孤立少量丢包把延迟越抬越高。 */
        const val LOSS_RISE_THRESHOLD_FRAMES = 3
        /** 计入建议延迟下限的最大输出延迟（ms），与输出延迟补偿上限保持一致。 */
        const val MAX_SINK_LATENCY_MS = 500
        /** 高输出延迟设备下限中除输出延迟与传输耗时外的余量（ms）：30ms 解码提前量 + 10ms 调度余量。 */
        const val SINK_MARGIN_MS = 40
    }
}
