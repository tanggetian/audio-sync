package com.audiostream.minisync.playback

/** PCM 5ms 丢包隐蔽：用最近有效帧逐级衰减复制（×1/4、×1/16，之后静音），最多 8 帧。 */
object PcmConceal {
    /** 单次连续丢包最多隐蔽的帧数（5ms × 8 = 40ms），超出部分直接静音。 */
    const val MAX_CONCEAL_FRAMES = 8

    /**
     * 生成一个隐蔽帧：按 16bit 小端对 [lastFrame] 逐样本缩放。
     * - gapIndex 1 → ×1/4（算术右移 2 位）；
     * - gapIndex 2 → ×1/16（算术右移 4 位）；
     * - gapIndex 3..[MAX_CONCEAL_FRAMES] 或越界 → 全静音；
     * - 输入不足 [frameBytes] 或长度为奇数时，缺失/半个样本补 0。
     */
    fun conceal(lastFrame: ByteArray, frameBytes: Int, gapIndex: Int): ByteArray {
        val out = ByteArray(frameBytes.coerceAtLeast(0))
        if (gapIndex !in 1..MAX_CONCEAL_FRAMES) return out
        if (gapIndex >= 3) return out
        val shift = if (gapIndex == 1) 2 else 4
        val n = minOf(frameBytes, lastFrame.size) and 1.inv()
        var i = 0
        while (i < n) {
            val v = ((lastFrame[i].toInt() and 0xFF) or (lastFrame[i + 1].toInt() shl 8)).toShort().toInt()
            // 算术右移实现衰减（负数向负无穷取整），与单元测试断言语义一致
            val scaled = v shr shift
            out[i] = (scaled and 0xFF).toByte()
            out[i + 1] = ((scaled shr 8) and 0xFF).toByte()
            i += 2
        }
        return out
    }
}
