package com.audiostream.minisync.playback

import android.media.AudioAttributes
import com.audiostream.minisync.codec.AdpcmDecoder
import com.audiostream.minisync.codec.OpusDecoder
import com.audiostream.minisync.core.AppLog
import com.audiostream.minisync.core.MonotonicClock
import com.audiostream.minisync.core.Protocol
import com.audiostream.minisync.core.ReceiverSession
import com.audiostream.minisync.sync.JitterBuffer
import com.audiostream.minisync.sync.PlaybackScheduler
import com.audiostream.minisync.sync.PlaybackTimeline

/**
 * 接收端播放管线（4ms 循环）：
 * 抖动缓冲 → 提前 30ms 解码（Opus 非阻塞喂入 / ADPCM 同步解码）→ readyQueue(8)
 * → 到期提交给 AudioPlayer（15ms 节流、队列>=2 等待、迟到>80ms 丢弃）
 * → 漂移校正速率（contentLag vs D - sinkLatency）。
 *
 * 欠载：连续空档 >=20ms 只记一次 underrun 并每 20ms 补静音帧；
 * 看门狗：解码器/播放器异常按 5s 内最多 2 次重建，超限报错并 500ms 退避。
 */
class ReceiverPlayback(
    private val receiver: ReceiverSession,
    private val onError: (String) -> Unit = {},
    private val outputLatencyProvider: () -> Int = { 0 },
) {
    private class ReadyFrame(val pcm: ByteArray, val size: Int, val captureTsUs: Long)

    private val readyQueue = ArrayDeque<ReadyFrame>()
    private val silenceFrame = ByteArray(FRAME_BYTES)

    private val scheduler = PlaybackScheduler()
    private val adpcmDecoder = AdpcmDecoder(SAMPLE_RATE)
    private var decoder: OpusDecoder? = null
    private var player: AudioPlayer? = null
    private var pendingFeedFrame: JitterBuffer.Frame? = null

    @Volatile private var running = false
    private var thread: Thread? = null

    private var hasStarted = false
    private var inUnderrun = false
    private var lastSubmitUs = 0L
    private var lastGeneration = -1
    private var canPlayLast = false
    private var sinkLatencyUs = 0L
    private var lastSinkUpdateUs = 0L
    private var decoderBackoffUntilUs = 0L
    private var playerBackoffUntilUs = 0L
    private val decoderRebuilds = ArrayDeque<Long>()
    private val playerRebuilds = ArrayDeque<Long>()
    private var lastReportedError = ""
    private var lastBackpressureFrame: ReadyFrame? = null
    private var lastDecoderBacklogDrops = 0L
    private var lastPlayerDrops = 0L
    private var lastJitterOverflowDrops = 0L

    fun averageAbsErrorUs(): Long = scheduler.averageAbsErrorUs()

    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "ReceiverPlayback").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun loop() {
        while (running) {
            val now = MonotonicClock.nowUs()
            try {
                tick(now)
            } catch (t: Throwable) {
                AppLog.e(TAG, "播放循环异常：${t.message}")
                reportError("播放异常：${t.message}")
            }
            try {
                Thread.sleep(4)
            } catch (ie: InterruptedException) {
                break
            }
        }
    }

    private fun tick(now: Long) {
        if (!receiver.canPlay()) {
            if (canPlayLast) {
                val snap = receiver.snapshot()
                resetPlaybackState(snap.sessionGeneration)
                canPlayLast = false
            }
            return
        }
        canPlayLast = true

        val snap = receiver.snapshot()
        if (snap.sessionGeneration != lastGeneration) {
            resetPlaybackState(snap.sessionGeneration)
        }

        val p = ensurePlayer(now) ?: return

        if (now - lastSinkUpdateUs >= SINK_LATENCY_REFRESH_US) {
            lastSinkUpdateUs = now
            sinkLatencyUs = p.outputLatencyMs().coerceIn(0, MAX_OUTPUT_LATENCY_MS) * 1000L
            receiver.noteSinkLatencyUs(sinkLatencyUs)
        }
        syncOverflowCounters(p)

        if (receiver.consumeFastAlign()) {
            receiver.discardExpired(now, sinkLatencyUs)
            readyQueue.clear()
            pendingFeedFrame = null
            p.clearPending()
            p.resetResampler()
        }

        // 1) 排空解码器已产出的 PCM
        val decNow = decoder
        if (decNow != null) {
            if (decNow.isBroken()) {
                ensureDecoder(now)
            } else {
                drainDecoderOutputs(decNow)
            }
        }

        // 2) 提前解码：队首到达解码触发时刻才 pollDueFrame
        if (pendingFeedFrame == null) {
            val head = receiver.peekFrame()
            if (head != null) {
                val offset = receiver.offsetUs()
                val delay = receiver.delayUs()
                val ideal = PlaybackTimeline.idealPlayUs(head.captureTsUs, offset, delay, sinkLatencyUs)
                if (now >= PlaybackTimeline.decodeTriggerUs(ideal)) {
                    val frame = receiver.pollDueFrame(now, sinkLatencyUs)
                    if (frame != null) {
                        if ((frame.flags and Protocol.FLAG_ADPCM) != 0) {
                            try {
                                val pcm = adpcmDecoder.decode(frame.data, frame.data.size)
                                if (pcm != null && pcm.isNotEmpty()) {
                                    enqueueReady(pcm, pcm.size, frame.captureTsUs)
                                }
                            } catch (t: Throwable) {
                                AppLog.w(TAG, "ADPCM 解码异常：${t.message}")
                            }
                        } else {
                            pendingFeedFrame = frame
                        }
                    }
                }
            }
        }

        // 3) 喂入 Opus 解码器（输入槽不可用时保留重试）
        val pending = pendingFeedFrame
        if (pending != null) {
            val offset = receiver.offsetUs()
            val delay = receiver.delayUs()
            val ideal = PlaybackTimeline.idealPlayUs(pending.captureTsUs, offset, delay, sinkLatencyUs)
            if (PlaybackTimeline.isLate(now, ideal, PlaybackTimeline.MAX_LATE_US)) {
                pendingFeedFrame = null
                receiver.notePlaybackLateDrop()
            } else {
                val d = ensureDecoder(now)
                if (d != null) {
                    val fed = try {
                        d.feed(pending.data, pending.data.size, pending.captureTsUs)
                    } catch (t: Throwable) {
                        AppLog.w(TAG, "Opus feed 异常：${t.message}")
                        false
                    }
                    if (fed) {
                        pendingFeedFrame = null
                        if (!d.isBroken()) {
                            drainDecoderOutputs(d)
                        }
                    }
                    if (d.isBroken()) {
                        ensureDecoder(now)
                    }
                }
            }
        }

        // 4) 到期提交
        if (readyQueue.isNotEmpty()) {
            while (readyQueue.isNotEmpty()) {
                val rf = readyQueue.first()
                val offset = receiver.offsetUs()
                val delay = receiver.delayUs()
                val idealSubmit = PlaybackTimeline.idealPlayUs(rf.captureTsUs, offset, delay, sinkLatencyUs)
                if (now > idealSubmit + PlaybackTimeline.MAX_LATE_US) {
                    readyQueue.removeFirst()
                    receiver.notePlaybackLateDrop()
                    continue
                }
                if (now < idealSubmit) break
                if (now - lastSubmitUs < MIN_SUBMIT_INTERVAL_US) break
                if (p.queueDepth() >= 2) {
                    if (lastBackpressureFrame !== rf) {
                        lastBackpressureFrame = rf
                        scheduler.reportSinkBackpressure()
                    }
                    break
                }
                val contentLagUs = (now + offset) - rf.captureTsUs
                val rate = scheduler.computeRate(contentLagUs, delay - sinkLatencyUs)
                if (p.submit(rf.pcm, rf.size, rate)) {
                    receiver.noteFramePlayed()
                }
                readyQueue.removeFirst()
                scheduler.onSubmitted(now - idealSubmit)
                lastSubmitUs = now
                hasStarted = true
                inUnderrun = false
                break
            }
        }

        // 5) 欠载检测与静音补帧
        if (hasStarted && readyQueue.isEmpty() && pendingFeedFrame == null) {
            val head = receiver.peekFrame()
            var nextNotDue = true
            if (head != null) {
                val ideal = PlaybackTimeline.idealPlayUs(
                    head.captureTsUs, receiver.offsetUs(), receiver.delayUs(), sinkLatencyUs,
                )
                nextNotDue = now < PlaybackTimeline.decodeTriggerUs(ideal)
            }
            if (nextNotDue && now - lastSubmitUs >= UNDERRUN_SILENCE_INTERVAL_US) {
                if (!inUnderrun) {
                    receiver.noteUnderrun()
                    scheduler.reportSinkUnderrun()
                    inUnderrun = true
                }
                p.submit(silenceFrame, silenceFrame.size, 1.0f)
                lastSubmitUs = now
            }
        }
    }

    private fun drainDecoderOutputs(d: OpusDecoder) {
        val outs = try {
            d.drainAvailable()
        } catch (t: Throwable) {
            AppLog.w(TAG, "Opus drain 异常：${t.message}")
            emptyList()
        }
        for (o in outs) {
            if (o.size <= 0 || o.data.isEmpty()) continue
            enqueueReady(o.data, o.size, o.captureTimestampUs)
        }
    }

    private fun enqueueReady(pcm: ByteArray, size: Int, captureTsUs: Long) {
        val safeSize = size.coerceIn(0, pcm.size)
        if (safeSize <= 0) return
        val copy = if (safeSize == pcm.size) pcm else pcm.copyOf(safeSize)
        if (readyQueue.size >= READY_QUEUE_CAPACITY) {
            readyQueue.removeFirst()
            receiver.notePlaybackOverflowDrop()
        }
        readyQueue.addLast(ReadyFrame(copy, copy.size, captureTsUs))
    }

    private fun ensureDecoder(now: Long): OpusDecoder? {
        val cur = decoder
        if (cur != null && !cur.isBroken()) return cur
        if (cur != null) {
            decoder = null
            try { cur.release() } catch (_: Throwable) {}
            lastDecoderBacklogDrops = 0L
            prune(decoderRebuilds, now)
            if (decoderRebuilds.size >= MAX_REBUILDS) {
                decoderBackoffUntilUs = now + REBUILD_BACKOFF_US
                reportError("Opus 解码器异常，重试中")
                return null
            }
            decoderRebuilds.addLast(now)
        }
        if (now < decoderBackoffUntilUs) return null
        val d = OpusDecoder(SAMPLE_RATE, CHANNELS)
        if (d.init()) {
            decoder = d
            lastDecoderBacklogDrops = d.outputBacklogDropped
            reportError("")
            return d
        }
        try { d.release() } catch (_: Throwable) {}
        prune(decoderRebuilds, now)
        if (decoderRebuilds.size < MAX_REBUILDS) decoderRebuilds.addLast(now)
        decoderBackoffUntilUs = now + REBUILD_BACKOFF_US
        reportError("Opus 解码器初始化失败")
        return null
    }

    private fun ensurePlayer(now: Long): AudioPlayer? {
        val cur = player
        if (cur != null && cur.isRunning()) return cur
        if (cur != null) {
            AppLog.w(TAG, "AudioPlayer 已停止，重建")
            try { cur.stop() } catch (_: Throwable) {}
            player = null
            lastPlayerDrops = 0L
            prune(playerRebuilds, now)
            if (playerRebuilds.size >= MAX_REBUILDS) {
                playerBackoffUntilUs = now + REBUILD_BACKOFF_US
                reportError("音频播放器异常，重试中")
                return null
            }
            playerRebuilds.addLast(now)
        }
        if (now < playerBackoffUntilUs) return null
        val p = AudioPlayer(
            sampleRate = SAMPLE_RATE,
            channelCount = CHANNELS,
            frameDurationMs = FRAME_DURATION_MS,
            usage = AudioAttributes.USAGE_MEDIA,
            contentType = AudioAttributes.CONTENT_TYPE_MUSIC,
            outputLatencyHintMs = outputLatencyProvider(),
        )
        val ok = p.init()
        if (ok) p.start()
        if (!ok || !p.isRunning()) {
            try { p.stop() } catch (_: Throwable) {}
            prune(playerRebuilds, now)
            if (playerRebuilds.size >= MAX_REBUILDS) {
                reportError("音频播放器异常，重试中")
            } else {
                playerRebuilds.addLast(now)
                reportError("音频播放器启动失败")
            }
            playerBackoffUntilUs = now + REBUILD_BACKOFF_US
            return null
        }
        player = p
        sinkLatencyUs = p.outputLatencyMs().coerceIn(0, MAX_OUTPUT_LATENCY_MS) * 1000L
        lastSinkUpdateUs = now
        receiver.noteSinkLatencyUs(sinkLatencyUs)
        lastPlayerDrops = p.droppedFrames.get()
        reportError("")
        return p
    }

    private fun resetPlaybackState(gen: Int) {
        val p = player
        try {
            p?.clearPending()
            p?.resetResampler()
        } catch (_: Throwable) {
        }
        scheduler.reset()
        readyQueue.clear()
        pendingFeedFrame = null
        lastBackpressureFrame = null
        hasStarted = false
        inUnderrun = false
        lastSubmitUs = 0L
        adpcmDecoder.reset()
        val old = decoder
        decoder = null
        try { old?.release() } catch (_: Throwable) {}
        decoderRebuilds.clear()
        decoderBackoffUntilUs = 0L
        lastDecoderBacklogDrops = 0L
        lastPlayerDrops = p?.droppedFrames?.get() ?: 0L
        // 启动前缓冲溢出不追溯计入（只统计开始播放后的新增丢弃）
        lastJitterOverflowDrops = receiver.jitterOverflowDrops()
        lastGeneration = gen
        reportError("")
    }

    private fun syncOverflowCounters(p: AudioPlayer) {
        val curJit = receiver.jitterOverflowDrops()
        if (curJit > lastJitterOverflowDrops) {
            val delta = (curJit - lastJitterOverflowDrops).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            receiver.notePlaybackOverflowDrop(delta)
            lastJitterOverflowDrops = curJit
        }
        val d = decoder
        if (d != null) {
            val curDec = d.outputBacklogDropped
            if (curDec > lastDecoderBacklogDrops) {
                val delta = (curDec - lastDecoderBacklogDrops).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                receiver.notePlaybackOverflowDrop(delta)
                lastDecoderBacklogDrops = curDec
            }
        }
        val curPlayer = p.droppedFrames.get()
        if (curPlayer > lastPlayerDrops) {
            val delta = (curPlayer - lastPlayerDrops).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            receiver.notePlaybackOverflowDrop(delta)
            lastPlayerDrops = curPlayer
        }
    }

    private fun prune(q: ArrayDeque<Long>, now: Long) {
        while (q.isNotEmpty() && now - q.first() > REBUILD_WINDOW_US) {
            q.removeFirst()
        }
    }

    private fun reportError(message: String) {
        if (message == lastReportedError) return
        lastReportedError = message
        try {
            onError(message)
        } catch (_: Throwable) {
        }
    }

    fun stop() {
        running = false
        try {
            thread?.interrupt()
            thread?.join(1000)
        } catch (_: InterruptedException) {
        } catch (_: Throwable) {
        }
        thread = null
        val p = player
        player = null
        try { p?.stop() } catch (_: Throwable) {}
        val d = decoder
        decoder = null
        try { d?.release() } catch (_: Throwable) {}
        readyQueue.clear()
        pendingFeedFrame = null
        lastBackpressureFrame = null
        lastDecoderBacklogDrops = 0L
        lastPlayerDrops = 0L
        adpcmDecoder.reset()
        hasStarted = false
        inUnderrun = false
    }

    companion object {
        private const val TAG = "ReceiverPlayback"
        private const val SAMPLE_RATE = 48_000
        private const val CHANNELS = 2
        private const val FRAME_DURATION_MS = 20
        private const val FRAME_BYTES = SAMPLE_RATE * FRAME_DURATION_MS / 1000 * 2 * CHANNELS
        private const val READY_QUEUE_CAPACITY = 8
        private const val MIN_SUBMIT_INTERVAL_US = 15_000L
        private const val UNDERRUN_SILENCE_INTERVAL_US = 20_000L
        private const val SINK_LATENCY_REFRESH_US = 1_000_000L
        private const val MAX_OUTPUT_LATENCY_MS = 60
        private const val MAX_REBUILDS = 2
        private const val REBUILD_WINDOW_US = 5_000_000L
        private const val REBUILD_BACKOFF_US = 500_000L
    }
}
