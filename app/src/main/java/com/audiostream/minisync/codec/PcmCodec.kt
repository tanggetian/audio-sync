/**
 * PCM 兜底编解码：AudioCodec 的 ADPCM 实现，以及 IMA ADPCM 编码器/解码器。
 */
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
    /** 内部有状态 ADPCM 编码器；仅在 @Synchronized 的 feed/release/init 调用链中访问。 */
    private val encoder = AdpcmEncoder(format.sampleRate)
    /** 待取出的编码帧队列，长度受 MAX_BACKLOG 限制；仅在 @Synchronized 方法内访问。 */
    private val queue = ArrayDeque<AudioCodec.EncodedFrame>()
    /** 是否已释放；置位后 feed 拒绝写入，直到再次 init。 */
    private var released = false

    /** ADPCM 编码输出固定标记为 true（协议 flags bit0=1）。 */
    override val isAdpcm: Boolean get() = true

    /** 输出队列超限时丢弃的最旧编码帧累计数；@Volatile 支持无锁读取。 */
    @Volatile
    override var outputBacklogDropped: Long = 0L
        private set

    /** 重置编码器与队列并清空统计；纯内存操作恒返回 true。 */
    override fun init(): Boolean {
        encoder.reset()
        queue.clear()
        outputBacklogDropped = 0L
        released = false
        return true
    }

    /** 同步编码一帧 PCM 并放入输出队列；字节数不足一采样时消费但不产帧；@Synchronized 线程安全。 */
    @Synchronized
    override fun feed(pcm: ByteArray, size: Int, captureTsUs: Long): Boolean {
        if (released) return false
        // 无完整采样（encoder 返回 null）时视为已消费，不产生输出帧
        val out = encoder.encode(pcm, size) ?: return true
        queue.addLast(
            AudioCodec.EncodedFrame(
                data = out,
                size = out.size,
                sampleCount = size / 4,
                captureTimestampUs = captureTsUs,
            )
        )
        // 超过积压上限时丢弃最旧帧，保证队列有界
        while (queue.size > MAX_BACKLOG) {
            queue.removeFirst()
            outputBacklogDropped++
        }
        return true
    }

    /** 非阻塞取出一个编码帧；队列为空返回 null；@Synchronized 线程安全。 */
    @Synchronized
    override fun pollOutput(): AudioCodec.EncodedFrame? = queue.removeFirstOrNull()

    /** 标记已释放、清空输出队列并重置编码器状态；@Synchronized 避免与 feed/pollOutput 并发。 */
    @Synchronized
    override fun release() {
        released = true
        queue.clear()
        encoder.reset()
    }

    /** ADPCM 外壳的输出队列上限。 */
    companion object {
        /** 输出队列上限（帧）；超过时丢弃最旧帧并计入 outputBacklogDropped。 */
        private const val MAX_BACKLOG = 8
    }
}

/** IMA ADPCM 编码器（4:1 压缩）；每帧写 3 字节状态头，后续帧仍连续编码保持质量。 */
class AdpcmEncoder(private val sampleRate: Int) {
    /** 当前帧起始的预测样本值（有符号 16bit），跨帧连续更新以保持音质。 */
    private var predictor = 0
    /** 当前帧起始的步长表索引（0..88），跨帧连续更新。 */
    private var index = 0

    /** 重置预测值与步长索引到静音初始状态。 */
    fun reset() {
        predictor = 0
        index = 0
    }

    /** 将 PCM（16bit 小端交错）编码为带 3 字节状态头的 ADPCM 帧；无完整采样时返回 null。 */
    fun encode(pcm: ByteArray, size: Int): ByteArray? {
        val safeSize = size.coerceIn(0, pcm.size)
        val sampleCount = safeSize / 2
        if (sampleCount <= 0) return null
        // 每采样 4bit，向上取整到整字节，再加帧头
        val nibbleBytes = (sampleCount + 1) / 2
        val out = ByteArray(HEADER_BYTES + nibbleBytes)
        // 帧头记录本帧起始的 predictor/index，使解码端可从任意帧独立重同步
        out[0] = (predictor and 0xFF).toByte()
        out[1] = ((predictor shr 8) and 0xFF).toByte()
        out[2] = index.toByte()
        var sampleIdx = 0
        var i = 0
        while (i + 1 < safeSize) {
            val sample = (pcm[i].toInt() and 0xFF) or ((pcm[i + 1].toInt() and 0xFF) shl 8)
            val signedSample = if (sample and 0x8000 != 0) sample - 0x10000 else sample
            val diff = (signedSample - predictor).coerceIn(-32768, 32767)

            // 穷举 16 个候选码字，选取使重建值最接近原始采样（误差最小）的编码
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

            // 每字节打包两个码字：偶数采样放低半字节，奇数采样放高半字节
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

    /** ADPCM 帧头长度与 IMA 步长/索引表常量。 */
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

/** IMA ADPCM 解码器；每帧从 3 字节状态头恢复 predictor/index，帧间无隐式状态。 */
class AdpcmDecoder(private val sampleRate: Int) {
    /** 重置解码器；每帧自带状态头，当前无需清理跨帧状态。 */
    fun reset() {
        // 每帧自带状态头，无需跨帧状态
    }

    /** 从帧头恢复 predictor/index 并将 ADPCM 负载解码为 PCM；数据长度不足一帧时返回 null。 */
    fun decode(data: ByteArray, size: Int): ByteArray? {
        val safeSize = size.coerceIn(0, data.size)
        if (safeSize <= AdpcmEncoder.HEADER_BYTES) return null
        // 读取 3 字节状态头：predictor 为有符号 LE16，index 限制在步长表范围内
        val rawPredictor = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
        var predictor = if (rawPredictor and 0x8000 != 0) rawPredictor - 0x10000 else rawPredictor
        var index = (data[2].toInt() and 0xFF).coerceIn(0, 88)
        val payloadBytes = safeSize - AdpcmEncoder.HEADER_BYTES
        // 每个负载字节含 2 个码字，每个码字还原 1 个 16bit 采样（2 字节）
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
                // 与编码端一致的重建公式：按码字放大步长并叠加符号，结果夹紧到 16bit 有符号范围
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
