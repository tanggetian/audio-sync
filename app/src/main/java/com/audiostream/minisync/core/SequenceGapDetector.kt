package com.audiostream.minisync.core

/**
 * 音频帧序号缺口检测（纯逻辑）。
 * 只按高水位推进：乱序/重复到达的旧序号不会拉低高水位，也不会被误判为丢包。
 */
class SequenceGapDetector {
    var lastSeq: Long = -1L
        private set

    /** 记录一个音频序号，返回本次新增的缺失帧数（0 表示无缺口、首帧或乱序/重复旧帧）。 */
    fun onSeq(seq: Long): Long {
        if (seq < 0) return 0
        val prev = lastSeq
        if (prev < 0) {
            lastSeq = seq
            return 0
        }
        if (seq <= prev) return 0
        lastSeq = seq
        return (seq - prev - 1).coerceAtMost(MAX_GAP_FRAMES)
    }

    fun reset() {
        lastSeq = -1L
    }

    companion object {
        /** 单次序号跳变最多按 200 帧（4s）计丢失，避免伪造大序号/长断流导致统计溢出。 */
        const val MAX_GAP_FRAMES = 200L
    }
}
