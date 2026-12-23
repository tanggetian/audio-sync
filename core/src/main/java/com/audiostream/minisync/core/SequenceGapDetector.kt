package com.audiostream.minisync.core

/**
 * 音频帧序号缺口检测（纯逻辑）。
 * 只按高水位推进：乱序/重复到达的旧序号不会拉低高水位，也不会被误判为丢包。
 */
class SequenceGapDetector {
    /** 已观测到的最大音频序号（高水位）；-1 表示尚未收到任何帧。 */
    var lastSeq: Long = -1L
        private set

    /** 记录一个音频序号，返回本次新增的缺失帧数（0 表示无缺口、首帧或乱序/重复旧帧）。 */
    fun onSeq(seq: Long): Long {
        // 负序号视为无效输入，不推进高水位也不计失败
        if (seq < 0) return 0
        val prev = lastSeq
        // 首帧：仅建立高水位基准，不计丢包
        if (prev < 0) {
            lastSeq = seq
            return 0
        }
        // 重复或乱序到达的旧帧直接忽略：既不回退高水位，也不重复计缺口
        if (seq <= prev) return 0
        lastSeq = seq
        // 相邻序号差 1 表示连续；差值减 1 为缺失帧数，并用 MAX_GAP_FRAMES 截断异常跳变
        return (seq - prev - 1).coerceAtMost(MAX_GAP_FRAMES)
    }

    /** 重置高水位（会话重建或切换源端时调用）。 */
    fun reset() {
        lastSeq = -1L
    }

    companion object {
        /** 单次序号跳变最多按 200 帧（4s）计丢失，避免伪造大序号/长断流导致统计溢出。 */
        const val MAX_GAP_FRAMES = 200L
    }
}
