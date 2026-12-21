package com.audiostream.minisync.sync

/**
 * 播放时间轴纯函数。
 *
 * 帧本地理想播放时刻 = (captureTsUs - offsetUs) + D - 输出延迟补偿。
 * 其中 offsetUs = 源时钟 - 本地时钟，因此 captureTsUs - offsetUs 是采集时刻在本机时钟轴上的映射。
 * 减去本机输出延迟，使设备在 captureTs + D 时刻真正出声（与源端本机接管同一时间轴）。
 */
object PlaybackTimeline {
    /** 提前解码量：在理想播放时刻前 30ms 取出并解码，把解码移出提交关键路径。 */
    const val DECODE_LEAD_US = 30_000L

    /** 迟到容差：超过理想播放时刻 80ms 的帧直接丢弃，不补播。 */
    const val MAX_LATE_US = 80_000L

    fun idealPlayUs(
        captureTsUs: Long,
        offsetUs: Long,
        delayUs: Long,
        sinkOutputLatencyUs: Long = 0L,
    ): Long = captureTsUs - offsetUs + delayUs - sinkOutputLatencyUs

    fun decodeTriggerUs(
        idealPlayUs: Long,
        decodeLeadUs: Long = DECODE_LEAD_US,
    ): Long = idealPlayUs - decodeLeadUs

    fun isLate(
        nowUs: Long,
        idealPlayUs: Long,
        maxLateUs: Long = MAX_LATE_US,
    ): Boolean = nowUs > idealPlayUs + maxLateUs
}
