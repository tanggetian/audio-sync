package com.audiostream.minisync.codec

/**
 * PCM 兜底编解码：4:1 IMA ADPCM（48kHz 立体声 16bit → 384kbps）。
 * 当 MediaCodec Opus 编码器完全不可用时使用（协议 flags bit0=1 标记）。
 * 编码/解码使用完全一致的重建公式，纯 Kotlin 零 Android 依赖，可在 JVM 单测覆盖。
 * 每个 ADPCM 帧带 3 字节状态头（predictor LE16 + index u8），丢帧/重连/中途加入后可独立重同步。
 */
class AdpcmAudioCodec(
    override val format: AudioCodec.Format,
) : AudioCodec {
    private val encoder = AdpcmEncoder(format.sampleRate)
    private val queue = ArrayDeque<AudioCodec.EncodedFrame>()
    private var released = false

    override val isAdpcm: Boolean get() = true

    @Volatile
    override var outputBacklogDropped: Long = 0L
        private set

    override fun init(): Boolean {
        encoder.reset()
        queue.clear()
        outputBacklogDropped = 0L
        released = false
        return true
    }

    @Synchronized
    override fun feed(pcm: ByteArray, size: Int, captureTsUs: Long): Boolean {
        if (released) return false
        val out = encoder.encode(pcm, size) ?: return true
        queue.addLast(
            AudioCodec.EncodedFrame(
                data = out,
                size = out.size,
                sampleCount = size / 4,
                captureTimestampUs = captureTsUs,
            )
        )
        while (queue.size > MAX_BACKLOG) {
            queue.removeFirst()
            outputBacklogDropped++
        }
        return true
    }

    @Synchronized
    override fun pollOutput(): AudioCodec.EncodedFrame? = queue.removeFirstOrNull()

    @Synchronized
    override fun release() {
        released = true
        queue.clear()
        encoder.reset()
    }

    companion object {
        private const val MAX_BACKLOG = 8
    }
}

/** IMA ADPCM 编码器（4:1 压缩）；每帧写 3 字节状态头，后续帧仍连续编码保持质量。 */
class AdpcmEncoder(private val sampleRate: Int) {
    private var predictor = 0
    private var index = 0

    fun reset() {
        predictor = 0
        index = 0
    }

    fun encode(pcm: ByteArray, size: Int): ByteArray? {
        val safeSize = size.coerceIn(0, pcm.size)
        val sampleCount = safeSize / 2
        if (sampleCount <= 0) return null
        val nibbleBytes = (sampleCount + 1) / 2
        val out = ByteArray(HEADER_BYTES + nibbleBytes)
        out[0] = (predictor and 0xFF).toByte()
        out[1] = ((predictor shr 8) and 0xFF).toByte()
        out[2] = index.toByte()
        var sampleIdx = 0
        var i = 0
        while (i + 1 < safeSize) {
            val sample = (pcm[i].toInt() and 0xFF) or ((pcm[i + 1].toInt() and 0xFF) shl 8)
            val signedSample = if (sample and 0x8000 != 0) sample - 0x10000 else sample
            val diff = (signedSample - predictor).coerceIn(-32768, 32767)

            var bestCode = 0
            var bestErr = Int.MAX_VALUE
            for (c in 0 until 16) {
                val effIdx = (index + (c shr 2)).coerceIn(0, 88)
                val effStep = STEP_TABLE[effIdx]
                var mag = if (c and 1 != 0) effStep else effStep shr 1
                if (c and 4 != 0) mag = mag * 2
                if (c and 8 != 0) mag = mag * 4
                val recon = if (c and 2 != 0) -mag else mag
                val err = kotlin.math.abs(recon - diff)
                if (err < bestErr) {
                    bestErr = err
                    bestCode = c
                }
            }
            val code = bestCode

            val effIdx = (index + (code shr 2)).coerceIn(0, 88)
            val effStep = STEP_TABLE[effIdx]
            var recon = if (code and 1 != 0) effStep else effStep shr 1
            if (code and 4 != 0) recon = recon * 2
            if (code and 8 != 0) recon = recon * 4
            predictor = (predictor + (if (code and 2 != 0) -recon else recon))
                .coerceIn(-32768, 32767)

            index = (index + STEP_INDEX[code and 0x0F]).coerceIn(0, 88)

            val nibble = code and 0x0F
            val bytePos = HEADER_BYTES + (sampleIdx shr 1)
            if (sampleIdx and 1 == 0) {
                out[bytePos] = nibble.toByte()
            } else {
                out[bytePos] = ((out[bytePos].toInt() and 0x0F) or (nibble shl 4)).toByte()
            }
            sampleIdx++
            i += 2
        }
        return out
    }

    companion object {
        const val HEADER_BYTES = 3
        val STEP_TABLE = intArrayOf(
            7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31,
            34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143,
            157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544,
            598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707,
            1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871,
            5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
            15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767,
        )
        val STEP_INDEX = intArrayOf(
            -1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8,
        )
    }
}

/** IMA ADPCM 解码器；每帧从 3 字节状态头恢复 predictor/index，帧间无隐式状态。 */
class AdpcmDecoder(private val sampleRate: Int) {
    fun reset() {
        // 每帧自带状态头，无需跨帧状态
    }

    fun decode(data: ByteArray, size: Int): ByteArray? {
        val safeSize = size.coerceIn(0, data.size)
        if (safeSize <= AdpcmEncoder.HEADER_BYTES) return null
        val rawPredictor = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
        var predictor = if (rawPredictor and 0x8000 != 0) rawPredictor - 0x10000 else rawPredictor
        var index = (data[2].toInt() and 0xFF).coerceIn(0, 88)
        val payloadBytes = safeSize - AdpcmEncoder.HEADER_BYTES
        val out = ByteArray(payloadBytes * 4)
        var outPos = 0
        var i = AdpcmEncoder.HEADER_BYTES
        while (i < safeSize) {
            val b = data[i].toInt() and 0xFF
            // 低/高半字节依次解码；避免在热循环里分配 intArray（每帧约 960 次分配会触发频繁 GC）
            var half = 0
            while (half < 2) {
                val code = if (half == 0) b and 0x0F else (b shr 4) and 0x0F
                val effIndex = (index + (code shr 2)).coerceIn(0, 88)
                val effStep = AdpcmEncoder.STEP_TABLE[effIndex]
                var recon = if (code and 1 != 0) effStep else effStep shr 1
                if (code and 4 != 0) recon = recon * 2
                if (code and 8 != 0) recon = recon * 4
                predictor += if (code and 2 != 0) -recon else recon
                predictor = predictor.coerceIn(-32768, 32767)

                index = (index + AdpcmEncoder.STEP_INDEX[code and 0x0F]).coerceIn(0, 88)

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
}
