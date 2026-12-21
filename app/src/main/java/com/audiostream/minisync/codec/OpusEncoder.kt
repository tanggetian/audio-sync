package com.audiostream.minisync.codec

import android.media.MediaCodec
import android.media.MediaCodec.BufferInfo
import android.media.MediaCodecInfo
import android.media.MediaFormat
import com.audiostream.minisync.core.AppLog

/**
 * 基于 MediaCodec 的 Opus 编码器（256kbps、VBR、复杂度 10）。
 *
 * 初始化回退：高质量配置 → 基础配置（同码率）→ 96kbps Opus（仅当目标码率更高）。
 * 运行中异常置 isBroken=true，由 SourcePipeline 负责释放重建一次。
 *
 * feed 内部使用 EncoderPump 强制「先 drain 输出再 feed 输入」；
 * 输入槽不可用时非阻塞返回 false（调用方重试，不丢帧）；
 * 输出时间戳按输入 FIFO 映射为真实采集时间（部分 codec 输出 PTS 为合成值不可信）；输出队列上限 8 帧防积压增长。
 */
class OpusEncoder(
    override val format: AudioCodec.Format,
) : AudioCodec {

    private var codec: MediaCodec? = null
    private var started = false
    @Volatile
    private var broken = false
    private var encoderDelayUs = 0L

    var activeBitrateBps: Int = format.bitrate
        private set

    private val bufferInfo = BufferInfo()
    private val outputQueue = ArrayDeque<AudioCodec.EncodedFrame>()
    /** 已喂入输入帧的时间戳 FIFO：部分 codec 输出的 PTS 按采样数合成而非继承输入，统一由本队列按序回填。 */
    private val inputTsQueue = ArrayDeque<Long>()

    @Volatile
    override var outputBacklogDropped: Long = 0L
        private set

    private val pump = EncoderPump(drain = {}, feedInput = { false })

    override val isBroken: Boolean get() = broken

    val codecDelayUs: Long get() = encoderDelayUs

    @Synchronized
    override fun init(): Boolean {
        return try {
            var chosenBitrate = format.bitrate
            val c = try {
                startEncoder(highQuality = true, bitrate = format.bitrate)
            } catch (t: Throwable) {
                AppLog.w(TAG, "高质量编码参数不可用，回退基础配置：${t.message}")
                try {
                    startEncoder(highQuality = false, bitrate = format.bitrate)
                } catch (t2: Throwable) {
                    if (format.bitrate <= FALLBACK_BITRATE_BPS) throw t2
                    AppLog.w(
                        TAG,
                        "Opus ${format.bitrate / 1000} kbps 不可用，回退 ${FALLBACK_BITRATE_BPS / 1000} kbps：${t2.message}",
                    )
                    chosenBitrate = FALLBACK_BITRATE_BPS
                    startEncoder(highQuality = false, bitrate = FALLBACK_BITRATE_BPS)
                }
            }
            codec = c
            started = true
            broken = false
            activeBitrateBps = chosenBitrate
            encoderDelayUs = OPUS_ENCODER_DELAY_US
            AppLog.i(TAG, "Opus 编码器就绪：${chosenBitrate / 1000}kbps VBR=${chosenBitrate == format.bitrate}")
            true
        } catch (t: Throwable) {
            AppLog.e(TAG, "Opus 编码器初始化失败：${t.message}")
            broken = true
            false
        }
    }

    private fun startEncoder(highQuality: Boolean, bitrate: Int): MediaCodec {
        val mediaFormat = MediaFormat.createAudioFormat(
            MIMETYPE_AUDIO_OPUS,
            format.sampleRate,
            format.channelCount,
        )
        mediaFormat.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        mediaFormat.setInteger(MediaFormat.KEY_ENCODER_DELAY, OPUS_ENCODER_DELAY_US.toInt())
        mediaFormat.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, format.sampleRate / 50 * 4)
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

    private fun feedOneFrame(
        c: MediaCodec,
        pcm: ByteArray,
        size: Int,
        captureTsUs: Long,
    ): Boolean {
        val inputIndex = c.dequeueInputBuffer(0L)
        if (inputIndex < 0) return false
        val inputBuf = c.getInputBuffer(inputIndex)
        if (inputBuf == null) {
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
        inputTsQueue.addLast(captureTsUs)
        return true
    }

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

    private fun markBroken(message: String) {
        if (!broken) {
            broken = true
            AppLog.e(TAG, message)
        }
    }

    private fun drainOutputs(c: MediaCodec) {
        while (true) {
            val outIndex = c.dequeueOutputBuffer(bufferInfo, 0L)
            if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) break
            if (outIndex < 0) continue
            if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                c.releaseOutputBuffer(outIndex, false)
                continue
            }
            val outBuf = c.getOutputBuffer(outIndex)
            if (outBuf != null && bufferInfo.size > 0) {
                val data = ByteArray(bufferInfo.size)
                outBuf.position(bufferInfo.offset)
                outBuf.get(data, 0, bufferInfo.size)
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
        while (outputQueue.size > MAX_OUTPUT_BACKLOG) {
            outputQueue.removeFirstOrNull()
            outputBacklogDropped++
        }
    }

    @Synchronized
    override fun release() {
        try { codec?.stop() } catch (_: Throwable) {}
        try { codec?.release() } catch (_: Throwable) {}
        codec = null
        started = false
        outputQueue.clear()
        inputTsQueue.clear()
    }

    companion object {
        const val MIMETYPE_AUDIO_OPUS = "audio/opus"
        const val FALLBACK_BITRATE_BPS = 96_000
        const val OPUS_ENCODER_DELAY_US = 6_500L
        private const val TAG = "OpusEncoder"
        private const val MAX_OUTPUT_BACKLOG = 8
    }
}
