package com.audiostream.minisync.codec

import android.annotation.SuppressLint
import android.media.MediaCodec
import android.media.MediaCodec.BufferInfo
import android.media.MediaFormat
import android.os.Build
import com.audiostream.minisync.core.AppLog
import java.nio.ByteBuffer

/**
 * 基于 MediaCodec 的 Opus 解码器（输出 48kHz/立体声/16bit PCM），维护有限输出队列。
 *
 * 兼容策略：
 * - Android 10+（API 29+）：沿用原「音频同步」验证过的 AOPUS 统一 CSD + KEY_ENCODER_DELAY，
 *   输出 PTS 直接取 MediaCodec 继承的输入 captureTsUs，0 字节输出属于预跳消耗期直接忽略；
 * - Android 5.1–9（API 22–28）：使用 OMX.google.opus.decoder 的标准 CSD（csd-0 = OpusHead pre-skip=0，
 *   csd-1/csd-2 = 0），配置失败时回退仅 csd-0；旧解码器输出 PTS 行为因 ROM 而异，改用输入时间戳
 *   FIFO 一一映射（20ms 裸 Opus 包解码输出一帧 3840B PCM），不依赖旧 PTS 实现。
 * - 输入槽不可用时非阻塞返回 false（未喂入，可重试同一帧）；输出队列上限 8 帧；
 * - 任何异常置 broken，由 ReceiverPlayback 看门狗重建（5s 内最多 2 次）。
 */
class OpusDecoder(
    /** 解码输出采样率（Hz），须与发送端一致。 */
    private val sampleRate: Int = 48_000,
    /** 解码输出声道数，须与发送端一致。 */
    private val channelCount: Int = 2,
) {
    /** 单帧解码 PCM 输出：PCM 数据、有效字节数与采集时间戳。 */
    data class DecodedFrame(
        val data: ByteArray,
        val size: Int,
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
    /** 旧版系统输入时间戳 FIFO（与输出帧一一对应）；仅在 @Synchronized 方法内访问。 */
    private val legacyInputTs = ArrayDeque<Long>()

    /** 输出队列超限时丢弃的最旧解码帧累计数；@Volatile 支持无锁读取。 */
    @Volatile
    var outputBacklogDropped: Long = 0L
        private set

    /** 旧版解码路径标志：API 22–28 使用标准 CSD 与输入时间戳 FIFO。 */
    private val legacyMode: Boolean get() = Build.VERSION.SDK_INT < 29

    /** 初始化并启动 Opus 解码器；失败返回 false 并置 broken；@Synchronized 保证与 feed/drain/release 互斥。 */
    @Synchronized
    fun init(): Boolean {
        return try {
            broken = false
            codec = createDecoder()
            started = true
            outputQueue.clear()
            legacyInputTs.clear()
            AppLog.i(TAG, "Opus 解码器就绪（${if (legacyMode) "标准 CSD" else "AOPUS 统一 CSD"}）")
            true
        } catch (t: Throwable) {
            AppLog.e(TAG, "Opus 解码器初始化失败：${t.message}")
            try { release() } catch (_: Throwable) {}
            broken = true
            false
        }
    }

    /** 按系统版本创建并启动解码器；旧版系统在三件套 CSD 失败时回退仅 csd-0。 */
    @SuppressLint("InlinedApi")
    private fun createDecoder(): MediaCodec {
        if (!legacyMode) {
            val fmt = MediaFormat.createAudioFormat(MIMETYPE_AUDIO_OPUS, sampleRate, channelCount)
            // KEY_ENCODER_DELAY 为编译期内联字符串常量，仅在 API 29+ 分支执行
            fmt.setInteger(MediaFormat.KEY_ENCODER_DELAY, OpusHeaders.OPUS_CODEC_DELAY_US.toInt())
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(OpusHeaders.buildUnifiedCsd(channelCount)))
            return createStartedCodec(fmt)
        }
        // 旧版：优先按标准三件套配置（OpusHead + 零延迟 + 零预滚）
        try {
            return createStartedCodec(buildLegacyFormat(withDelayBuffers = true))
        } catch (t: Throwable) {
            AppLog.w(TAG, "Opus 标准三件套 CSD 不可用，回退仅 csd-0：${t.message}")
        }
        // 个别旧 ROM 只接受 csd-0 = OpusHead；仍失败则交由 init() 捕获并置 broken
        return createStartedCodec(buildLegacyFormat(withDelayBuffers = false))
    }

    /** 构造旧版（API 21–28）解码 MediaFormat：csd-0 为 pre-skip=0 的 OpusHead，可选附带 8 字节零 csd-1/csd-2。 */
    private fun buildLegacyFormat(withDelayBuffers: Boolean): MediaFormat {
        val fmt = MediaFormat.createAudioFormat(MIMETYPE_AUDIO_OPUS, sampleRate, channelCount)
        fmt.setByteBuffer("csd-0", ByteBuffer.wrap(OpusHeaders.buildLegacyOpusHead(channelCount)))
        if (withDelayBuffers) {
            fmt.setByteBuffer("csd-1", ByteBuffer.wrap(OpusHeaders.buildZeroU64Le()))
            fmt.setByteBuffer("csd-2", ByteBuffer.wrap(OpusHeaders.buildZeroU64Le()))
        }
        return fmt
    }

    /** 创建并启动解码器；configure/start 失败时释放半成品实例并抛出异常。 */
    private fun createStartedCodec(format: MediaFormat): MediaCodec {
        val c = MediaCodec.createDecoderByType(MIMETYPE_AUDIO_OPUS)
        try {
            c.configure(format, null, null, 0)
            c.start()
            return c
        } catch (t: Throwable) {
            try { c.release() } catch (_: Throwable) {}
            throw t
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
            val inputBuf = c.getInputBuffer(inputIndex) ?: return false
            inputBuf.clear()
            val safeSize = size.coerceIn(0, data.size)
            val n = minOf(safeSize, inputBuf.remaining()).coerceAtLeast(0)
            if (n > 0) inputBuf.put(data, 0, n)
            c.queueInputBuffer(inputIndex, 0, n, captureTsUs, 0)
            // 旧版路径记录输入时间戳，供输出帧按序映射
            if (legacyMode) legacyInputTs.addLast(captureTsUs)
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
            // 仅拷贝非空输出；0 字节输出直接释放槽位（不消耗输入时间戳 FIFO）
            if (outBuf != null && bufferInfo.size > 0) {
                val out = ByteArray(bufferInfo.size)
                outBuf.position(bufferInfo.offset)
                outBuf.get(out, 0, bufferInfo.size)
                // API 29+：输出 PTS 继承输入 captureTsUs；API 22–28：按输入 FIFO 映射，
                // 避免旧 OMX 解码器按内部帧计数合成时间戳，在丢包后产生时间偏移。
                val ts = if (legacyMode) {
                    legacyInputTs.removeFirstOrNull() ?: bufferInfo.presentationTimeUs
                } else {
                    bufferInfo.presentationTimeUs
                }
                outputQueue.addLast(DecodedFrame(data = out, size = bufferInfo.size, captureTimestampUs = ts))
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
        legacyInputTs.clear()
    }

    companion object {
        /** 日志标签。 */
        private const val TAG = "OpusDecoder"
        /** MediaCodec Opus MIME 类型。 */
        const val MIMETYPE_AUDIO_OPUS = "audio/opus"
        /** 输出队列上限（帧）；超过时丢弃最旧帧并累计 outputBacklogDropped。 */
        private const val MAX_OUTPUT_BACKLOG = 8
    }
}
