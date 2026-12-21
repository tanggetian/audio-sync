package com.audiostream.minisync.takeover

/**
 * 源端「接管本机发声」的状态（纯逻辑，可在 JVM 单测中引用）。
 */
enum class LocalMonitorStatus(val displayName: String) {
    DISABLED("已关闭"),
    WAITING("等待媒体声…"),
    VERIFYING("正在接管…"),
    ACTIVE("已接管：本机发声已延后对齐"),
    CAPTURE_SILENCED("无法接管，已恢复本机音量"),
    ALARM_SILENT("闹钟音量为 0，无法本机播放"),
    CANNOT_MUTE("无法接管，已恢复本机音量"),
    UNAVAILABLE("仅系统音频采集时可用"),
    FAILED("本地延迟播放失败，已恢复本机音量"),
}

/**
 * 源端接管本机发声的纯计算：
 * - PCM 能量（RMS）判断媒体是否在播放、静音后采集是否仍有声；
 * - 延迟副本的提交时刻：captureTs + D - 输出延迟，与接收端同一时间轴。
 */
object SourceMonitorMath {
    /** 触发接管的帧 RMS 阈值（16bit PCM，约 -54 dBFS）。 */
    const val START_SIGNAL_RMS = 60

    /** 判定「非静音」的 RMS 阈值。 */
    const val SILENCE_RMS = 20

    /** 连续多少帧有声才触发接管（60ms，避免单次点击误触发）。 */
    const val TRIGGER_CONSECUTIVE_FRAMES = 3

    /** 静音后等待多少微秒再开始验证采集是否仍可用（过滤静音前残留帧）。 */
    const val VERIFY_GUARD_US = 80_000L

    /** 静音后连续多少帧非静音才判定接管生效。 */
    const val VERIFY_SIGNAL_FRAMES = 3

    /** 静音后连续多少帧静音才判定采集被切断（约 240ms）。 */
    const val VERIFY_SILENT_FRAMES = 12

    /** 验证总超时：超时仍无信号也按采集被切断处理，恢复原音量。 */
    const val VERIFY_TIMEOUT_US = 800_000L

    /** 延迟副本超过播放时刻这么多微秒就丢弃，避免播放过时内容。 */
    const val MAX_LOCAL_LATE_US = 60_000L

    /** 输出延迟补偿上限（毫秒）。 */
    const val MAX_OUTPUT_LATENCY_COMP_MS = 60

    /** 检查用户是否在外部调节音量（解除静音）的间隔（微秒）。 */
    const val UNMUTE_CHECK_INTERVAL_US = 30_000L

    /** 待播延迟帧上限：按 500ms 最大延迟 + 余量预留 32 帧（约 640ms）。 */
    const val MAX_PENDING_FRAMES = 32

    /** 计算 16bit 小端 PCM 的均方根（幅度，0..32767）。 */
    fun pcmRms(data: ByteArray, size: Int): Int {
        val n = size.coerceAtMost(data.size)
        var sum = 0L
        var count = 0
        var i = 0
        while (i + 1 < n) {
            val lo = data[i].toInt() and 0xFF
            val hi = data[i + 1].toInt()
            val sample = (hi shl 8) or lo
            sum += sample.toLong() * sample.toLong()
            count++
            i += 2
        }
        if (count == 0) return 0
        return kotlin.math.sqrt(sum.toDouble() / count).toInt()
    }

    fun isStartSignal(rms: Int): Boolean = rms >= START_SIGNAL_RMS

    fun isNonSilent(rms: Int): Boolean = rms >= SILENCE_RMS

    /** 源端延迟副本提交时刻：captureTs + D - 输出延迟。 */
    fun submitDueUs(captureTsUs: Long, scheduleDelayUs: Long, outputLatencyUs: Long): Long =
        captureTsUs + scheduleDelayUs - outputLatencyUs

    fun isLate(nowUs: Long, dueUs: Long, maxLateUs: Long = MAX_LOCAL_LATE_US): Boolean =
        nowUs > dueUs + maxLateUs

    fun clampOutputLatencyMs(ms: Int): Int = ms.coerceIn(0, MAX_OUTPUT_LATENCY_COMP_MS)

    /** 把媒体流音量档位变化换算为闹钟流音量档位变化（至少 1 档）。 */
    fun alarmVolumeDeltaForMediaChange(prevMedia: Int, newMedia: Int, mediaMax: Int, alarmMax: Int): Int {
        val delta = newMedia - prevMedia
        if (delta == 0) return 0
        val mMax = mediaMax.coerceAtLeast(1)
        val aMax = alarmMax.coerceAtLeast(1)
        val steps = ((kotlin.math.abs(delta) * aMax + mMax - 1) / mMax).coerceAtLeast(1)
        return if (delta > 0) steps else -steps
    }
}
