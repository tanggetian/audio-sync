package com.audiostream.syncl.playback

import android.annotation.TargetApi
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import com.audiostream.syncl.core.AppLog
import com.audiostream.syncl.sync.StreamResampler
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 接收端播放器（AudioTrack 流式输出）：
 * - 20ms 档按两帧（40ms）与系统最小缓冲的较大者申请缓冲；5ms 无损档按 8 帧（40ms）增加调度余量；
 * - API 26+ 使用 AudioTrack.Builder + PERFORMANCE_MODE_LOW_LATENCY；
 * - API 22–25 使用 API 21 引入的 AudioTrack(AudioAttributes, AudioFormat, ...) 构造，
 *   不调用 Android 5.1 不存在的 Builder/性能模式方法，保证旧机可运行；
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
            // getBufferSizeInFrames 为 API 23+，Android 5.1 上跳过实际缓冲查询（仅日志用）
            val actualBufFrames = if (Build.VERSION.SDK_INT >= 23) bufferSizeInFramesCompat(t) else 0
            AppLog.i(
                TAG,
                "AudioTrack 就绪：minBuf=$minBuf 请求缓冲=$bufSize 实际缓冲=$actualBufFrames 采样帧（约 ${actualBufFrames * 1000L / sampleRate}ms）",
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

    /** 输出延迟估计（毫秒，clamp 0..60，异常回退 0）。 */
    fun outputLatencyMs(): Int = try {
        if (track == null) 0 else outputLatencyHintMs.coerceIn(0, MAX_OUTPUT_LATENCY_MS)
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
        // 输出延迟估计的夹取上限（毫秒）
        private const val MAX_OUTPUT_LATENCY_MS = 60

        /** 读取设备输出延迟估计（AudioManager 公开属性，ms，clamp 0..60，异常回退 0）。 */
        fun queryOutputLatencyMs(context: Context): Int = try {
            val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            // 隐藏常量 PROPERTY_OUTPUT_LATENCY 的字符串值；getProperty 本身为公开 API（API 17+）
            val v = am?.getProperty("android.media.property.OUTPUT_LATENCY")?.toIntOrNull() ?: 0
            v.coerceIn(0, MAX_OUTPUT_LATENCY_MS)
        } catch (_: Throwable) {
            0
        }
    }
}
