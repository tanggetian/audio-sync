package com.audiostream.minisync

import com.audiostream.minisync.sync.ReceiverStats
import org.junit.Assert.assertEquals
import org.junit.Test

/** 接收端统计测试：窗口/累计计数、丢包缺口封顶与建议延迟计算。 */
class ReceiverStatsTest {

    @Test
    fun suggestedDelay_baseFormula_clamped() {
        val s = ReceiverStats()
        s.onAudioArrived(80)
        val w = s.endWindow(currentDelayMs = 160)
        assertEquals(80, w.maxTransitMs)
        assertEquals(0, w.jitterMs)
        assertEquals(170, w.suggestedDelayMs)

        s.onAudioArrived(10)
        assertEquals(150, s.endWindow(160).suggestedDelayMs)

        s.onAudioArrived(500)
        assertEquals(590, s.endWindow(160).suggestedDelayMs)

        // maxTransit 很大时建议延迟封顶 3000ms
        s.onAudioArrived(5000)
        assertEquals(3000, s.endWindow(160).suggestedDelayMs)

        // 无到达样本
        val none = s.endWindow(160)
        assertEquals(0, none.maxTransitMs)
        assertEquals(0, none.jitterMs)
        assertEquals(150, none.suggestedDelayMs)
    }

    @Test
    fun jitter_isMaxDeviationFromWindowMin() {
        val s = ReceiverStats()
        s.onAudioArrived(20)
        s.onAudioArrived(80)
        s.onAudioArrived(50)
        val w = s.endWindow(160)
        assertEquals(80, w.maxTransitMs)
        assertEquals(60, w.jitterMs)
        assertEquals(170, w.suggestedDelayMs)
    }

    @Test
    fun lateOrUnderrun_bumpsSuggestedAtLeast40ms() {
        val s = ReceiverStats()
        s.onAudioArrived(80)
        s.onLateFrames(1)
        s.setBufferedFrames(5)
        val w = s.endWindow(currentDelayMs = 200)
        assertEquals(1, w.lateFrames)
        assertEquals(5, w.bufferedFrames)
        assertEquals(240, w.suggestedDelayMs) // max(170, 200+40)

        val s2 = ReceiverStats()
        s2.onAudioArrived(80)
        s2.onUnderruns(2)
        val w2 = s2.endWindow(currentDelayMs = 300)
        assertEquals(2, w2.underruns)
        assertEquals(340, w2.suggestedDelayMs)

        // 抬升后仍不超过上限 3000ms
        val s3 = ReceiverStats()
        s3.onAudioArrived(80)
        s3.onLateFrames(1)
        assertEquals(520, s3.endWindow(currentDelayMs = 480).suggestedDelayMs)
        val s4 = ReceiverStats()
        s4.onAudioArrived(80)
        s4.onLateFrames(1)
        assertEquals(3000, s4.endWindow(currentDelayMs = 2980).suggestedDelayMs)
    }

    @Test
    fun lossOnly_bumpsSuggestedAtLeast20ms() {
        // 孤立少量丢包（低于阈值）不抬 D：避免组播正常零星丢帧把延迟推高
        val iso = ReceiverStats()
        iso.onAudioArrived(80)
        iso.onAudioSeq(0)
        iso.onAudioSeq(3) // 缺 2 帧（< 阈值 3）
        val wIso = iso.endWindow(currentDelayMs = 160)
        assertEquals(2, wIso.lossFrames)
        assertEquals(170, wIso.suggestedDelayMs) // 仅由 maxTransit+90 决定

        val s = ReceiverStats()
        s.onAudioArrived(80)
        s.onAudioSeq(0)
        s.onAudioSeq(1)
        s.onAudioSeq(5) // 缺 2,3,4 共 3 帧（达到阈值）
        val w = s.endWindow(currentDelayMs = 160)
        assertEquals(3, w.lossFrames)
        assertEquals(180, w.suggestedDelayMs) // max(170, 160+20)

        // loss 优先级低于 late/underrun
        val s2 = ReceiverStats()
        s2.onAudioSeq(0)
        s2.onAudioSeq(5)
        s2.onLateFrames(1)
        val w2 = s2.endWindow(currentDelayMs = 200)
        assertEquals(4, w2.lossFrames)
        assertEquals(1, w2.lateFrames)
        assertEquals(240, w2.suggestedDelayMs)
    }

    @Test
    fun lossDetection_highWaterMark_ignoresOutOfOrderAndDuplicates() {
        val s = ReceiverStats()
        assertEquals(0, s.onAudioSeq(0))
        assertEquals(1, s.onAudioSeq(2)) // 缺 1
        assertEquals(0, s.onAudioSeq(1)) // 乱序旧帧不倒退
        assertEquals(0, s.onAudioSeq(2)) // 重复
        assertEquals(2, s.onAudioSeq(5)) // 缺 3,4
        assertEquals(0, s.onAudioSeq(6)) // 连续帧
        val w = s.endWindow(160)
        assertEquals(3, w.lossFrames) // 1 + 2
        assertEquals(3L, s.cumulative().lossFrames)
    }

    @Test
    fun windowResetsButCumulativePersists() {
        val s = ReceiverStats()
        s.onAudioArrived(100)
        s.onLateFrames(2)
        s.onUnderruns(1)
        s.onAudioSeq(0)
        s.onAudioSeq(3)
        s.setBufferedFrames(8)
        val w1 = s.endWindow(160)
        assertEquals(2, w1.lateFrames)
        assertEquals(1, w1.underruns)
        assertEquals(2, w1.lossFrames)
        assertEquals(8, w1.bufferedFrames)

        // 第二个窗口无任何事件
        val w2 = s.endWindow(160)
        assertEquals(0, w2.maxTransitMs)
        assertEquals(0, w2.jitterMs)
        assertEquals(0, w2.lateFrames)
        assertEquals(0, w2.underruns)
        assertEquals(0, w2.lossFrames)
        assertEquals(150, w2.suggestedDelayMs)

        val cum = s.cumulative()
        assertEquals(2L, cum.lateFrames)
        assertEquals(1L, cum.underruns)
        assertEquals(2L, cum.lossFrames)
    }

    @Test
    fun negativeTransitClampsToZero() {
        val s = ReceiverStats()
        s.onAudioArrived(-50)
        val w = s.endWindow(160)
        assertEquals(0, w.maxTransitMs)
        assertEquals(0, w.jitterMs)
        assertEquals(150, w.suggestedDelayMs)
    }

    @Test
    fun reset_clearsEverything() {
        val s = ReceiverStats()
        s.onAudioArrived(200)
        s.onLateFrames(1)
        s.onUnderruns(1)
        s.onAudioSeq(0)
        s.onAudioSeq(5)
        s.setBufferedFrames(3)
        s.endWindow(160)
        s.reset()
        val cum = s.cumulative()
        assertEquals(0L, cum.lateFrames)
        assertEquals(0L, cum.underruns)
        assertEquals(0L, cum.lossFrames)
        // seq 高水位也重置：新会话 seq=0 正常
        assertEquals(0, s.onAudioSeq(0))
        val w = s.endWindow(160)
        assertEquals(0, w.lossFrames)
        assertEquals(0, w.lateFrames)
        assertEquals(0, w.underruns)
    }

    @Test
    fun gapCap_boundsSingleHugeJumpAndDoesNotOverflow() {
        val s = ReceiverStats()
        assertEquals(0, s.onAudioSeq(0))
        assertEquals(200, s.onAudioSeq(Int.MAX_VALUE.toLong() + 1000L))
        val w = s.endWindow(160)
        assertEquals(200, w.lossFrames)
        assertEquals(200L, s.cumulative().lossFrames)
        // 再次大跳变仍按封顶 200 计入，不会溢出为负
        assertEquals(200, s.onAudioSeq(Int.MAX_VALUE.toLong() + 5000L))
        assertEquals(400L, s.cumulative().lossFrames)
    }

    @Test
    fun resetWindowCounters_clearsLateLossUnderrunsKeepsTransitAndCumulative() {
        val s = ReceiverStats()
        s.onAudioArrived(80)
        s.onAudioSeq(0)
        s.onAudioSeq(5) // 缺 4 帧
        s.onLateFrames(2)
        s.onUnderruns(1)
        s.setBufferedFrames(6)
        s.resetWindowCounters()
        val w = s.endWindow(160)
        assertEquals(0, w.lateFrames)
        assertEquals(0, w.lossFrames)
        assertEquals(0, w.underruns)
        assertEquals(80, w.maxTransitMs)
        assertEquals(6, w.bufferedFrames)
        assertEquals(170, w.suggestedDelayMs) // 仅由 maxTransit 决定，不再被已清空事件抬高
        val cum = s.cumulative()
        assertEquals(2L, cum.lateFrames)
        assertEquals(1L, cum.underruns)
        assertEquals(4L, cum.lossFrames)
    }

    @Test
    fun v2Fields_rttAndMulticastFrames_areReportedAndWindowReset() {
        val s = ReceiverStats()
        s.setRttMs(42)
        s.onMulticastFrames(3)
        s.onMulticastFrames(2)
        val w1 = s.endWindow(160)
        assertEquals(42, w1.rttMs)
        assertEquals(5, w1.multicastRxFrames)

        // 下一窗口无组播帧，rtt 保持最近一次上报值
        val w2 = s.endWindow(160)
        assertEquals(42, w2.rttMs)
        assertEquals(0, w2.multicastRxFrames)

        // resetWindowCounters 不清组播计数（D 变更不误判组播失败）
        s.onMulticastFrames(4)
        s.resetWindowCounters()
        assertEquals(4, s.endWindow(160).multicastRxFrames)

        // 饱和与 reset
        s.onMulticastFrames(Int.MAX_VALUE)
        s.onMulticastFrames(10)
        assertEquals(Int.MAX_VALUE, s.endWindow(160).multicastRxFrames)
        s.reset()
        val w3 = s.endWindow(160)
        assertEquals(0, w3.rttMs)
        assertEquals(0, w3.multicastRxFrames)
    }

    @Test
    fun highSinkLatency_raisesSuggestedDelayFloor() {
        // 旧机（Android 5.1）音频输出通路延迟高时，建议延迟下限必须包含输出延迟，
        // 否则发送端会把共享延迟 D 降到低于本机物理输出延迟，导致本机始终慢于其他接收端。
        val s = ReceiverStats()
        s.onAudioArrived(10)
        // 输出延迟 40ms 时仍走原公式 maxTransit+90，保持旧设备/现代设备原行为
        assertEquals(150, s.endWindow(currentDelayMs = 160, sinkLatencyMs = 40).suggestedDelayMs)
        // 旧机输出延迟 200ms：建议 D ≥ 10 + 200 + 40 = 250
        s.onAudioArrived(10)
        assertEquals(250, s.endWindow(currentDelayMs = 160, sinkLatencyMs = 200).suggestedDelayMs)
        // 高传输耗时与高输出延迟叠加
        s.onAudioArrived(100)
        assertEquals(340, s.endWindow(currentDelayMs = 160, sinkLatencyMs = 200).suggestedDelayMs)
        // 异常大的输出延迟按 500ms 封顶
        s.onAudioArrived(10)
        assertEquals(550, s.endWindow(currentDelayMs = 160, sinkLatencyMs = 5000).suggestedDelayMs)
        // 与 late/underrun 的 D+40 规则同时存在时取较大值
        val s2 = ReceiverStats()
        s2.onAudioArrived(10)
        s2.onLateFrames(1)
        assertEquals(280, s2.endWindow(currentDelayMs = 240, sinkLatencyMs = 200).suggestedDelayMs)
    }
}
