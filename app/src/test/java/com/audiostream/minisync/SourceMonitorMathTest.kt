package com.audiostream.minisync

import com.audiostream.minisync.sync.AdaptiveDelayController
import com.audiostream.minisync.takeover.LocalMonitorStatus
import com.audiostream.minisync.takeover.SourceMonitorMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 本机发声接管音量数学测试：媒体与闹钟音量档位换算。 */
class SourceMonitorMathTest {

    @Test
    fun pcmRms_silenceIsZero() {
        val silent = ByteArray(3840)
        assertEquals(0, SourceMonitorMath.pcmRms(silent, silent.size))
        assertFalse(SourceMonitorMath.isStartSignal(SourceMonitorMath.pcmRms(silent, silent.size)))
        assertFalse(SourceMonitorMath.isNonSilent(SourceMonitorMath.pcmRms(silent, silent.size)))
    }

    @Test
    fun pcmRms_knownAmplitude() {
        val samples = 1000
        val pcm = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val v = if (i % 2 == 0) 1000 else -1000
            pcm[i * 2] = (v and 0xFF).toByte()
            pcm[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        val rms = SourceMonitorMath.pcmRms(pcm, pcm.size)
        assertEquals(1000, rms)
        assertTrue(SourceMonitorMath.isStartSignal(rms))
        assertTrue(SourceMonitorMath.isNonSilent(rms))
    }

    @Test
    fun pcmRms_fullScaleSquare() {
        val pcm = ByteArray(4)
        pcm[0] = 0xFF.toByte(); pcm[1] = 0x7F
        pcm[2] = 0x00.toByte(); pcm[3] = 0x80.toByte()
        val rms = SourceMonitorMath.pcmRms(pcm, pcm.size)
        assertTrue("满幅方波 RMS 应接近 32767，实际 $rms", rms in 32766..32767)
    }

    @Test
    fun pcmRms_rmsBoundaries() {
        // 奇数长度与越界 size 保护：不崩溃，按完整样本计算
        val pcm = ByteArray(3) { 0 }
        assertEquals(0, SourceMonitorMath.pcmRms(pcm, 3))
        assertEquals(0, SourceMonitorMath.pcmRms(pcm, 99))
        // 阈值边界
        assertTrue(SourceMonitorMath.isStartSignal(SourceMonitorMath.START_SIGNAL_RMS))
        assertFalse(SourceMonitorMath.isStartSignal(SourceMonitorMath.START_SIGNAL_RMS - 1))
        assertTrue(SourceMonitorMath.isNonSilent(SourceMonitorMath.SILENCE_RMS))
        assertFalse(SourceMonitorMath.isNonSilent(SourceMonitorMath.SILENCE_RMS - 1))
    }

    @Test
    fun submitDue_matchesReceiverTimeline() {
        val captureTsUs = 5_000_000L
        val scheduleDelayUs = 160_000L
        val outputLatencyUs = 30_000L
        val due = SourceMonitorMath.submitDueUs(captureTsUs, scheduleDelayUs, outputLatencyUs)
        assertEquals(captureTsUs + 130_000L, due)
        // 与接收端 PlaybackTimeline 同一口径
        val receiverIdeal = com.audiostream.minisync.sync.PlaybackTimeline.idealPlayUs(
            captureTsUs, 0L, scheduleDelayUs, outputLatencyUs,
        )
        assertEquals(receiverIdeal, due)
    }

    @Test
    fun pendingFrames_coversMaxDelayWithMargin() {
        val framesForMaxDelay = AdaptiveDelayController.MAX_DELAY_MS / 20
        assertEquals(150, framesForMaxDelay)
        // 需覆盖 3000ms 最大延迟（150 帧）并留出余量，防止待播帧未到期即被挤出导致本机无声
        assertTrue(
            "MAX_PENDING_FRAMES=${SourceMonitorMath.MAX_PENDING_FRAMES} 不足以覆盖最大延迟",
            SourceMonitorMath.MAX_PENDING_FRAMES >= framesForMaxDelay + 30,
        )
        assertEquals(200, SourceMonitorMath.MAX_PENDING_FRAMES)
    }

    @Test
    fun lateDetection_usesConfiguredBound() {
        val due = 1_000_000L
        assertFalse(SourceMonitorMath.isLate(due, due))
        assertFalse(SourceMonitorMath.isLate(due + 30_000L, due))
        assertTrue(SourceMonitorMath.isLate(due + SourceMonitorMath.MAX_LOCAL_LATE_US + 1L, due))
        assertTrue(SourceMonitorMath.isLate(due + 200_000L, due, maxLateUs = 100_000L))
    }

    @Test
    fun outputLatencyClamp() {
        assertEquals(0, SourceMonitorMath.clampOutputLatencyMs(-10))
        assertEquals(25, SourceMonitorMath.clampOutputLatencyMs(25))
        assertEquals(60, SourceMonitorMath.clampOutputLatencyMs(120))
    }

    @Test
    fun statusLabelsAreNonEmpty() {
        for (s in LocalMonitorStatus.entries) {
            assertTrue(s.displayName.isNotBlank())
        }
    }

    @Test
    fun alarmVolumeDelta_forMediaChange() {
        assertEquals(0, SourceMonitorMath.alarmVolumeDeltaForMediaChange(8, 8, 15, 7))
        assertEquals(1, SourceMonitorMath.alarmVolumeDeltaForMediaChange(8, 9, 15, 7))
        assertEquals(-1, SourceMonitorMath.alarmVolumeDeltaForMediaChange(8, 7, 15, 7))
        assertEquals(2, SourceMonitorMath.alarmVolumeDeltaForMediaChange(5, 8, 15, 7))
        assertEquals(-2, SourceMonitorMath.alarmVolumeDeltaForMediaChange(8, 5, 15, 7))
        assertEquals(1, SourceMonitorMath.alarmVolumeDeltaForMediaChange(0, 1, 100, 7))
        assertEquals(-1, SourceMonitorMath.alarmVolumeDeltaForMediaChange(1, 0, 100, 7))
        assertEquals(7, SourceMonitorMath.alarmVolumeDeltaForMediaChange(0, 15, 15, 7))
        assertEquals(-7, SourceMonitorMath.alarmVolumeDeltaForMediaChange(15, 0, 15, 7))
    }
}
