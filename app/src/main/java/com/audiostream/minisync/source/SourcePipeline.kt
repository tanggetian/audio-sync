package com.audiostream.minisync.source

import com.audiostream.minisync.codec.AdpcmAudioCodec
import com.audiostream.minisync.codec.AudioCodec
import com.audiostream.minisync.codec.EncoderPump
import com.audiostream.minisync.codec.OpusEncoder
import com.audiostream.minisync.core.AppLog
import com.audiostream.minisync.core.Protocol
import com.audiostream.minisync.core.SourceSession
import com.audiostream.minisync.transport.UdpPort

/**
 * 源端音频管线：采集帧 → 有界队列(16) → 编码线程(2ms 循环) → EncoderPump → AUDIO 包 fanout。
 *
 * - 编码器优先 Opus(256kbps)，初始化失败自动回退 ADPCM；
 * - 输入槽不可用时保留当前帧重试，绝不丢帧；
 * - 运行中编码器 broken 时释放重建一次，再失败切 ADPCM；
 * - 输出帧序号由本管线递增（每会话从 0），flags bit0 标记 ADPCM。
 */
class SourcePipeline(
    private val session: SourceSession,
    private val udpPort: UdpPort,
    private val format: AudioCodec.Format = DEFAULT_FORMAT,
) {
    private class CapturedFrame(val data: ByteArray, val size: Int, val captureTsUs: Long)

    private val lock = Any()
    private val captureQueue = ArrayDeque<CapturedFrame>()
    private var currentFrame: CapturedFrame? = null

    private var encoder: AudioCodec? = null
    private var seq = 0L
    private var rebuildAttempted = false
    private var backlogBase = 0L

    @Volatile private var running = false
    private var thread: Thread? = null

    @Volatile var codecName: String = "Opus"
        private set
    @Volatile var bitrateKbps: Int = format.bitrate / 1000
        private set
    @Volatile var isAdpcm: Boolean = false
        private set
    @Volatile var encodedFrames: Long = 0L
        private set
    @Volatile var encodedDropped: Long = 0L
        private set
    @Volatile var captureDropped: Long = 0L
        private set
    @Volatile var backlogDropped: Long = 0L
        private set
    @Volatile var fallbackCount: Long = 0L
        private set
    @Volatile var codecRebuilds: Long = 0L
        private set
    val droppedFrames: Long get() = captureDropped + encodedDropped + backlogDropped

    fun start(): Boolean {
        synchronized(lock) {
            if (running) return true
            captureQueue.clear()
            currentFrame = null
            seq = 0L
            rebuildAttempted = false
            backlogBase = 0L
            backlogDropped = 0L
            encodedFrames = 0L
            encodedDropped = 0L
            captureDropped = 0L
            fallbackCount = 0L
            codecRebuilds = 0L
            encoder = createInitialEncoder()
            running = true
        }
        thread = Thread({ encodeLoop() }, "SourcePipeline").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }
        AppLog.i(TAG, "源端管线已启动：编码=$codecName ${bitrateKbps}kbps")
        return true
    }

    private fun createInitialEncoder(): AudioCodec {
        val opus = OpusEncoder(format)
        if (opus.init()) {
            applyEncoderInfo(opus)
            return opus
        }
        opus.release()
        fallbackCount++
        AppLog.w(TAG, "Opus 编码器初始化失败，回退 ADPCM")
        val adpcm = AdpcmAudioCodec(format)
        adpcm.init()
        applyEncoderInfo(adpcm)
        return adpcm
    }

    private fun applyEncoderInfo(enc: AudioCodec) {
        if (enc is OpusEncoder) {
            codecName = "Opus"
            bitrateKbps = enc.activeBitrateBps / 1000
            isAdpcm = false
        } else {
            codecName = "ADPCM"
            bitrateKbps = ADPCM_BITRATE_KBPS
            isAdpcm = true
        }
    }

    fun onCapturedFrame(data: ByteArray, size: Int, captureTsUs: Long) {
        if (!running) return
        val safeSize = size.coerceIn(0, data.size)
        if (safeSize <= 0) return
        val copy = data.copyOf(safeSize)
        synchronized(lock) {
            if (!running) return
            if (captureQueue.size >= MAX_CAPTURE_QUEUE) {
                captureQueue.removeFirst()
                captureDropped++
            }
            captureQueue.addLast(CapturedFrame(copy, safeSize, captureTsUs))
        }
    }

    private fun encodeLoop() {
        while (running) {
            try {
                encodeStep()
            } catch (t: Throwable) {
                AppLog.e(TAG, "编码循环异常：${t.message}")
            }
            try {
                Thread.sleep(2)
            } catch (ie: InterruptedException) {
                break
            }
        }
    }

    private fun encodeStep() {
        var enc = encoder ?: return
        if (enc.isBroken) {
            handleBroken(enc)
            return
        }
        synchronized(lock) {
            if (currentFrame == null) currentFrame = captureQueue.removeFirstOrNull()
        }
        val frame = currentFrame
        if (frame != null) {
            val pump = EncoderPump(
                drain = { drainOutputs(enc) },
                feedInput = {
                    val ok = enc.feed(frame.data, frame.size, frame.captureTsUs)
                    if (ok) currentFrame = null
                    ok
                },
            )
            pump.pump()
            if (enc.isBroken) handleBroken(enc)
        } else {
            drainOutputs(enc)
            if (enc.isBroken) handleBroken(enc)
        }
    }

    private fun drainOutputs(enc: AudioCodec) {
        while (true) {
            val out = enc.pollOutput() ?: break
            val payload = if (out.data.size == out.size) out.data else out.data.copyOf(out.size)
            val flags = if (enc.isAdpcm) Protocol.FLAG_ADPCM else 0
            val packet = session.buildAudioPacket(seq++, out.captureTimestampUs, flags, payload)
            if (udpPort.enqueueFanout(packet, packet.size)) {
                encodedFrames++
            } else {
                encodedDropped++
            }
        }
        backlogDropped = backlogBase + enc.outputBacklogDropped
    }

    private fun handleBroken(old: AudioCodec) {
        if (old !== encoder) return
        encoder = null
        try {
            old.release()
        } catch (_: Throwable) {
        }
        // stop() 并发时不再重建，避免新编码器在 stop 释放后赋值造成泄漏
        if (!running) return
        val wasAdpcm = old.isAdpcm
        if (!wasAdpcm && !rebuildAttempted) {
            rebuildAttempted = true
            codecRebuilds++
            backlogBase = backlogDropped
            val opus = OpusEncoder(format)
            if (opus.init()) {
                if (!running) {
                    try { opus.release() } catch (_: Throwable) {}
                    return
                }
                encoder = opus
                applyEncoderInfo(opus)
                AppLog.w(TAG, "编码器异常，已重建 Opus（第 ${codecRebuilds} 次）")
                return
            }
            opus.release()
            if (!running) return
        }
        if (!wasAdpcm) fallbackCount++
        codecRebuilds++
        backlogBase = backlogDropped
        val adpcm = AdpcmAudioCodec(format)
        adpcm.init()
        if (!running) {
            try { adpcm.release() } catch (_: Throwable) {}
            return
        }
        encoder = adpcm
        applyEncoderInfo(adpcm)
        AppLog.w(TAG, "编码器切换为 ADPCM 兜底")
    }

    fun stop() {
        running = false
        try {
            thread?.interrupt()
            thread?.join(500)
        } catch (_: InterruptedException) {
        } catch (_: Throwable) {
        }
        thread = null
        synchronized(lock) {
            captureQueue.clear()
            currentFrame = null
        }
        try {
            encoder?.release()
        } catch (_: Throwable) {
        }
        encoder = null
        AppLog.i(TAG, "源端管线已停止：编码帧=$encodedFrames 丢帧=$droppedFrames 编码=$codecName")
    }

    companion object {
        private const val TAG = "SourcePipeline"
        private const val MAX_CAPTURE_QUEUE = 16
        private const val ADPCM_BITRATE_KBPS = 384
        val DEFAULT_FORMAT = AudioCodec.Format(
            sampleRate = 48_000,
            channelCount = 2,
            bitrate = 256_000,
            frameDurationMs = 20,
        )
    }
}
