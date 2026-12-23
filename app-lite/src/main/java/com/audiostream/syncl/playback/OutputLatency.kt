package com.audiostream.syncl.playback

/**
 * 接收端输出延迟测量与补偿策略（纯逻辑，便于 JVM 单测）。
 *
 * 语义与 AudioManager 的 OUTPUT_LATENCY 属性一致：表示系统/硬件输出路径的基础延迟（afLatency）。
 * Android 5.1 旧机的该属性可能缺失/为 0，导致旧版接收端完全没有输出延迟补偿而明显慢于其他设备；
 * 旧机音频通路的真实延迟还可能超过原项目 60ms 的补偿上限，因此上限放宽到 500ms。
 * API 28 以下会用隐藏的 AudioManager.getOutputLatency(streamType) 获取同语义的基础延迟，
 * 必要时再用隐藏 AudioTrack.getLatency() 减去缓冲时长作为兜底。
 */
internal object OutputLatencyPolicy {
    /** 输出延迟补偿上限（ms）：覆盖旧机较大音频通路延迟，同时防止异常 ROM 返回离谱值。 */
    const val MAX_MS = 500

    /** 旧版系统反射隐藏 AudioManager / AudioTrack 延迟接口的最高 API（API 28+ 有隐藏 API 限制）。 */
    const val LEGACY_REFLECTION_MAX_SDK = 27

    /** 将任意延迟估计夹取到合理范围（非法/负值按 0 处理）。 */
    fun clampMs(ms: Int): Int = ms.coerceIn(0, MAX_MS)

    /**
     * 基础延迟不可得且隐藏 AudioTrack 接口也不可用时的最后兜底：
     * 系统输出延迟属性 + AudioTrack 缓冲时长（向上取整到 ms）。
     * @param propertyMs 系统输出延迟属性值（0 表示未知）
     * @param bufferFrames AudioTrack 缓冲采样帧数（每声道采样帧）
     * @param sampleRate 输出采样率（Hz）
     */
    fun legacyFallbackMs(propertyMs: Int, bufferFrames: Int, sampleRate: Int): Int {
        if (propertyMs <= 0 && bufferFrames <= 0) return 0
        val bufferMs = if (bufferFrames > 0 && sampleRate > 0) {
            (bufferFrames.toLong() * 1000L + sampleRate - 1) / sampleRate
        } else {
            0L
        }
        return clampMs(propertyMs.coerceAtLeast(0) + bufferMs.toInt())
    }

    /** 由缓冲字节数换算采样帧数（16bit 立体声：每采样帧 2*channels 字节）。 */
    fun bufferFramesFromBytes(bufferSizeBytes: Int, channelCount: Int): Int {
        val bytesPerFrame = 2 * channelCount.coerceAtLeast(1)
        return if (bufferSizeBytes > 0) bufferSizeBytes / bytesPerFrame else 0
    }
}
