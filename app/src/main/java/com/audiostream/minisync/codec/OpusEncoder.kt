/**
 * Opus 编码器：基于 MediaCodec 将 PCM 编码为 Opus 帧，支持初始化参数回退与有界输出队列。
 */
package com.audiostream.minisync.codec

import android.media.MediaCodec
import android.media.MediaCodec.BufferInfo
import android.media.MediaCodecInfo
import android.media.MediaFormat
import com.audiostream.minisync.core.AppLog

/**
 * 基于 MediaCodec 的 Opus 编码器（256kbps、VBR、复杂度 10）。
 *
 * 初始化回退链：按 bitrateCandidates 依次尝试候选码率（如 384k→256k→96k），
 * 每个候选先高质量 VBR 配置、失败再基础配置；全部失败返回 false 由上层回退 ADPCM。
 * 运行中异常置 isBroken=true，由 SourcePipeline 负责释放重建一次。
 *
 * feed 内部使用 EncoderPump 强制「先 drain 输出再 feed 输入」；
 * 输入槽不可用时非阻塞返回 false（调用方重试，不丢帧）；
 * 输出时间戳按输入 FIFO 映射为真实采集时间（部分 codec 输出 PTS 为合成值不可信）；输出队列上限 8 帧防积压增长。
 */
class OpusEncoder(
    /** 编码目标格式（采样率/声道数/码率/帧时长），构造后保持不变。 */
    override val format: AudioCodec.Format,
) : AudioCodec {

    /** 底层 MediaCodec 实例；null 表示未初始化或已释放。 */
    private var codec: MediaCodec? = null
    /** 是否已成功 configure 并 start。 */
    private var started = false
    /** 故障标志：出现异常后置 true，由 SourcePipeline 释放重建；@Volatile 保证跨线程可见。 */
    @Volatile
    private var broken = false
    /** 编码器算法延迟（us），初始化成功后设为 OPUS_ENCODER_DELAY_US。 */
    private var encoderDelayUs = 0L

    /** 实际生效的码率（bps）；初始化发生回退时可能低于 format.bitrate。 */
    var activeBitrateBps: Int = format.bitrate
        private set

    /** 复用的 BufferInfo，避免排空热路径反复分配；仅在持锁调用链中使用。 */
    private val bufferInfo = BufferInfo()
    /** 待取出的编码帧队列，长度受 MAX_OUTPUT_BACKLOG 限制；仅在 @Synchronized 方法内访问。 */
    private val outputQueue = ArrayDeque<AudioCodec.EncodedFrame>()
    /** 已喂入输入帧的时间戳 FIFO：部分 codec 输出的 PTS 按采样数合成而非继承输入，统一由本队列按序回填。 */
    private val inputTsQueue = ArrayDeque<Long>()

    /** 输出队列超限时丢弃的最旧编码帧累计数；@Volatile 支持无锁读取。 */
    @Volatile
    override var outputBacklogDropped: Long = 0L
        private set

    /** 编码泵：每轮先排空输出再尝试喂入一帧；feed 时按当前 codec 重绑回调，仅在 @Synchronized feed 内使用。 */
    private val pump = EncoderPump(drain = {}, feedInput = { false })

    /** 查询编码器是否已损坏（@Volatile 读取，可从任意线程调用）。 */
    override val isBroken: Boolean get() = broken

    /** 当前编码器延迟（us），供上层做时间戳/播放调度补偿。 */
    val codecDelayUs: Long get() = encoderDelayUs

    /** 初始化 Opus 编码器并按码率候选链回退；成功返回 true 并重置状态，全部候选失败则释放并返回 false；@Synchronized 线程安全。 */
    @Synchronized
    override fun init(): Boolean {
        return try {
            val candidates = bitrateCandidates(format.bitrate)
            var chosen: MediaCodec? = null
            var chosenBitrate = format.bitrate
            var usedHighQuality = false
            var lastError: Throwable? = null
            // 回退链：依次尝试候选码率；每个候选先高质量 VBR，失败再基础配置
            for (cand in candidates) {
                usedHighQuality = true
                chosen = try {
                    startEncoder(highQuality = true, bitrate = cand)
                } catch (t: Throwable) {
                    AppLog.w(TAG, "高质量编码参数不可用（${cand / 1000}kbps），回退基础配置：${t.message}")
                    lastError = t
                    usedHighQuality = false
                    try {
                        startEncoder(highQuality = false, bitrate = cand)
                    } catch (t2: Throwable) {
                        AppLog.w(TAG, "Opus ${cand / 1000} kbps 基础配置不可用：${t2.message}")
                        lastError = t2
                        null
                    }
                }
                if (chosen != null) {
                    chosenBitrate = cand
                    break
                }
            }
            // 全部候选码率均失败：按初始化失败处理（由 SourcePipeline 回退 ADPCM）
            val c = chosen ?: throw (lastError ?: IllegalStateException("Opus 无可用码率候选"))
            codec = c
            started = true
            broken = false
            activeBitrateBps = chosenBitrate
            encoderDelayUs = OPUS_ENCODER_DELAY_US
            AppLog.i(TAG, "Opus 编码器就绪：${chosenBitrate / 1000}kbps VBR=$usedHighQuality")
            true
        } catch (t: Throwable) {
            AppLog.e(TAG, "Opus 编码器初始化失败：${t.message}")
            // 确保不残留半初始化实例
            try { release() } catch (_: Throwable) {}
            broken = true
            false
        }
    }

    /** 按指定质量档位与码率创建并启动编码器；失败时释放半成品实例并向上抛出异常。 */
    private fun startEncoder(highQuality: Boolean, bitrate: Int): MediaCodec {
        val mediaFormat = MediaFormat.createAudioFormat(
            MIMETYPE_AUDIO_OPUS,
            format.sampleRate,
            format.channelCount,
        )
        mediaFormat.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        mediaFormat.setInteger(MediaFormat.KEY_ENCODER_DELAY, OPUS_ENCODER_DELAY_US.toInt())
        // 输入缓冲大小按单帧 16bit 立体声 PCM 的字节数估算
        mediaFormat.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, format.sampleRate / 50 * 4)
        // 高质量档位启用 VBR 与最高复杂度；基础档位沿用 codec 默认设置
        if (highQuality) {
            mediaFormat.setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
            )
            mediaFormat.setInteger(MediaFormat.KEY_COMPLEXITY, 10)
        }
        val c = MediaCodec.createEncoderByType(MIMETYPE_AUDIO_OPUS)
        try {
            c.configure(mediaFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            c.start()
        } catch (t: Throwable) {
            try { c.release() } catch (_: Throwable) {}
            throw t
        }
        return c
    }

    /** 喂入一帧 PCM：内部先排空输出再尝试喂入；返回 false 表示未喂入（可重试）；@Synchronized 与 pollOutput/release 互斥。 */
    @Synchronized
    override fun feed(pcm: ByteArray, size: Int, captureTsUs: Long): Boolean {
        val c = codec ?: return false
        if (!started || broken) return false
        return try {
            pump.drain = { drainOutputs(c) }
            pump.feedInput = { feedOneFrame(c, pcm, size, captureTsUs) }
            pump.pump()
        } catch (t: Throwable) {
            markBroken("feed 异常：${t.message}")
            false
        }
    }

    /** 尝试非阻塞获取输入槽并写入一帧 PCM；返回 false 表示未喂入；成功写入时把采集时间戳记入 inputTsQueue。 */
    private fun feedOneFrame(
        c: MediaCodec,
        pcm: ByteArray,
        size: Int,
        captureTsUs: Long,
    ): Boolean {
        // 非阻塞获取输入槽；索引为负表示暂无空闲槽，本帧未喂入
        val inputIndex = c.dequeueInputBuffer(0L)
        if (inputIndex < 0) return false
        val inputBuf = c.getInputBuffer(inputIndex)
        if (inputBuf == null) {
            // 取不到输入缓冲时归还空帧占位，避免泄漏输入槽，并报告未喂入
            try { c.queueInputBuffer(inputIndex, 0, 0, captureTsUs, 0) } catch (_: Throwable) {}
            return false
        }
        inputBuf.clear()
        val safeSize = size.coerceIn(0, pcm.size)
        val n = minOf(safeSize, inputBuf.remaining()).coerceAtLeast(0)
        if (n <= 0) {
            c.queueInputBuffer(inputIndex, 0, 0, captureTsUs, 0)
            return true
        }
        inputBuf.put(pcm, 0, n)
        c.queueInputBuffer(inputIndex, 0, n, captureTsUs, 0)
        // 记录本帧输入时间戳，供 drainOutputs 按序映射输出帧
        inputTsQueue.addLast(captureTsUs)
        return true
    }

    /** 非阻塞取出一个编码帧（先排空 MediaCodec 输出）；null 表示暂无输出；@Synchronized 线程安全。 */
    @Synchronized
    override fun pollOutput(): AudioCodec.EncodedFrame? {
        val c = codec ?: return null
        if (!started || broken) return null
        return try {
            drainOutputs(c)
            outputQueue.removeFirstOrNull()
        } catch (t: Throwable) {
            markBroken("pollOutput 异常：${t.message}")
            null
        }
    }

    /** 置 broken 标志并仅记录首次错误日志；可从任意线程调用。 */
    private fun markBroken(message: String) {
        if (!broken) {
            broken = true
            AppLog.e(TAG, message)
        }
    }

    /** 非阻塞排空编码器输出：有效帧按输入时间戳 FIFO 映射后入队，超上限丢最旧；调用方须持有对象锁。 */
    private fun drainOutputs(c: MediaCodec) {
        while (true) {
            val outIndex = c.dequeueOutputBuffer(bufferInfo, 0L)
            if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) break
            if (outIndex < 0) continue
            // 跳过编码器输出的 CSD 配置帧，不当作音频负载入队
            if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                c.releaseOutputBuffer(outIndex, false)
                continue
            }
            val outBuf = c.getOutputBuffer(outIndex)
            if (outBuf != null && bufferInfo.size > 0) {
                val data = ByteArray(bufferInfo.size)
                outBuf.position(bufferInfo.offset)
                outBuf.get(data, 0, bufferInfo.size)
                // 优先用输入 FIFO 回填真实采集时间戳；FIFO 为空时退回 codec 输出 PTS
                val mappedTs = if (inputTsQueue.isNotEmpty()) {
                    inputTsQueue.removeFirst()
                } else {
                    bufferInfo.presentationTimeUs
                }
                outputQueue.addLast(
                    AudioCodec.EncodedFrame(
                        data = data,
                        size = bufferInfo.size,
                        sampleCount = format.sampleRate * format.frameDurationMs / 1000,
                        captureTimestampUs = mappedTs,
                    )
                )
            }
            c.releaseOutputBuffer(outIndex, false)
        }
        // 超出积压上限时丢弃最旧帧，防止队列与延迟无界增长
        while (outputQueue.size > MAX_OUTPUT_BACKLOG) {
            outputQueue.removeFirstOrNull()
            outputBacklogDropped++
        }
    }

    /** 停止并释放编码器，清空输出队列与输入时间戳队列；@Synchronized 避免与 feed/pollOutput 并发。 */
    @Synchronized
    override fun release() {
        try { codec?.stop() } catch (_: Throwable) {}
        try { codec?.release() } catch (_: Throwable) {}
        codec = null
        started = false
        outputQueue.clear()
        inputTsQueue.clear()
    }

    /** 编码器 MIME、码率/延迟常量、日志标签与输出队列上限。 */
    companion object {
        /** MediaCodec 识别 Opus 使用的 MIME 类型。 */
        const val MIMETYPE_AUDIO_OPUS = "audio/opus"
        /** 编码器回退时使用的兜底码率（bps）。 */
        const val FALLBACK_BITRATE_BPS = 96_000
        /** 请求码率不可用时回退链的标准档码率（bps，256k）。 */
        const val STANDARD_BITRATE_BPS = 256_000
        /** Opus 编码器算法延迟（us），写入 KEY_ENCODER_DELAY 并向上暴露。 */
        const val OPUS_ENCODER_DELAY_US = 6_500L
        /** 日志标签。 */
        private const val TAG = "OpusEncoder"
        /** 输出队列上限（帧）；超过时丢弃最旧帧并计入 outputBacklogDropped。 */
        private const val MAX_OUTPUT_BACKLOG = 8

        /**
         * 计算 Opus 码率尝试顺序：请求码率 → 标准档（256k，仅当低于请求时）→ 兜底 96k；
         * 去重并过滤非正码率。例如 384k→[384k,256k,96k]，256k→[256k,96k]，128k→[128k,96k]。
         */
        fun bitrateCandidates(requestedBps: Int): List<Int> =
            listOf(requestedBps, minOf(requestedBps, STANDARD_BITRATE_BPS), FALLBACK_BITRATE_BPS)
                .distinct()
                .filter { it > 0 }
    }
}
