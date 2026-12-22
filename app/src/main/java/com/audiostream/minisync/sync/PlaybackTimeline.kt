/**
 * 播放时间轴：采集时间到本机理想播放/解码时刻的纯函数计算与迟到判定。
 */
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

    /** 计算帧在本机时钟轴上的理想播放时刻（us）：映射采集时刻并叠加目标延迟、扣除本机输出延迟。 */
    fun idealPlayUs(
        captureTsUs: Long,
        offsetUs: Long,
        delayUs: Long,
        sinkOutputLatencyUs: Long = 0L,
    ): Long = captureTsUs - offsetUs + delayUs - sinkOutputLatencyUs

    /** 计算提前解码触发时刻（理想播放时刻减去提前量）。 */
    fun decodeTriggerUs(
        idealPlayUs: Long,
        decodeLeadUs: Long = DECODE_LEAD_US,
    ): Long = idealPlayUs - decodeLeadUs

    /** 判断当前时刻是否已超过理想播放时刻加迟到容差（超时帧应丢弃不补播）。 */
    fun isLate(
        nowUs: Long,
        idealPlayUs: Long,
        maxLateUs: Long = MAX_LATE_US,
    ): Boolean = nowUs > idealPlayUs + maxLateUs
}
