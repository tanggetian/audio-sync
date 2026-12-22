/**
 * 流式重采样：按速率修正因子对交错 PCM 做线性插值，支持跨帧相位连续。
 */
package com.audiostream.minisync.sync

/**
 * 有状态流式线性重采样器（按声道独立插值、跨帧保持相位连续）。
 *
 * rate > 1 → 输出更多采样（播放变慢）；rate < 1 → 输出更少（播放变快）；1.0 原样透传并重置相位。
 * 以“采样帧”(所有声道的一个采样点) 为单位处理，避免把立体声 L/R 交错序列当单声道插值。
 */
class StreamResampler(channels: Int) {
    /** 声道数（至少 1），每个采样帧占 2*ch 字节（16bit 小端）。 */
    private val ch = channels.coerceAtLeast(1)
    /** 跨帧保留的读取相位（以输入采样帧为单位，相对本帧起点）；仅由 process/reset 读写，非线程安全。 */
    private var pos: Double = 0.0

    /** 重置插值相位到 0（流重启或速率切回原速时使用）。 */
    fun reset() {
        pos = 0.0
    }

    /** 处理一帧 PCM 并按 rate 线性插值重采样；返回新分配的 PCM 字节数组；非线程安全，请由单一线程调用。 */
    fun process(pcm: ByteArray, size: Int, rate: Float): ByteArray {
        val safeSize = size.coerceIn(0, pcm.size)
        val bytesPerFrame = 2 * ch
        val inFrames = safeSize / bytesPerFrame
        // 不足一个完整采样帧时直接返回拷贝
        if (inFrames <= 0) return pcm.copyOf(safeSize)
        // 1.0 附近原样透传并重置相位，避免无意义重采样
        if (kotlin.math.abs(rate - 1.0f) < 1e-7f) {
            pos = 0.0
            return pcm.copyOf(safeSize)
        }
        // 解包 16bit 小端 PCM 为 Short 数组（按声道交错存放）
        val cur = ShortArray(inFrames * ch)
        for (i in cur.indices) {
            val b = i * 2
            val lo = pcm[b].toInt() and 0xFF
            val hi = pcm[b + 1].toInt() and 0xFF
            cur[i] = (if (hi and 0x80 != 0) ((hi shl 8) or lo) - 0x10000 else (hi shl 8) or lo).toShort()
        }
        // 每个输出帧在输入轴上推进的步长：rate>1 步长<1，输出更多采样（播放变慢）
        val step = 1.0 / rate.toDouble()
        // 预留上限，吸收浮点边界误差，防止输出越界
        val maxOut = kotlin.math.ceil(inFrames * rate.toDouble()).toInt() + 2
        val out = ByteArray(maxOut * bytesPerFrame)
        var outFrames = 0
        var p = if (pos < inFrames) pos else 0.0
        while (p < inFrames && outFrames < maxOut) {
            val i0 = kotlin.math.floor(p).toInt().coerceIn(0, inFrames - 1)
            val i1 = (i0 + 1).coerceAtMost(inFrames - 1)
            val frac = (p - i0).toFloat()
            val base = outFrames * bytesPerFrame
            // 按声道分别线性插值：a + (b - a) * frac，并写回 16bit 小端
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
        // 保存相对下一帧起点的相位（减去本帧已覆盖的采样帧数）
        pos = p - inFrames
        // 裁剪掉未使用的尾部空间
        return out.copyOf(outFrames * bytesPerFrame)
    }
}
