package com.audiostream.minisync

import com.audiostream.minisync.sync.AdaptiveDelayController
import com.audiostream.minisync.sync.ReceiverStats
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 延迟常量一致性测试。
 *
 * 接收端统计（:core 的 ReceiverStats）不能直接依赖源端模块（:app 的 AdaptiveDelayController），
 * 因此两边各自写死了一份上下限常量；此测试保证两份常量始终一致，
 * 否则接收端上报的建议延迟会与源端的可调区间错位。
 */
class AdaptiveDelayConstantsTest {

    @Test
    fun receiverStatsBounds_matchSourceAdaptiveDelayBounds() {
        assertEquals(
            "接收端建议延迟下限必须与源端一致",
            AdaptiveDelayController.MIN_DELAY_MS,
            ReceiverStats.MIN_DELAY_MS,
        )
        assertEquals(
            "接收端建议延迟上限必须与源端一致",
            AdaptiveDelayController.MAX_DELAY_MS,
            ReceiverStats.MAX_DELAY_MS,
        )
        assertEquals(
            "成批丢包阈值必须与源端一致",
            AdaptiveDelayController.LOSS_RISE_THRESHOLD_FRAMES,
            ReceiverStats.LOSS_RISE_THRESHOLD_FRAMES,
        )
    }
}
