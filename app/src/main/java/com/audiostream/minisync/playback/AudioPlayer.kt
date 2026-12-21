package com.audiostream.minisync.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import com.audiostream.minisync.core.AppLog
import com.audiostream.minisync.sync.StreamResampler
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 低延迟 AudioTrack 播放：
 * - 小缓冲 max(frameBytes*2, minBuf) + PERFORMANCE_MODE_LOW_LATENCY；
 * - 有界队列 4 帧，满时丢最旧并计数；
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
    private var track: AudioTrack? = null
    @Volatile private var running = false
    private var thread: Thread? = null
    @Volatile private var resetResamplerRequested = false

    private val frameBytes: Int get() = sampleRate * frameDurationMs / 1000 * 2 * channelCount

    val droppedFrames = AtomicLong(0)
    val writtenBytes = AtomicLong(0)

    private class PendingFrame(val pcm: ByteArray, val rate: Float)

    private val frameQueue = java.util.concurrent.LinkedBlockingQueue<PendingFrame>(4)

    fun init(): Boolean {
        writtenBytes.set(0)
        return try {
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) return false

            val attributes = AudioAttributes.Builder()
                .setUsage(usage)
                .setContentType(contentType)
                .setFlags(AudioAttributes.FLAG_LOW_LATENCY)
                .build()

            val format = AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build()

            val bufSize = maxOf(frameBytes * 2, minBuf)
            val t = AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(bufSize)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()

            if (t.state != AudioTrack.STATE_INITIALIZED) {
                try { t.release() } catch (_: Throwable) {}
                return false
            }
            val actualBufFrames = try {
                t.bufferSizeInFrames
            } catch (t2: Throwable) {
                0
            }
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
                if (resetResamplerRequested) {
                    resetResamplerRequested = false
                    streamResampler.reset()
                }
                val chunk = if (frame.rate == 1.0f) {
                    streamResampler.reset()
                    frame.pcm
                } else {
                    streamResampler.process(frame.pcm, frame.pcm.size, frame.rate)
                }
                if (chunk.isEmpty()) continue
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

    fun clearPending() {
        frameQueue.clear()
    }

    fun resetResampler() {
        resetResamplerRequested = true
    }

    fun queueDepth(): Int = frameQueue.size

    fun isRunning(): Boolean = running

    /** 输出延迟估计（毫秒，clamp 0..60，异常回退 0）。 */
    fun outputLatencyMs(): Int = try {
        if (track == null) 0 else outputLatencyHintMs.coerceIn(0, MAX_OUTPUT_LATENCY_MS)
    } catch (t: Throwable) {
        0
    }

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

    companion object {
        private const val TAG = "AudioPlayer"
        private const val POLL_TIMEOUT_MS = 5L
        private const val MAX_OUTPUT_LATENCY_MS = 60

        /** 读取设备输出延迟估计（AudioManager 公开属性，ms，clamp 0..60，异常回退 0）。 */
        fun queryOutputLatencyMs(context: Context): Int = try {
            val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            // 隐藏常量 PROPERTY_OUTPUT_LATENCY 的字符串值；getProperty 本身为公开 API
            val v = am?.getProperty("android.media.property.OUTPUT_LATENCY")?.toIntOrNull() ?: 0
            v.coerceIn(0, MAX_OUTPUT_LATENCY_MS)
        } catch (_: Throwable) {
            0
        }
    }
}
