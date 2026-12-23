package com.audiostream.minisync.codec

/**
 * IMA ADPCM 解码器（4:1，48kHz 立体声 16bit → 384kbps 兜底编码）。
 * 每帧带 3 字节状态头（predictor LE16 + index u8），丢帧/重连/中途加入后可独立重同步；
 * 纯 Kotlin 无 Android 依赖，可在 JVM 单测覆盖。
 * 主端发送端（AdpcmEncoder）与轻量接收端共用本实现，步长表与重建公式为唯一来源。
 */
class AdpcmDecoder(private val sampleRate: Int = 48_000) {
    /** 重置解码器；每帧自带状态头，当前无需清理跨帧状态。 */
    fun reset() {
        // 每帧自带状态头，无需跨帧状态
    }

    /** 从帧头恢复 predictor/index 并将 ADPCM 负载解码为 PCM；数据长度不足一帧时返回 null。 */
    fun decode(data: ByteArray, size: Int): ByteArray? {
        val safeSize = size.coerceIn(0, data.size)
        if (safeSize <= HEADER_BYTES) return null
        // 读取 3 字节状态头：predictor 为有符号 LE16，index 限制在步长表范围内
        val rawPredictor = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
        var predictor = if (rawPredictor and 0x8000 != 0) rawPredictor - 0x10000 else rawPredictor
        var index = (data[2].toInt() and 0xFF).coerceIn(0, 88)
        val payloadBytes = safeSize - HEADER_BYTES
        // 每个负载字节含 2 个码字，每个码字还原 1 个 16bit 采样（2 字节）
        val out = ByteArray(payloadBytes * 4)
        var outPos = 0
        var i = HEADER_BYTES
        while (i < safeSize) {
            val b = data[i].toInt() and 0xFF
            // 低/高半字节依次解码；避免在热循环里分配 intArray（每帧约 960 个字节会触发频繁 GC）
            var half = 0
            while (half < 2) {
                val code = if (half == 0) b and 0x0F else (b shr 4) and 0x0F
                val effIndex = (index + (code shr 2)).coerceIn(0, 88)
                val effStep = STEP_TABLE[effIndex]
                // 与发送端一致的重建公式：按码字放大步长并叠加符号，结果夹紧到 16bit 有符号范围
                var recon = if (code and 1 != 0) effStep else effStep shr 1
                if (code and 4 != 0) recon = recon * 2
                if (code and 8 != 0) recon = recon * 4
                predictor += if (code and 2 != 0) -recon else recon
                predictor = predictor.coerceIn(-32768, 32767)

                index = (index + STEP_INDEX[code and 0x0F]).coerceIn(0, 88)

                if (outPos + 2 <= out.size) {
                    out[outPos++] = (predictor and 0xFF).toByte()
                    out[outPos++] = ((predictor shr 8) and 0xFF).toByte()
                }
                half++
            }
            i++
        }
        return if (outPos > 0) out.copyOf(outPos) else null
    }

    companion object {
        /** 每帧状态头长度（字节）：predictor LE16 + index u8。 */
        const val HEADER_BYTES = 3
        /** IMA ADPCM 步长表（共 89 项，索引范围 0..88）。 */
        val STEP_TABLE = intArrayOf(
            7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31,
            34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143,
            157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544,
            598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707,
            1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871,
            5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
            15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767,
        )
        /** 4bit 码字对应的步长索引增量表（按码字低 3bit 查表）。 */
        val STEP_INDEX = intArrayOf(
            -1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8,
        )
    }
}
