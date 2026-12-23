package com.audiostream.syncl.playback

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import com.audiostream.minisync.core.AppLog
import com.audiostream.minisync.sync.StreamResampler
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 接收端播放器（AudioTrack 流式输出）：
 * - 20ms 档按两帧（40ms）与系统最小缓冲的较大者申请缓冲；5ms 无损档按 8 帧（40ms）增加调度余量；
 * - API 26+ 使用 AudioTrack.Builder + PERFORMANCE_MODE_LOW_LATENCY；
 * - API 22–25 使用 API 21 引入的 AudioTrack(AudioAttributes, AudioFormat, ...) 构造，
 *   不调用 Android 5.1 不存在的 Builder/性能模式方法，保证旧机可运行；
 * - 输出端基础延迟（与 AudioManager OUTPUT_LATENCY 同语义）：旧系统属性缺失/为 0 时，
 *   API 22–27 回退反射隐藏的 AudioManager.getOutputLatency(streamType)（音频系统硬件/混音延迟 afLatency）；
 *   补偿上限由 60ms 放宽到 500ms；若基础延迟仍不可得，播放后可用隐藏 AudioTrack.getLatency() 减去缓冲时长兜底；
 * - 有界帧队列（20ms 档 4 帧，5ms 档 8 帧），满时丢最旧并计数；
 * - 播放线程按需取帧，用有状态 StreamResampler 做 ±0.1% 变速；
 * - 队列空时不写静音（静音补帧由上层调度器负责）。
 */
class AudioPlayer(
    private val sampleRate: Int = 48_000,
    private val channelCount: Int = 2,
    private val frameDurationMs: Int = 20,
    private val usage: Int = AudioAttributes.USAGE_MEDIA,
    private val contentType: Int = AudioAttributes.CONTENT_TYPE_MUSIC,
    private val outputLatencyHintMs: Int = 0,
) {
    // AudioTrack 实例与播放线程：init() 创建 track，start() 启动线程，stop() 统一释放
    private var track: AudioTrack? = null
    @Volatile private var running = false
    private var thread: Thread? = null
    // 上层请求重置重采样器状态（如快速对齐），由播放线程下次取帧时消费
    @Volatile private var resetResamplerRequested = false
    // 初始化时实际请求的缓冲采样帧数（旧系统回退估算输出延迟用）
    @Volatile private var bufferFramesUsed = 0
    // 实测/估算的输出端总延迟（ms，0 表示尚未测量）；跨线程读取
    @Volatile private var measuredLatencyMs = 0

    // 单帧 PCM 字节数：采样率 × 帧时长 × 2 字节（16bit）× 声道数
    private val frameBytes: Int get() = sampleRate * frameDurationMs / 1000 * 2 * channelCount

    // 队列满丢最旧帧的累计次数（跨线程读取，使用原子计数）
    val droppedFrames = AtomicLong(0)
    // 已写入 AudioTrack 的累计字节数
    val writtenBytes = AtomicLong(0)

    /** 待播放帧及其变速倍率（rate>1 输出更多样本，相当于放慢播放）。 */
    private class PendingFrame(val pcm: ByteArray, val rate: Float)

    // 有界帧队列（20ms 档 4 帧，5ms 档 8 帧）：调度线程提交、播放线程消费；队满时在 submit 中丢最旧帧
    private val frameQueue = LinkedBlockingQueue<PendingFrame>(if (frameDurationMs <= 5) 8 else 4)

    /** 创建并初始化 AudioTrack（请求缓冲取目标帧数与系统最小缓冲的较大者）；成功返回 true。 */
    fun init(): Boolean {
        writtenBytes.set(0)
        bufferFramesUsed = 0
        measuredLatencyMs = 0
        return try {
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) return false

            // 请求缓冲不低于系统最小缓冲：20ms 档按两帧，5ms 档按 8 帧（约 40ms）增加调度抖动余量
            val targetBufferFrames = if (frameDurationMs <= 5) 8 else 2
            val bufSize = maxOf(frameBytes * targetBufferFrames, minBuf)
            val t = createAudioTrack(bufSize)

            // 初始化失败立即释放，避免 AudioTrack 资源泄漏
            if (t.state != AudioTrack.STATE_INITIALIZED) {
                try { t.release() } catch (_: Throwable) {}
                return false
            }
            // getBufferSizeInFrames 为 API 23+，Android 5.1 上按请求缓冲字节数换算采样帧
            val actualBufFrames = if (Build.VERSION.SDK_INT >= 23) bufferSizeInFramesCompat(t) else 0
            bufferFramesUsed = if (actualBufFrames > 0) actualBufFrames else OutputLatencyPolicy.bufferFramesFromBytes(bufSize, channelCount)
            AppLog.i(
                TAG,
                "AudioTrack 就绪：minBuf=$minBuf 请求缓冲=$bufSize 缓冲帧=$bufferFramesUsed 约=${bufferDurationMs()}ms 系统输出延迟属性=${outputLatencyHintMs}ms",
            )
            track = t
            true
        } catch (t: Throwable) {
            AppLog.e(TAG, "AudioTrack 初始化失败：${t.message}")
            false
        }
    }

    /** 读取 AudioTrack 实际缓冲帧数（API 23+；旧系统不调用，仅用于日志）。 */
    @TargetApi(23)
    private fun bufferSizeInFramesCompat(t: AudioTrack): Int = try {
        t.bufferSizeInFrames
    } catch (_: Throwable) {
        0
    }

    /** 当前 AudioTrack 缓冲时长（ms，向上取整），用于旧系统输出延迟回退估算与日志。 */
    private fun bufferDurationMs(): Int {
        val frames = bufferFramesUsed
        if (frames <= 0 || sampleRate <= 0) return 0
        return ((frames.toLong() * 1000L + sampleRate - 1) / sampleRate).toInt()
    }

    /**
     * 确定最终使用的系统基础输出延迟（ms，与 OUTPUT_LATENCY 属性同语义）：
     * - 已有基础延迟（系统属性或隐藏 AudioManager.getOutputLatency）：直接使用（上限 500ms）；
     * - API 22–27 且基础延迟仍不可得：反射隐藏 AudioTrack.getLatency()（AOSP = afLatency + 缓冲容量时长），
     *   减去缓冲时长估算基础延迟；仍失败则以缓冲时长兜底；
     * - Android 9+ 隐藏 API 受限，仅使用基础延迟属性。
     */
    @SuppressLint("PrivateApi")
    private fun measureOutputLatencyMs(t: AudioTrack): Int {
        val baseMs = outputLatencyHintMs.coerceAtLeast(0)
        if (Build.VERSION.SDK_INT <= OutputLatencyPolicy.LEGACY_REFLECTION_MAX_SDK) {
            val hiddenTrackMs = try {
                val m = AudioTrack::class.java.getMethod("getLatency")
                (m.invoke(t) as? Int) ?: 0
            } catch (_: Throwable) {
                0
            }
            val bufferMs = bufferDurationMs()
            // AOSP：getLatency() = afLatency（系统/硬件输出延迟）+ 缓冲容量时长；
            // 与 OUTPUT_LATENCY 属性同语义的是基础延迟 afLatency（其他接收端也只补偿这部分，
            // 不能把缓冲容量全算进去，否则旧机会提前于其他接收端）。
            val derivedBaseMs = if (hiddenTrackMs > bufferMs) hiddenTrackMs - bufferMs else 0
            val used = when {
                baseMs > 0 -> OutputLatencyPolicy.clampMs(baseMs)
                derivedBaseMs > 0 -> OutputLatencyPolicy.clampMs(derivedBaseMs)
                else -> OutputLatencyPolicy.legacyFallbackMs(0, bufferFramesUsed, sampleRate)
            }
            AppLog.i(
                TAG,
                "旧系统输出延迟：getLatency=${hiddenTrackMs}ms 基础延迟=${baseMs}ms 缓冲=${bufferMs}ms 推算基础=${derivedBaseMs}ms 采用=${used}ms",
            )
            return used
        }
        return OutputLatencyPolicy.clampMs(baseMs)
    }

    /** 按系统版本创建 AudioTrack：新系统走 Builder 低延迟路径，旧系统走 API 21 构造。 */
    private fun createAudioTrack(bufSize: Int): AudioTrack {
        if (Build.VERSION.SDK_INT >= 26) {
            // 独立对象仅在 API 26+ 被加载，避免 Android 5.1 类校验解析 Builder/性能模式 API
            return Api26AudioTrack.create(sampleRate, channelCount, bufSize, usage, contentType)
        }
        val attributes = AudioAttributes.Builder()
            .setUsage(usage)
            .setContentType(contentType)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()
        // API 21+ 的构造：AudioTrack(AudioAttributes, AudioFormat, bufferSizeInBytes, mode, sessionId)
        return AudioTrack(attributes, format, bufSize, AudioTrack.MODE_STREAM, 0)
    }

    /** 启动播放线程循环取帧播放；track 未初始化、已运行或 play() 失败时直接返回。 */
    fun start() {
        val t = track ?: return
        if (running) return
        try {
            t.play()
        } catch (t2: Throwable) {
            AppLog.e(TAG, "AudioTrack.play() 失败：${t2.message}")
            return
        }
        // 必须在 play() 之后测量：部分系统在停止/暂停状态读取延迟会得到 0 或无意义值
        measuredLatencyMs = measureOutputLatencyMs(t)
        if (Build.VERSION.SDK_INT > OutputLatencyPolicy.LEGACY_REFLECTION_MAX_SDK) {
            AppLog.i(TAG, "输出延迟：系统属性=${outputLatencyHintMs}ms 采用=${measuredLatencyMs}ms（缓冲约 ${bufferDurationMs()}ms）")
        }
        running = true
        val streamResampler = StreamResampler(channelCount)
        thread = Thread({
            while (running) {
                val frame = try {
                    frameQueue.poll(POLL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    break
                } ?: continue
                // 消费上层重置请求，清空重采样器内部历史状态
                if (resetResamplerRequested) {
                    resetResamplerRequested = false
                    streamResampler.reset()
                }
                // rate==1 走直通并重置重采样器；其他倍率用有状态重采样器做连续变速
                val chunk = if (frame.rate == 1.0f) {
                    streamResampler.reset()
                    frame.pcm
                } else {
                    streamResampler.process(frame.pcm, frame.pcm.size, frame.rate)
                }
                // 变速后样本不足时可能为空，跳过本轮
                if (chunk.isEmpty()) continue
                // 循环写入直到整块写完：w==0 短暂让出 CPU，w<0 视为致命错误停止线程
                try {
                    var offset = 0
                    while (offset < chunk.size && running) {
                        val w = t.write(chunk, offset, chunk.size - offset)
                        if (w > 0) {
                            offset += w
                            writtenBytes.addAndGet(w.toLong())
                        } else if (w < 0) {
                            AppLog.e(TAG, "AudioTrack.write 失败：$w，停止播放线程")
                            running = false
                            break
                        } else {
                            try {
                                Thread.sleep(1)
                            } catch (e: InterruptedException) {
                                break
                            }
                        }
                    }
                } catch (e: IllegalStateException) {
                    break
                }
            }
        }, "AudioPlayer").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
            start()
        }
    }

    /** 提交一帧 PCM；rate>1 输出更多样本（播放变慢）。队列满丢最旧并返回 false。 */
    fun submit(pcm: ByteArray, size: Int = pcm.size, rate: Float = 1.0f): Boolean {
        if (!running) return false
        val safeSize = size.coerceIn(0, pcm.size)
        val data = if (safeSize == pcm.size) pcm else pcm.copyOf(safeSize)
        if (frameQueue.offer(PendingFrame(data, rate))) return true
        frameQueue.poll()
        droppedFrames.incrementAndGet()
        frameQueue.offer(PendingFrame(data, rate))
        return false
    }

    /** 清空尚未播放的排队帧（不影响已写入 AudioTrack 的数据）。 */
    fun clearPending() {
        frameQueue.clear()
    }

    /** 请求播放线程在下一帧前重置重采样器状态（异步生效）。 */
    fun resetResampler() {
        resetResamplerRequested = true
    }

    /** 当前排队等待播放的帧数，供上层做背压判断。 */
    fun queueDepth(): Int = frameQueue.size

    /** 播放线程是否正在运行。 */
    fun isRunning(): Boolean = running

    /** 输出端总延迟估计（毫秒，含硬件输出延迟与 AudioTrack 缓冲延迟，上限 500ms；异常回退 0）。 */
    fun outputLatencyMs(): Int = try {
        if (track == null) {
            0
        } else {
            val ms = if (measuredLatencyMs > 0) measuredLatencyMs else outputLatencyHintMs
            OutputLatencyPolicy.clampMs(ms)
        }
    } catch (_: Throwable) {
        0
    }

    /** 停止播放线程并释放 AudioTrack：先暂停/中断/限时 join，再清队列、flush/stop/release 并复位统计。 */
    fun stop() {
        running = false
        try { track?.pause() } catch (_: Throwable) {}
        try { thread?.interrupt() } catch (_: Throwable) {}
        try { thread?.join(500) } catch (_: InterruptedException) {} catch (_: Throwable) {}
        thread = null
        frameQueue.clear()
        try {
            track?.flush()
            track?.stop()
        } catch (_: Throwable) {}
        try { track?.release() } catch (_: Throwable) {}
        track = null
        writtenBytes.set(0)
        resetResamplerRequested = false
        measuredLatencyMs = 0
        bufferFramesUsed = 0
    }

    /** API 26+ 低延迟 AudioTrack 创建辅助类（Android 5.1 不加载此类）。 */
    @TargetApi(26)
    @Suppress("DEPRECATION")
    private object Api26AudioTrack {
        fun create(sampleRate: Int, channelCount: Int, bufSize: Int, usage: Int, contentType: Int): AudioTrack {
            val attributes = AudioAttributes.Builder()
                .setUsage(usage)
                .setContentType(contentType)
                .setFlags(AudioAttributes.FLAG_LOW_LATENCY)
                .build()
            val format = AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(if (channelCount >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO)
                .build()
            return AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(bufSize)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
        }
    }

    companion object {
        private const val TAG = "AudioPlayer"
        // 播放线程轮询队列的等待超时（毫秒），影响 stop 响应速度与空转频率
        private const val POLL_TIMEOUT_MS = 5L

        /**
         * 读取系统基础输出延迟（ms，clamp 0..500，异常回退 0），语义对应 AudioManager OUTPUT_LATENCY 属性。
         * 旧系统该属性可能缺失/返回 0（Android 5.1 模拟器实测为 0）：API 28 以下回退反射隐藏的
         * AudioManager.getOutputLatency(streamType)，其底层与 AudioTrack 延迟中的 afLatency 相同。
         */
        @SuppressLint("PrivateApi")
        fun queryOutputLatencyMs(context: Context): Int = try {
            val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            // 隐藏常量 PROPERTY_OUTPUT_LATENCY 的字符串值；getProperty 本身为公开 API（API 17+）
            var v = am?.getProperty("android.media.property.OUTPUT_LATENCY")?.toIntOrNull() ?: 0
            if (v <= 0 && am != null && Build.VERSION.SDK_INT <= OutputLatencyPolicy.LEGACY_REFLECTION_MAX_SDK) {
                v = try {
                    val m = AudioManager::class.java.getMethod("getOutputLatency", Int::class.javaPrimitiveType)
                    (m.invoke(am, AudioManager.STREAM_MUSIC) as? Int) ?: 0
                } catch (_: Throwable) {
                    0
                }
            }
            OutputLatencyPolicy.clampMs(v)
        } catch (_: Throwable) {
            0
        }
    }
}
