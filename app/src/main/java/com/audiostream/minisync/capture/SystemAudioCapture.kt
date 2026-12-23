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
    /** 采集帧回调：data 缓冲会被复用，回调内须立即消费或拷贝；captureTsUs 为帧起始时间估计。 */
    fun interface FrameListener {
        /** 收到整帧 16bit PCM：size 为有效字节数，frameIndex 从 0 起逐帧递增。 */
        fun onFrame(data: ByteArray, size: Int, captureTsUs: Long, frameIndex: Long)
    }

    // 最近一次启动/采集失败原因（空串表示无错误），供上层读取
    @Volatile
    var lastError: String = ""
        private set

    // AudioRecord 实例、采集线程与运行标志：start() 创建并启动，stop() 统一释放
    private var audioRecord: AudioRecord? = null
    private var thread: Thread? = null
    @Volatile private var running = false
    // 按实际采样率计算出的整帧字节数（启动成功后有效）
    private var actualFrameBytes: Int = 0

    // 按配置采样率计算的每帧采样点数与立体声 16bit 帧字节数
    private val frameSamples: Int get() = sampleRate * frameDurationMs / 1000
    private val frameBytes: Int get() = frameSamples * 2 * 2

    /**
     * 基于媒体投影创建系统音频采集并启动读取线程；配置构建、采样率校验、初始化或启动任一步失败
     * 都会写入 lastError 并返回 false。
     */
    @SuppressLint("MissingPermission")
    fun start(projection: MediaProjection, listener: FrameListener): Boolean {
        lastError = ""
        if (running) return true

        // 仅捕获媒体/游戏/未知用途的播放流（AudioPlaybackCapture 允许采集的范围）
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

        // 查询系统最小缓冲并用于后续初始缓冲设置，无效时直接失败
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate, channelConfig, AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            lastError = "无法创建系统音频采集（缓冲区无效：minBuf=" + minBuf + "）"
            AppLog.e(TAG, lastError)
            return false
        }

        // 初始缓冲取三帧与两倍最小缓冲的较大者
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

        // 初始化失败时释放已创建的 AudioRecord，避免资源泄漏
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            lastError = "系统音频采集初始化失败 state=" + record.state
            AppLog.e(TAG, lastError)
            try { record.release() } catch (_: Throwable) {}
            return false
        }

        // 校验实际采样率与期望一致：同步时间轴依赖固定采样率，不一致则拒绝启动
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
        // 以实际采样率计算整帧字节数与建议缓冲
        val effFrameSamples = actualRate * frameDurationMs / 1000
        val effFrameBytes = effFrameSamples * 2 * 2
        val bufSize = maxOf(effFrameBytes * 3, minBuf * 2)
        if (bufSize > initialBufSize) {
            // 无法在已创建的 record 上调整缓冲；记录以便排查（系统通常按最小缓冲工作）
            AppLog.w(TAG, "建议缓冲 " + bufSize + " 大于初始缓冲 " + initialBufSize)
        }

        // 记录实际帧大小，并在线程启动前置位 running 与 audioRecord
        actualFrameBytes = effFrameBytes
        audioRecord = record
        running = true
        // 启动失败需回滚 running 并释放已创建实例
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

        // 采集线程：累积读满一整帧才回调；短读保留已填偏移，跨轮继续读
        var frameIndex = 0L
        val frameUs = frameDurationMs * 1000L
        thread = Thread({
            val chunk = ByteArray(actualFrameBytes)
            var filled = 0
            var readErrors = 0
            // 样本时钟时间戳：首帧对齐墙钟，其后每帧严格 +20ms；
            // 仅当采集线程停顿导致与墙钟偏差过大时重新对齐，避免读抖动造成子帧时间戳重叠
            var nextFrameTsUs = 0L
            while (running) {
                // read 返回正数为本次读到的字节数，0 为空读，负数为错误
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
                    val wallFrameTsUs = MonotonicClock.nowUs() - frameUs
                    if (nextFrameTsUs == 0L || kotlin.math.abs(wallFrameTsUs - nextFrameTsUs) > MAX_TS_REANCHOR_US) {
                        // 首帧或采集长时间停顿/积压后重新对齐墙钟，其余时候保持样本时钟严格单调
                        nextFrameTsUs = wallFrameTsUs
                    }
                    val ts = nextFrameTsUs
                    nextFrameTsUs += frameUs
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
                    // 连续错误计数：间断记录日志，达到 MAX_READ_ERRORS 后上报 onError 并退出线程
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

    /** 停止采集并释放 AudioRecord：先停 record 解除阻塞中的 read，再限时等待线程退出后释放。 */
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

    /** 日志 TAG 与连续读取失败上限。 */
    companion object {
        private const val TAG = "SystemAudioCapture"
        // 连续读失败达到该次数后判定采集中断并回调 onError
        private const val MAX_READ_ERRORS = 50
        // 采集时间戳与墙钟偏差超过该值（200ms）时重新对齐，抵消长停顿/严重积压
        private const val MAX_TS_REANCHOR_US = 200_000L
    }
}
