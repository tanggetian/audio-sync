package com.audiostream.minisync.sync

/**
 * 有状态流式线性重采样器（按声道独立插值、跨帧保持相位连续）。
 *
 * rate > 1 → 输出更多采样（播放变慢）；rate < 1 → 输出更少（播放变快）；1.0 原样透传并重置相位。
 * 以“采样帧”(所有声道的一个采样点) 为单位处理，避免把立体声 L/R 交错序列当单声道插值。
 */
class StreamResampler(channels: Int) {
    private val ch = channels.coerceAtLeast(1)
    private var pos: Double = 0.0

    fun reset() {
        pos = 0.0
    }

    fun process(pcm: ByteArray, size: Int, rate: Float): ByteArray {
        val safeSize = size.coerceIn(0, pcm.size)
        val bytesPerFrame = 2 * ch
        val inFrames = safeSize / bytesPerFrame
        if (inFrames <= 0) return pcm.copyOf(safeSize)
        if (kotlin.math.abs(rate - 1.0f) < 1e-7f) {
            pos = 0.0
            return pcm.copyOf(safeSize)
        }
        val cur = ShortArray(inFrames * ch)
        for (i in cur.indices) {
            val b = i * 2
            val lo = pcm[b].toInt() and 0xFF
            val hi = pcm[b + 1].toInt() and 0xFF
            cur[i] = (if (hi and 0x80 != 0) ((hi shl 8) or lo) - 0x10000 else (hi shl 8) or lo).toShort()
        }
        val step = 1.0 / rate.toDouble()
        val maxOut = kotlin.math.ceil(inFrames * rate.toDouble()).toInt() + 2
        val out = ByteArray(maxOut * bytesPerFrame)
        var outFrames = 0
        var p = if (pos < inFrames) pos else 0.0
        while (p < inFrames && outFrames < maxOut) {
            val i0 = kotlin.math.floor(p).toInt().coerceIn(0, inFrames - 1)
            val i1 = (i0 + 1).coerceAtMost(inFrames - 1)
            val frac = (p - i0).toFloat()
            val base = outFrames * bytesPerFrame
            for (c in 0 until ch) {
                val a = cur[i0 * ch + c].toInt()
                val b = cur[i1 * ch + c].toInt()
                val v = (a + (b - a) * frac).toInt()
                out[base + c * 2] = (v and 0xFF).toByte()
                out[base + c * 2 + 1] = ((v shr 8) and 0xFF).toByte()
            }
            outFrames++
            p += step
        }
        pos = p - inFrames
        return out.copyOf(outFrames * bytesPerFrame)
    }
}
