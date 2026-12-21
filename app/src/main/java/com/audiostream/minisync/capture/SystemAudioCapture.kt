package com.audiostream.minisync.capture

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import com.audiostream.minisync.core.AppLog
import com.audiostream.minisync.core.MonotonicClock

/**
 * 系统音频（扬声器输出）采集：MediaProjection + AudioPlaybackCaptureConfiguration。
 * 仅 Android 10+ 可用；按实际采样率计算整帧字节数，读满一帧才回调，短读跨轮保留偏移。
 * 采样率无法保证 48kHz 时拒绝启动（同步时间轴依赖固定采样率）。
 */
class SystemAudioCapture(
    private val sampleRate: Int = 48_000,
    private val channelConfig: Int = AudioFormat.CHANNEL_IN_STEREO,
    private val frameDurationMs: Int = 20,
    private val onError: (String) -> Unit = {},
) {
    fun interface FrameListener {
        fun onFrame(data: ByteArray, size: Int, captureTsUs: Long, frameIndex: Long)
    }

    @Volatile
    var lastError: String = ""
        private set

    private var audioRecord: AudioRecord? = null
    private var thread: Thread? = null
    @Volatile private var running = false
    private var actualFrameBytes: Int = 0

    private val frameSamples: Int get() = sampleRate * frameDurationMs / 1000
    private val frameBytes: Int get() = frameSamples * 2 * 2

    @SuppressLint("MissingPermission")
    fun start(projection: MediaProjection, listener: FrameListener): Boolean {
        lastError = ""
        if (running) return true

        val config = try {
            AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
        } catch (t: Throwable) {
            lastError = "构建系统音频捕获配置失败：" + t.message
            AppLog.e(TAG, lastError)
            return false
        }

        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate, channelConfig, AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            lastError = "无法创建系统音频采集（缓冲区无效：minBuf=" + minBuf + "）"
            AppLog.e(TAG, lastError)
            return false
        }

        val initialBufSize = maxOf(frameBytes * 3, minBuf * 2)
        val record = try {
            AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(config)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelConfig)
                        .build(),
                )
                .setBufferSizeInBytes(initialBufSize)
                .build()
        } catch (t: Throwable) {
            lastError = "创建系统音频采集失败：" + t.message
            AppLog.e(TAG, lastError)
            return false
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            lastError = "系统音频采集初始化失败 state=" + record.state
            AppLog.e(TAG, lastError)
            try { record.release() } catch (_: Throwable) {}
            return false
        }

        val actualRate = try {
            record.sampleRate
        } catch (t: Throwable) {
            sampleRate
        }
        if (actualRate != sampleRate) {
            lastError = "系统音频实际采样率为 " + actualRate + "Hz（请求 " + sampleRate + "Hz），无法保证同步"
            AppLog.w(TAG, lastError)
            try { record.release() } catch (_: Throwable) {}
            return false
        }
        val effFrameSamples = actualRate * frameDurationMs / 1000
        val effFrameBytes = effFrameSamples * 2 * 2
        val bufSize = maxOf(effFrameBytes * 3, minBuf * 2)
        if (bufSize > initialBufSize) {
            // 无法在已创建的 record 上调整缓冲；记录以便排查（系统通常按最小缓冲工作）
            AppLog.w(TAG, "建议缓冲 " + bufSize + " 大于初始缓冲 " + initialBufSize)
        }

        actualFrameBytes = effFrameBytes
        audioRecord = record
        running = true
        try {
            record.startRecording()
        } catch (t: Throwable) {
            lastError = "系统音频采集启动失败：" + t.message
            AppLog.e(TAG, lastError)
            running = false
            try { record.release() } catch (_: Throwable) {}
            audioRecord = null
            return false
        }

        var frameIndex = 0L
        thread = Thread({
            val chunk = ByteArray(actualFrameBytes)
            var filled = 0
            var readErrors = 0
            while (running) {
                val n = try {
                    record.read(chunk, filled, actualFrameBytes - filled)
                } catch (t: Throwable) {
                    -1
                }
                if (n > 0) {
                    filled += n
                    readErrors = 0
                    if (filled < actualFrameBytes) continue
                    filled = 0
                    val ts = MonotonicClock.nowUs() - frameDurationMs * 1000L
                    try {
                        listener.onFrame(chunk, actualFrameBytes, ts, frameIndex)
                    } catch (t: Throwable) {
                        AppLog.e(TAG, "采集回调异常：" + t.message)
                    }
                    frameIndex++
                } else if (n == 0) {
                    try {
                        Thread.sleep(2)
                    } catch (ie: InterruptedException) {
                        break
                    }
                } else {
                    readErrors++
                    if (readErrors == 1 || readErrors % 10 == 0) {
                        AppLog.w(TAG, "AudioRecord.read 失败（连续第 " + readErrors + " 次）")
                    }
                    if (readErrors >= MAX_READ_ERRORS) {
                        val msg = "系统音频采集中断：AudioRecord 连续 " + readErrors + " 次读取失败"
                        lastError = msg
                        running = false
                        AppLog.e(TAG, msg)
                        try {
                            onError(msg)
                        } catch (_: Throwable) {
                        }
                        break
                    }
                    try {
                        Thread.sleep(20)
                    } catch (ie: InterruptedException) {
                        break
                    }
                }
            }
        }, "SystemAudioCapture").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
            start()
        }
        AppLog.i(TAG, "系统音频采集已启动（采样率=" + actualRate + "Hz 帧字节=" + actualFrameBytes + " 缓冲=" + bufSize + "）")
        return true
    }

    fun stop() {
        running = false
        // 先停止 AudioRecord 解除阻塞中的 read，再等待线程退出，最后释放
        try { audioRecord?.stop() } catch (_: Throwable) {}
        try {
            thread?.interrupt()
            thread?.join(500)
        } catch (_: InterruptedException) {
        } catch (_: Throwable) {
        }
        thread = null
        try { audioRecord?.release() } catch (_: Throwable) {}
        audioRecord = null
    }

    companion object {
        private const val TAG = "SystemAudioCapture"
        private const val MAX_READ_ERRORS = 50
    }
}
