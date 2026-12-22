/**
 * Opus 解码器：基于 MediaCodec 将协议压缩帧解码为 PCM，并维护有限输出队列。
 */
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
    /** 解码输出采样率（Hz），须与编码端一致。 */
    private val sampleRate: Int = 48_000,
    /** 解码输出声道数，须与编码端一致。 */
    private val channelCount: Int = 2,
) {
    /**
     * 单帧解码 PCM 输出：PCM 数据、有效字节数与采集时间戳。
     */
    data class DecodedFrame(
        /** 解码后的 PCM 数据（16bit 小端交错）。 */
        val data: ByteArray,
        /** 本帧有效 PCM 字节数。 */
        val size: Int,
        /** 对应输入压缩帧的采集时间戳（us，源时钟轴）。 */
        val captureTimestampUs: Long,
    )

    /** 底层 MediaCodec 实例；null 表示未初始化或已释放。 */
    private var codec: MediaCodec? = null
    /** 是否已成功 configure 并 start。 */
    private var started = false
    /** 故障标志：出现异常后置 true，供上层重建；@Volatile 保证跨线程可见。 */
    @Volatile
    private var broken = false
    /** 复用的 BufferInfo，避免排空热路径反复分配；仅在持锁调用链中使用。 */
    private val bufferInfo = BufferInfo()
    /** 待取出的解码帧队列，长度受 MAX_OUTPUT_BACKLOG 限制；仅在 @Synchronized 方法内访问。 */
    private val outputQueue = ArrayDeque<DecodedFrame>()

    /** 输出队列超限时丢弃的最旧解码帧累计数；@Volatile 支持无锁读取。 */
    @Volatile
    var outputBacklogDropped: Long = 0L
        private set

    /** 初始化并启动 Opus 解码器；失败返回 false 并置 broken；@Synchronized 保证与 feed/drain/release 互斥。 */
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

    /** 非阻塞喂入一帧 Opus 压缩数据；输入槽不可用时返回 false（未喂入，可重试同一帧）；@Synchronized 线程安全。 */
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

    /** 查询解码器是否已损坏（@Volatile 读取，可从任意线程调用）。 */
    fun isBroken(): Boolean = broken

    /** 置 broken 标志并仅记录首次错误日志；可从任意线程调用。 */
    private fun markBroken(message: String) {
        if (!broken) {
            broken = true
            AppLog.e(TAG, message)
        }
    }

    /** 非阻塞排空 MediaCodec 全部可用输出并压入 outputQueue，超上限时丢弃最旧帧；调用方须持有对象锁。 */
    private fun drainOutputs(c: MediaCodec) {
        while (true) {
            val outIndex = c.dequeueOutputBuffer(bufferInfo, 0L)
            if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) break
            if (outIndex < 0) continue
            // 跳过编码配置帧（CSD），不计入 PCM 输出
            if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                c.releaseOutputBuffer(outIndex, false)
                continue
            }
            val outBuf = c.getOutputBuffer(outIndex)
            // 仅拷贝非空输出；0 字节输出属于预跳消耗期，直接释放槽位即可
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
        // 超出积压上限时丢弃最旧帧，避免延迟随积压线性增长
        while (outputQueue.size > MAX_OUTPUT_BACKLOG) {
            outputQueue.removeFirst()
            outputBacklogDropped++
        }
    }

    /** 停止并释放 MediaCodec，清空输出队列与运行状态；@Synchronized 避免与 feed/drain 并发。 */
    @Synchronized
    fun release() {
        try { codec?.stop() } catch (_: Throwable) {}
        try { codec?.release() } catch (_: Throwable) {}
        codec = null
        started = false
        broken = false
        outputQueue.clear()
    }

    /** 解码器日志标签、Opus 头部常量、CSD 参数与队列上限。 */
    companion object {
        /** 日志标签。 */
        private const val TAG = "OpusDecoder"
        /** OpusHead 固定长度（字节，RFC 7845 §5.1）。 */
        const val OPUS_HEAD_SIZE = 19
        /** 编码器预跳采样数，写入 OpusHead 供解码端丢弃起始无效样本。 */
        const val OPUS_PRE_SKIP_SAMPLES = 312
        /** 编码延迟（ns），写入统一 CSD 的 AOPUSDLY 段。 */
        private const val OPUS_CODEC_DELAY_NS = 6_500_000L
        /** 重同步预滚时长（ns），写入统一 CSD 的 AOPUSPRL 段。 */
        private const val OPUS_SEEK_PRE_ROLL_NS = 80_000_000L
        /** 配置 KEY_ENCODER_DELAY 使用的编码延迟（us），与 OPUS_CODEC_DELAY_NS 对应。 */
        private const val OPUS_DECODER_DELAY_US = 6_500L
        /** 输出队列上限（帧）；超过时丢弃最旧帧并累计 outputBacklogDropped。 */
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
