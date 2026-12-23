package com.audiostream.minisync

import com.audiostream.minisync.sync.PlaybackTimeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 播放时间轴测试：理想播放时刻、解码触发时刻与迟到判定。 */
class PlaybackTimelineTest {

    @Test
    fun idealPlayUsesSourceMinusOffsetPlusDelayMinusSinkLatency() {
        val v = PlaybackTimeline.idealPlayUs(
            captureTsUs = 5_000_000L,
            offsetUs = 2_000_000L,
            delayUs = 160_000L,
            sinkOutputLatencyUs = 30_000L,
        )
        assertEquals(3_130_000L, v)
        // 默认 sink 延迟 0
        assertEquals(3_160_000L, PlaybackTimeline.idealPlayUs(5_000_000L, 2_000_000L, 160_000L))
        // 增大 D → 理想时刻后移
        assertEquals(3_290_000L, PlaybackTimeline.idealPlayUs(5_000_000L, 2_000_000L, 290_000L))
    }

    @Test
    fun negativeOffsetShiftsLater() {
        // 本地时钟比源快 500ms → offset=-500ms → 本地时刻 = capture + 500ms + D
        assertEquals(5_660_000L, PlaybackTimeline.idealPlayUs(5_000_000L, -500_000L, 160_000L))
    }

    @Test
    fun decodeTriggerIs30msEarlier() {
        val ideal = 2_000_000L
        assertEquals(1_970_000L, PlaybackTimeline.decodeTriggerUs(ideal))
        assertEquals(1_990_000L, PlaybackTimeline.decodeTriggerUs(ideal, 10_000L))
    }

    @Test
    fun lateToleranceBoundaryIs80ms() {
        val ideal = 2_000_000L
        assertFalse(PlaybackTimeline.isLate(ideal, ideal))
        assertFalse(PlaybackTimeline.isLate(ideal - 100_000L, ideal))
        assertFalse(PlaybackTimeline.isLate(ideal + 80_000L, ideal))
        assertTrue(PlaybackTimeline.isLate(ideal + 80_001L, ideal))
        assertTrue(PlaybackTimeline.isLate(ideal + 200_000L, ideal, maxLateUs = 100_000L))
    }
}
