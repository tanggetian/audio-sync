package com.audiostream.minisync.codec

import android.media.MediaCodec
import android.media.MediaCodec.BufferInfo
import android.media.MediaFormat
import com.audiostream.minisync.core.AppLog
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 基于 MediaCodec 的 Opus 解码器（minSdk 29，统一 CSD）。
 *
 * 关键点：
 * - csd-0 使用 Android 10+ 的 AOPUS 统一 CSD（OpusHead + CodecDelay + SeekPreRoll），
 *   否则 C2SoftOpusDec 会把前两帧当 CodecDelay/SeekPreRoll 消费导致一帧无声；
 * - 输出 PTS 由 MediaCodec 从输入继承（已实测与输入 captureTsUs 一致），直接作为 captureTimestampUs；
 * - 启动预跳阶段可能产出 0 字节输出（已消费输入但无 PCM），直接忽略，不影响后续帧时间戳；
 * - 输入槽不可用时非阻塞返回 false（未喂入，可重试同一帧）；
 * - drainAvailable 取走全部已产出且非空的 PCM；输出队列上限 8 帧；
 * - 任何异常置 broken，由 ReceiverPlayback 重建（5s 内最多 2 次）。
 */
class OpusDecoder(
    private val sampleRate: Int = 48_000,
    private val channelCount: Int = 2,
) {
    data class DecodedFrame(
        val data: ByteArray,
        val size: Int,
        val captureTimestampUs: Long,
    )

    private var codec: MediaCodec? = null
    private var started = false
    @Volatile
    private var broken = false
    private val bufferInfo = BufferInfo()
    private val outputQueue = ArrayDeque<DecodedFrame>()

    @Volatile
    var outputBacklogDropped: Long = 0L
        private set

    @Synchronized
    fun init(): Boolean {
        return try {
            broken = false
            val mediaFormat = MediaFormat.createAudioFormat(
                OpusEncoder.MIMETYPE_AUDIO_OPUS,
                sampleRate,
                channelCount,
            )
            mediaFormat.setInteger(MediaFormat.KEY_ENCODER_DELAY, OPUS_DECODER_DELAY_US.toInt())
            mediaFormat.setByteBuffer(
                "csd-0",
                ByteBuffer.wrap(buildUnifiedCsd(channelCount)),
            )
            val c = MediaCodec.createDecoderByType(OpusEncoder.MIMETYPE_AUDIO_OPUS)
            try {
                c.configure(mediaFormat, null, null, 0)
                c.start()
            } catch (t: Throwable) {
                try { c.release() } catch (_: Throwable) {}
                throw t
            }
            codec = c
            started = true
            outputQueue.clear()
            AppLog.i(TAG, "Opus 解码器就绪")
            true
        } catch (t: Throwable) {
            broken = true
            AppLog.e(TAG, "Opus 解码器初始化失败：${t.message}")
            false
        }
    }

    @Synchronized
    fun feed(data: ByteArray, size: Int, captureTsUs: Long): Boolean {
        val c = codec ?: return false
        if (!started || broken) return false
        return try {
            // 先排空输出，尽量释放输入槽
            drainOutputs(c)
            val inputIndex = c.dequeueInputBuffer(0L)
            if (inputIndex < 0) return false
            val inputBuf = c.getInputBuffer(inputIndex)
            if (inputBuf == null) return false
            inputBuf.clear()
            val safeSize = size.coerceIn(0, data.size)
            val n = minOf(safeSize, inputBuf.remaining()).coerceAtLeast(0)
            if (n > 0) {
                inputBuf.put(data, 0, n)
                c.queueInputBuffer(inputIndex, 0, n, captureTsUs, 0)
            } else {
                c.queueInputBuffer(inputIndex, 0, 0, captureTsUs, 0)
            }
            true
        } catch (t: Throwable) {
            markBroken("feed 异常：${t.message}")
            false
        }
    }

    /** 取出全部已产出的非空 PCM（零字节输出为预跳丢弃期，忽略）。 */
    @Synchronized
    fun drainAvailable(): List<DecodedFrame> {
        val c = codec ?: return emptyList()
        if (!started || broken) return emptyList()
        return try {
            drainOutputs(c)
            if (outputQueue.isEmpty()) return emptyList()
            val out = ArrayList<DecodedFrame>(outputQueue.size)
            while (outputQueue.isNotEmpty()) out.add(outputQueue.removeFirst())
            out
        } catch (t: Throwable) {
            markBroken("drain 异常：${t.message}")
            emptyList()
        }
    }

    fun isBroken(): Boolean = broken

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
                val out = ByteArray(bufferInfo.size)
                outBuf.position(bufferInfo.offset)
                outBuf.get(out, 0, bufferInfo.size)
                // 解码输出的 PTS 由 MediaCodec 从输入继承（= 喂入时的 captureTsUs）；
                // 不能用输入 FIFO 映射：启动预跳期 0 字节输出会消费输入却不产出 PCM，
                // FIFO 会永久滞后数帧，把所有解码帧判迟到后丢弃（实机全链路无声）。
                outputQueue.addLast(
                    DecodedFrame(
                        data = out,
                        size = bufferInfo.size,
                        captureTimestampUs = bufferInfo.presentationTimeUs,
                    )
                )
            }
            c.releaseOutputBuffer(outIndex, false)
        }
        while (outputQueue.size > MAX_OUTPUT_BACKLOG) {
            outputQueue.removeFirst()
            outputBacklogDropped++
        }
    }

    @Synchronized
    fun release() {
        try { codec?.stop() } catch (_: Throwable) {}
        try { codec?.release() } catch (_: Throwable) {}
        codec = null
        started = false
        broken = false
        outputQueue.clear()
    }

    companion object {
        private const val TAG = "OpusDecoder"
        const val OPUS_HEAD_SIZE = 19
        const val OPUS_PRE_SKIP_SAMPLES = 312
        private const val OPUS_CODEC_DELAY_NS = 6_500_000L
        private const val OPUS_SEEK_PRE_ROLL_NS = 80_000_000L
        private const val OPUS_DECODER_DELAY_US = 6_500L
        private const val MAX_OUTPUT_BACKLOG = 8

        /** 19 字节 OpusHead（RFC 7845 §5.1，映射族 0）。 */
        fun buildOpusHead(channels: Int): ByteArray {
            val head = ByteArray(OPUS_HEAD_SIZE)
            val magic = "OpusHead".toByteArray(Charsets.US_ASCII)
            System.arraycopy(magic, 0, head, 0, 8)
            head[8] = 1
            head[9] = channels.toByte()
            head[10] = (OPUS_PRE_SKIP_SAMPLES and 0xFF).toByte()
            head[11] = ((OPUS_PRE_SKIP_SAMPLES shr 8) and 0xFF).toByte()
            val rate = 48_000
            head[12] = (rate and 0xFF).toByte()
            head[13] = ((rate shr 8) and 0xFF).toByte()
            head[14] = ((rate shr 16) and 0xFF).toByte()
            head[15] = ((rate shr 24) and 0xFF).toByte()
            return head
        }

        /**
         * 统一 CSD（AOPUS 标记格式，83 字节）：
         *   "AOPUSHDR" | LE64(19) | OpusHead(19)
         *   "AOPUSDLY" | LE64(8)  | LE64(CodecDelay ns)
         *   "AOPUSPRL" | LE64(8)  | LE64(SeekPreRoll ns)
         */
        fun buildUnifiedCsd(channels: Int): ByteArray {
            val head = buildOpusHead(channels)
            val out = ByteBuffer.allocate(8 + 8 + head.size + 24 + 24)
                .order(ByteOrder.LITTLE_ENDIAN)
            out.put("AOPUSHDR".toByteArray(Charsets.US_ASCII))
            out.putLong(head.size.toLong())
            out.put(head)
            out.put("AOPUSDLY".toByteArray(Charsets.US_ASCII))
            out.putLong(8L)
            out.putLong(OPUS_CODEC_DELAY_NS)
            out.put("AOPUSPRL".toByteArray(Charsets.US_ASCII))
            out.putLong(8L)
            out.putLong(OPUS_SEEK_PRE_ROLL_NS)
            return out.array()
        }
    }
}
