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
    /** 已解码待提交帧：PCM 数据、有效字节数与采集时间戳（用于推算提交/播放时刻）。 */
    private class ReadyFrame(val pcm: ByteArray, val size: Int, val captureTsUs: Long)

    // 已解码待提交帧队列（容量 READY_QUEUE_CAPACITY）：按序提交，满时丢最旧并计入溢出
    private val readyQueue = ArrayDeque<ReadyFrame>()
    // 预分配的静音帧：欠载期间用于补静音，避免重复分配
    private val silenceFrame = ByteArray(FRAME_BYTES)

    // 漂移/误差调度器：按内容滞后与目标延迟计算变速倍率，并记录提交偏差/背压/欠载
    private val scheduler = PlaybackScheduler()
    // ADPCM 解码器（同步解码，在播放循环线程内直接使用）
    private val adpcmDecoder = AdpcmDecoder(SAMPLE_RATE)
    // Opus 异步解码器：由看门狗在缺失/异常时重建，可空
    private var decoder: OpusDecoder? = null
    // 底层播放器：由看门狗按需初始化/重建，可空
    private var player: AudioPlayer? = null
    // 已从抖动缓冲取出但尚未成功喂入 Opus 解码器的帧（输入槽忙时保留到下一轮重试）
    private var pendingFeedFrame: JitterBuffer.Frame? = null

    // 播放线程运行标志与线程引用；播放循环周期 4ms
    @Volatile private var running = false
    private var thread: Thread? = null

    // 当前会话是否已提交过首帧：首帧之前不判定欠载
    private var hasStarted = false
    // 是否处于欠载状态：每次连续空档只上报一次 underrun，恢复提交后清零
    private var inUnderrun = false
    // 上次提交帧（含欠载补静音帧）的时刻，用于提交节流与补帧间隔判断
    private var lastSubmitUs = 0L
    // 已同步的会话代际；快照代际变化说明接收会话重启，需要整体重置播放状态
    private var lastGeneration = -1
    // 上一轮 canPlay() 的结果：用于检测 可播放→不可播放 的边沿并复位状态
    private var canPlayLast = false
    // 输出端延迟估计（微秒），定期从 AudioPlayer 刷新并上报给接收会话
    private var sinkLatencyUs = 0L
    // 上次刷新输出端延迟估计的时刻
    private var lastSinkUpdateUs = 0L
    // Opus 解码器重建退避截止时刻（超过重建限额或初始化失败后进入退避）
    private var decoderBackoffUntilUs = 0L
    // AudioPlayer 重建退避截止时刻
    private var playerBackoffUntilUs = 0L
    // 解码器重建时间窗口记录，用于限制 REBUILD_WINDOW_US 内的重建次数
    private val decoderRebuilds = ArrayDeque<Long>()
    // AudioPlayer 重建时间窗口记录
    private val playerRebuilds = ArrayDeque<Long>()
    // 上次已上报的错误文案：相同内容不重复回调 onError
    private var lastReportedError = ""
    // 上次触发背压上报的队首帧：同一帧只上报一次，避免重复计数
    private var lastBackpressureFrame: ReadyFrame? = null
    // 解码器输出积压丢弃累计值的上次快照
    private var lastDecoderBacklogDrops = 0L
    // AudioPlayer 队列丢弃帧累计值的上次快照
    private var lastPlayerDrops = 0L
    // 抖动缓冲溢出丢弃累计值的上次快照（只统计开始播放后的新增丢弃）
    private var lastJitterOverflowDrops = 0L

    /** 返回调度器统计的平均绝对同步误差（微秒）。 */
    fun averageAbsErrorUs(): Long = scheduler.averageAbsErrorUs()

    /** 启动高优先级播放循环线程；已运行时幂等返回。 */
    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "ReceiverPlayback").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    /** 播放循环：按 4ms 周期执行 tick，异常时记录并上报错误但保持循环。 */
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

    /**
     * 单轮播放调度：同步会话代际与输出延迟 → 快速对齐清理 → 排空解码输出 →
     * 提前解码（ADPCM 同步 / Opus 异步）→ 到期提交并做漂移校正 → 欠载检测与静音补帧。
     */
    private fun tick(now: Long) {
        // 尚不可播放（同步/缓冲未就绪）：处理从可播放变为不可播放的边沿并重置播放状态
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
        // 会话代际变化：清空播放侧状态，避免跨会话串帧
        if (snap.sessionGeneration != lastGeneration) {
            resetPlaybackState(snap.sessionGeneration)
        }

        // 确保播放器可用（缺失/停止时按看门狗重建），重建失败则本轮跳过
        val p = ensurePlayer(now) ?: return

        // 低频刷新输出延迟估计并上报接收会话，用于时间轴与漂移校正
        if (now - lastSinkUpdateUs >= SINK_LATENCY_REFRESH_US) {
            lastSinkUpdateUs = now
            sinkLatencyUs = p.outputLatencyMs().coerceIn(0, MAX_OUTPUT_LATENCY_MS) * 1000L
            receiver.noteSinkLatencyUs(sinkLatencyUs)
        }
        // 将抖动缓冲/解码器/播放器的新增丢弃量同步到接收会话统计
        syncOverflowCounters(p)

        // 快速对齐请求：丢弃过期帧并清空本地解码/待提交/播放队列及重采样器
        if (receiver.consumeFastAlign()) {
            receiver.discardExpired(now, sinkLatencyUs)
            readyQueue.clear()
            pendingFeedFrame = null
            p.clearPending()
            p.resetResampler()
        }

        // 1) 排空解码器已产出的 PCM
        // 解码器异常时交给看门狗处理，正常则把已解码输出排空到 readyQueue
        val decNow = decoder
        if (decNow != null) {
            if (decNow.isBroken()) {
                ensureDecoder(now)
            } else {
                drainDecoderOutputs(decNow)
            }
        }

        // 2) 提前解码：队首到达解码触发时刻才 pollDueFrame
        // 同一时刻只保留一个待喂帧；队首到达解码触发时刻后才从抖动缓冲取帧
        if (pendingFeedFrame == null) {
            val head = receiver.peekFrame()
            if (head != null) {
                val offset = receiver.offsetUs()
                val delay = receiver.delayUs()
                val ideal = PlaybackTimeline.idealPlayUs(head.captureTsUs, offset, delay, sinkLatencyUs)
                if (now >= PlaybackTimeline.decodeTriggerUs(ideal)) {
                    // 从抖动缓冲取出已到期帧：ADPCM 直接同步解码入队，Opus 留给异步喂入
                    val frame = receiver.pollDueFrame(now, sinkLatencyUs)
                    if (frame != null) {
                        // 协议 flags bit0 标记 ADPCM 编码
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
        // 超迟到上限直接丢弃并计迟到；否则确保解码器可用后尝试喂入，输入槽忙则保留重试
        val pending = pendingFeedFrame
        if (pending != null) {
            val offset = receiver.offsetUs()
            val delay = receiver.delayUs()
            val ideal = PlaybackTimeline.idealPlayUs(pending.captureTsUs, offset, delay, sinkLatencyUs)
            // 迟到超过上限：不再解码过期内容，计入播放迟到
            if (PlaybackTimeline.isLate(now, ideal, PlaybackTimeline.MAX_LATE_US)) {
                pendingFeedFrame = null
                receiver.notePlaybackLateDrop()
            } else {
                val d = ensureDecoder(now)
                if (d != null) {
                    // feed 成功才清空待喂帧，并立即排空解码器随即产出的 PCM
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
        // 仅处理队首：迟到丢弃、未到期停止；满足节流与背压条件后提交，并更新漂移速率
        if (readyQueue.isNotEmpty()) {
            while (readyQueue.isNotEmpty()) {
                val rf = readyQueue.first()
                val offset = receiver.offsetUs()
                val delay = receiver.delayUs()
                val idealSubmit = PlaybackTimeline.idealPlayUs(rf.captureTsUs, offset, delay, sinkLatencyUs)
                // 队首已超出迟到上限：丢弃并计入迟到帧
                if (now > idealSubmit + PlaybackTimeline.MAX_LATE_US) {
                    readyQueue.removeFirst()
                    receiver.notePlaybackLateDrop()
                    continue
                }
                // 未到应播放时刻，保留队首等待下一轮
                if (now < idealSubmit) break
                // 提交节流：控制最小提交间隔，避免瞬时批量写入 AudioTrack
                if (now - lastSubmitUs < MIN_SUBMIT_INTERVAL_US) break
                // 播放器队列已有积压时暂停提交并上报背压（同一帧只报一次）
                if (p.queueDepth() >= 2) {
                    if (lastBackpressureFrame !== rf) {
                        lastBackpressureFrame = rf
                        scheduler.reportSinkBackpressure()
                    }
                    break
                }
                // 计算实际内容滞后并按目标延迟（延迟 D - 输出延迟）求漂移校正速率
                val contentLagUs = (now + offset) - rf.captureTsUs
                val rate = scheduler.computeRate(contentLagUs, delay - sinkLatencyUs)
                // 提交成功后累加已播放帧，随后推进提交时间戳并清零欠载标记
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
        // 已开播但无可提交帧且下一帧尚未到解码时刻：按补帧间隔持续补静音，连续空档只上报一次 underrun
        if (hasStarted && readyQueue.isEmpty() && pendingFeedFrame == null) {
            val head = receiver.peekFrame()
            var nextNotDue = true
            if (head != null) {
                val ideal = PlaybackTimeline.idealPlayUs(
                    head.captureTsUs, receiver.offsetUs(), receiver.delayUs(), sinkLatencyUs,
                )
                nextNotDue = now < PlaybackTimeline.decodeTriggerUs(ideal)
            }
            // 到达补静音间隔：首次进入欠载时计数并通知调度器，之后按间隔补静音帧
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

    /** 排空 Opus 解码器当前可用的 PCM 输出并逐个入 readyQueue，异常时仅记日志返回空。 */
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

    /** 已解码 PCM 入 readyQueue：队列满时丢最旧帧并计入溢出丢弃；空数据直接忽略。 */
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

    /** 获取可用的 Opus 解码器：损坏/缺失时按看门狗限额重建，超限或失败进入退避并上报错误。 */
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

    /** 获取正在运行的 AudioPlayer：缺失或已停止时重建并按看门狗限额退避，失败上报错误。 */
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

    /** 会话切换/不可播放/快速对齐时重置播放侧全部状态，并将各类丢弃计数快照对齐当前值。 */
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

    /** 将抖动缓冲、解码器输出积压、播放器队列三处新增丢弃量累加到接收会话的播放溢出统计。 */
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

    /** 移除重建时间窗口中已过期的记录，只保留最近 REBUILD_WINDOW_US 内的重建时间。 */
    private fun prune(q: ArrayDeque<Long>, now: Long) {
        while (q.isNotEmpty() && now - q.first() > REBUILD_WINDOW_US) {
            q.removeFirst()
        }
    }

    /** 上报错误文案（与上次相同则跳过），回调异常被吞掉以免影响播放循环。 */
    private fun reportError(message: String) {
        if (message == lastReportedError) return
        lastReportedError = message
        try {
            onError(message)
        } catch (_: Throwable) {
        }
    }

    /** 停止播放线程、释放播放器与解码器并清空所有缓冲及状态。 */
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

    /** 播放参数、队列容量、节流/欠载/看门狗阈值常量。 */
    companion object {
        private const val TAG = "ReceiverPlayback"
        // 输出采样率（与协议时间轴一致）
        private const val SAMPLE_RATE = 48_000
        // 输出声道数（立体声）
        private const val CHANNELS = 2
        // 单帧时长（毫秒），与源端帧长一致
        private const val FRAME_DURATION_MS = 20
        // 单帧 PCM 字节数：采样率 × 帧时长 × 2 字节 × 声道数
        private const val FRAME_BYTES = SAMPLE_RATE * FRAME_DURATION_MS / 1000 * 2 * CHANNELS
        // 已解码待提交队列容量（帧），超出丢最旧并计溢出
        private const val READY_QUEUE_CAPACITY = 8
        // 相邻两次提交的最小间隔（微秒），用于提交节流
        private const val MIN_SUBMIT_INTERVAL_US = 15_000L
        // 欠载期间静音补帧的提交间隔（微秒）
        private const val UNDERRUN_SILENCE_INTERVAL_US = 20_000L
        // 输出端延迟估计的刷新周期（微秒）
        private const val SINK_LATENCY_REFRESH_US = 1_000_000L
        // 输出延迟夹取上限（毫秒）
        private const val MAX_OUTPUT_LATENCY_MS = 60
        // 重建窗口内允许的最大重建次数
        private const val MAX_REBUILDS = 2
        // 看门狗统计重建次数的时间窗口（微秒）
        private const val REBUILD_WINDOW_US = 5_000_000L
        // 超限/失败后的重建退避时长（微秒）
        private const val REBUILD_BACKOFF_US = 500_000L
    }
}
