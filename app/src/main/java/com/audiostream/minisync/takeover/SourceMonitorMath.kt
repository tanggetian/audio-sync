/**
 * 源端「接管本机发声」的纯逻辑：状态枚举与能量/时序/音量换算计算。
 * 不依赖 Android API，可直接在 JVM 单测中引用。
 */
package com.audiostream.minisync.takeover

/**
 * 源端「接管本机发声」的状态（纯逻辑，可在 JVM 单测中引用）。
 */
enum class LocalMonitorStatus(val displayName: String) {
    /** 接管功能未启用或已停止。 */
    DISABLED("已关闭"),
    /** 已启用，正在等待系统音频中出现媒体声。 */
    WAITING("等待媒体声…"),
    /** 已静音媒体流，正在验证静音后采集是否仍可用。 */
    VERIFYING("正在接管…"),
    /** 接管生效：本机通过闹钟流按同一时间轴延迟播放。 */
    ACTIVE("已接管：本机发声已延后对齐"),
    /** 静音后采集被系统切断，已回滚并恢复本机音量。 */
    CAPTURE_SILENCED("无法接管，已恢复本机音量"),
    /** 闹钟音量为 0 或不可听，无法承载本机延迟播放。 */
    ALARM_SILENT("闹钟音量为 0，无法本机播放"),
    /** 媒体流无法被静音（原本已静音或音量固定）。 */
    CANNOT_MUTE("无法接管，已恢复本机音量"),
    /** 当前采集来源不支持接管（非系统音频采集）。 */
    UNAVAILABLE("仅系统音频采集时可用"),
    /** 本地延迟播放器初始化/启动失败，已恢复本机音量。 */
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

    /**
     * 待播延迟帧上限：覆盖最大会话延迟 3000ms（150 帧 @20ms/帧）并留约 1 秒余量，共 200 帧
     * （每帧 3840 字节 PCM，极端情况下约 768KB）；避免 D 较大时延迟副本在等待提交期间被提前挤出导致本机无声。
     */
    const val MAX_PENDING_FRAMES = 200

    /** 计算 16bit 小端 PCM 的均方根（幅度，0..32767）。 */
    fun pcmRms(data: ByteArray, size: Int): Int {
        val n = size.coerceAtMost(data.size)
        var sum = 0L
        var count = 0
        var i = 0
        while (i + 1 < n) {
            val lo = data[i].toInt() and 0xFF
            val hi = data[i + 1].toInt()
            // 按 16bit 小端拼接有符号样本（高字节进行符号扩展）
            val sample = (hi shl 8) or lo
            sum += sample.toLong() * sample.toLong()
            count++
            i += 2
        }
        if (count == 0) return 0
        return kotlin.math.sqrt(sum.toDouble() / count).toInt()
    }

    /** 帧 RMS 是否达到触发接管的起始信号阈值。 */
    fun isStartSignal(rms: Int): Boolean = rms >= START_SIGNAL_RMS

    /** 帧 RMS 是否不低于非静音阈值（静音后仍判定有声）。 */
    fun isNonSilent(rms: Int): Boolean = rms >= SILENCE_RMS

    /** 源端延迟副本提交时刻：captureTs + D - 输出延迟。 */
    fun submitDueUs(captureTsUs: Long, scheduleDelayUs: Long, outputLatencyUs: Long): Long =
        captureTsUs + scheduleDelayUs - outputLatencyUs

    /** 当前时刻是否已超过应播时刻并超出迟到容限。 */
    fun isLate(nowUs: Long, dueUs: Long, maxLateUs: Long = MAX_LOCAL_LATE_US): Boolean =
        nowUs > dueUs + maxLateUs

    /** 将输出延迟补偿夹取到合法毫秒范围。 */
    fun clampOutputLatencyMs(ms: Int): Int = ms.coerceIn(0, MAX_OUTPUT_LATENCY_COMP_MS)

    /** 把媒体流音量档位变化换算为闹钟流音量档位变化（至少 1 档）。 */
    fun alarmVolumeDeltaForMediaChange(prevMedia: Int, newMedia: Int, mediaMax: Int, alarmMax: Int): Int {
        val delta = newMedia - prevMedia
        if (delta == 0) return 0
        val mMax = mediaMax.coerceAtLeast(1)
        val aMax = alarmMax.coerceAtLeast(1)
        // 按媒体/闹钟最大档位比例向上取整换算步数，至少 1 档
        val steps = ((kotlin.math.abs(delta) * aMax + mMax - 1) / mMax).coerceAtLeast(1)
        return if (delta > 0) steps else -steps
    }
}
