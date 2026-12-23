package com.audiostream.minisync.source

import com.audiostream.minisync.codec.AdpcmAudioCodec
import com.audiostream.minisync.codec.AudioCodec
import com.audiostream.minisync.codec.EncoderPump
import com.audiostream.minisync.codec.OpusEncoder
import com.audiostream.minisync.codec.RawPcmCodec
import com.audiostream.minisync.core.AppLog
import com.audiostream.minisync.core.AudioQuality
import com.audiostream.minisync.core.MonotonicClock
import com.audiostream.minisync.core.Protocol
import com.audiostream.minisync.core.SourceSession
import com.audiostream.minisync.transport.UdpPort

/**
 * 源端音频管线：采集帧 → 有界队列(16/无损 80 子帧) → 编码线程(1/2ms 循环) → EncoderPump → AUDIO 包 fanout。
 *
 * - 音质档位由 quality 指定：无损档使用 RawPcmCodec（5ms/960B 子帧，采集帧拆 4 帧，按 5ms 均匀喂入），
 *   其余档位优先 Opus（20ms 帧，码率取档位 opusBitrateBps），初始化失败自动回退 ADPCM；
 * - 输入槽不可用时保留当前帧重试，绝不丢帧；
 * - 运行中编码器 broken 时释放重建一次，再失败切 ADPCM（PCM 直通不会 broken）；
 * - 输出帧序号由本管线递增（每会话从 0），flags bit1 标记 PCM、bit0 标记 ADPCM。
 */
class SourcePipeline(
    private val session: SourceSession,
    private val udpPort: UdpPort,
    private val format: AudioCodec.Format = DEFAULT_FORMAT,
    private val quality: AudioQuality = AudioQuality.DEFAULT,
) {
    /** 采集帧拷贝及其采集时间戳（用于封装音频包时间轴）。 */
    private class CapturedFrame(val data: ByteArray, val size: Int, val captureTsUs: Long)

    // 保护采集队列与 currentFrame 槽位的互斥锁：采集线程写入，编码线程读取
    private val lock = Any()
    // 采集线程投递的有界帧队列（容量按编码格式：PCM 子帧 80 帧、其余 16 帧），满时丢最旧并计入 captureDropped
    private val captureQueue = ArrayDeque<CapturedFrame>()
    // 采集队列容量：PCM 5ms 子帧 200 帧/秒且调度抖动更敏感，放大到 80 帧（约 400ms 余量）；其他档 16 帧
    private val maxCaptureQueue = if (quality.isPcm) PCM_CAPTURE_QUEUE else MAX_CAPTURE_QUEUE
    // 编码线程当前处理的帧：输入槽不可用时保留重试，不丢帧
    private var currentFrame: CapturedFrame? = null
    // 最近一次向编码器喂入 PCM 子帧的时刻（us）；Long.MIN_VALUE 表示尚未喂入，用于 5ms 均匀节流
    private var lastPcmFeedUs: Long = Long.MIN_VALUE
    // 是否处于 PCM 积压追赶状态：队列超过高水位时加速排空，降到低水位后恢复均匀节流
    private var pcmCatchUp = false

    // 当前音频编码器（Opus 优先，失败/异常回退 ADPCM）；编码线程创建与替换，stop() 释放
    private var encoder: AudioCodec? = null
    // 输出音频包序号，每会话从 0 递增
    private var seq = 0L
    // 本会话是否已尝试过重建 Opus：只允许重建一次，再失败直接切 ADPCM
    private var rebuildAttempted = false
    // 切换/重建编码器时的输出积压丢弃计数基线，backlogDropped 按基线折算
    private var backlogBase = 0L

    // 编码线程运行标志与线程引用
    @Volatile private var running = false
    private var thread: Thread? = null

    // 以下为跨线程读取的编码信息与统计字段（@Volatile 保证可见性）
    @Volatile var codecName: String = "Opus"
        private set
    @Volatile var bitrateKbps: Int = format.bitrate / 1000
        private set
    // 当前编码器是否为 ADPCM（决定 AUDIO 包 flags 标记）
    @Volatile var isAdpcm: Boolean = false
        private set
    // 当前编码器输出是否为无损 PCM 直通（决定 AUDIO 包 FLAG_PCM 标记）
    @Volatile var isPcm: Boolean = false
        private set
    // 当前编码器单帧输出时长（ms）：PCM 直通 5ms，Opus/ADPCM 20ms
    @Volatile var frameDurationMs: Int = 20
        private set
    // 成功入队发送的编码帧数
    @Volatile var encodedFrames: Long = 0L
        private set
    // 发送队列拒收导致的编码帧丢弃数
    @Volatile var encodedDropped: Long = 0L
        private set
    // 采集队列满而被挤出丢弃的帧数
    @Volatile var captureDropped: Long = 0L
        private set
    // 编码器输出积压丢弃帧数（按切换基线与编码器内部计数折算）
    @Volatile var backlogDropped: Long = 0L
        private set
    // Opus 初始化失败或运行中异常而回退 ADPCM 的累计次数
    @Volatile var fallbackCount: Long = 0L
        private set
    // 编码器重建/切换的累计次数
    @Volatile var codecRebuilds: Long = 0L
        private set
    // 总丢帧数 = 采集队列丢弃 + 输出发送失败 + 编码积压丢弃
    val droppedFrames: Long get() = captureDropped + encodedDropped + backlogDropped

    /** 启动源端音频管线：重置统计与序号、创建初始编码器并启动高优先级编码线程。 */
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
            lastPcmFeedUs = Long.MIN_VALUE
            pcmCatchUp = false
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

    /** 按音质档位生成 Opus 编码格式：请求码率取档位 opusBitrateBps（缺省沿用 format.bitrate），帧长固定 20ms。 */
    private fun opusFormat(): AudioCodec.Format =
        format.copy(bitrate = quality.opusBitrateBps ?: format.bitrate, frameDurationMs = 20)

    /** 按音质档位创建初始编码器：无损档直通 PCM；否则优先 Opus，初始化失败则释放并回退到 ADPCM。 */
    private fun createInitialEncoder(): AudioCodec {
        if (quality.isPcm) {
            // 无损档：RawPcmCodec 每次产出 5ms/960B 子帧，码率按档位展示（1536kbps）
            val raw = RawPcmCodec(format.copy(bitrate = quality.bitrateKbps * 1000, frameDurationMs = 5))
            raw.init()
            applyEncoderInfo(raw)
            return raw
        }
        val opus = OpusEncoder(opusFormat())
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

    /** 按编码器实际类型刷新对外展示的编码名、码率、帧时长与 PCM/ADPCM 标记。 */
    private fun applyEncoderInfo(enc: AudioCodec) {
        isPcm = enc.isPcm
        frameDurationMs = enc.frameDurationMs
        when {
            enc.isPcm -> {
                codecName = "PCM"
                bitrateKbps = quality.bitrateKbps
                isAdpcm = false
            }
            enc is OpusEncoder -> {
                codecName = "Opus"
                // 取初始化回退后的实际码率，而非请求码率
                bitrateKbps = enc.activeBitrateBps / 1000
                isAdpcm = false
            }
            else -> {
                codecName = "ADPCM"
                bitrateKbps = ADPCM_BITRATE_KBPS
                isAdpcm = true
            }
        }
    }

    /** 采集线程投递一帧：PCM 档拆 4 个 5ms 子帧入队，非 PCM 档整帧入队；队满丢最旧并计数；未运行时忽略。 */
    fun onCapturedFrame(data: ByteArray, size: Int, captureTsUs: Long) {
        if (!running) return
        val safeSize = size.coerceIn(0, data.size)
        if (safeSize <= 0) return
        if (quality.isPcm) {
            // RawPcmCodec.feed 每次只消费前 960B 且不推算子帧时间戳，因此由管线负责拆分并逐个打戳
            val sub = RawPcmCodec.FRAME_BYTES
            // 单次采集帧最多对应一个采集周期（48kHz 立体声 16bit 20ms = 3840B）；不足 960B 的残片不产出子帧
            val maxBytes = format.sampleRate * format.frameDurationMs / 1000 * 4
            val count = minOf(safeSize, maxBytes) / sub
            if (count <= 0) return
            synchronized(lock) {
                if (!running) return
                for (i in 0 until count) {
                    if (captureQueue.size >= maxCaptureQueue) {
                        captureQueue.removeFirst()
                        captureDropped++
                    }
                    val chunk = data.copyOfRange(i * sub, (i + 1) * sub)
                    // 子帧时间戳按 5ms 步进：captureTsUs + i * 5000us，供接收端按子帧排程
                    captureQueue.addLast(CapturedFrame(chunk, sub, captureTsUs + i * PCM_SUBFRAME_US))
                }
            }
            return
        }
        val copy = data.copyOf(safeSize)
        synchronized(lock) {
            if (!running) return
            if (captureQueue.size >= maxCaptureQueue) {
                captureQueue.removeFirst()
                captureDropped++
            }
            captureQueue.addLast(CapturedFrame(copy, safeSize, captureTsUs))
        }
    }

    /** 编码线程主循环：约每 2ms 执行一步编码并排空输出，捕获异常保证线程存活。 */
    private fun encodeLoop() {
        while (running) {
            try {
                encodeStep()
            } catch (t: Throwable) {
                AppLog.e(TAG, "编码循环异常：${t.message}")
            }
            try {
                // PCM 档每秒 200 个 5ms 子帧，缩短休眠到 1ms 留足调度余量，避免采集队列积压丢帧
                Thread.sleep(if (quality.isPcm) 1L else 2L)
            } catch (ie: InterruptedException) {
                break
            }
        }
    }

    /**
     * 单步编码：检查编码器健康、取当前帧喂入 EncoderPump 并排空输出；输入槽不可用时保留当前帧重试。
     * 无损档按 5ms 间隔从采集队列逐个取子帧，避免每个 20ms 采集帧把 4 个子帧一次性突发发送；
     * 采集队列积压超过高水位时短暂加速排空，回到低水位后恢复均匀节流。
     */
    private fun encodeStep() {
        var enc = encoder ?: return
        if (enc.isBroken) {
            handleBroken(enc)
            return
        }
        if (quality.isPcm) {
            val nowUs = MonotonicClock.nowUs()
            synchronized(lock) {
                if (currentFrame == null) {
                    val backlog = captureQueue.size
                    if (backlog >= PCM_PACING_CATCHUP_QUEUE) pcmCatchUp = true
                    val allowed = if (pcmCatchUp) {
                        // 积压已达到追赶低水位后退出追赶，从当前时刻重新按 5ms 节流
                        if (backlog <= PCM_PACING_RESUME_QUEUE) pcmCatchUp = false
                        backlog > 0
                    } else {
                        backlog > 0 && (
                            lastPcmFeedUs == Long.MIN_VALUE ||
                                nowUs - lastPcmFeedUs >= PCM_SUBFRAME_US
                            )
                    }
                    if (allowed) {
                        currentFrame = captureQueue.removeFirstOrNull()
                        if (currentFrame != null) lastPcmFeedUs = nowUs
                    }
                }
            }
        } else {
            synchronized(lock) {
                if (currentFrame == null) currentFrame = captureQueue.removeFirstOrNull()
            }
        }
        val frame = currentFrame
        if (frame != null) {
            // EncoderPump 先排空输出再喂入输入；feedInput 返回 false 时 currentFrame 保留到下轮重试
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

    /** 排空编码器全部输出：封装为 AUDIO 包（递增序号、采集时间戳与 ADPCM 标志）并尝试扇出发送。 */
    private fun drainOutputs(enc: AudioCodec) {
        while (true) {
            val out = enc.pollOutput() ?: break
            val payload = if (out.data.size == out.size) out.data else out.data.copyOf(out.size)
            // flags bit1 标记 PCM、bit0 标记 ADPCM，供接收端选择解码方式
            val flags = when {
                enc.isPcm -> Protocol.FLAG_PCM
                enc.isAdpcm -> Protocol.FLAG_ADPCM
                else -> 0
            }
            val packet = session.buildAudioPacket(seq++, out.captureTimestampUs, flags, payload)
            // 发送队列拒收时计入 encodedDropped，不阻塞编码线程
            if (udpPort.enqueueFanout(packet, packet.size)) {
                encodedFrames++
            } else {
                encodedDropped++
            }
        }
        // 以编码器切换时的基线折算当前输出积压丢弃数
        backlogDropped = backlogBase + enc.outputBacklogDropped
    }

    /** 处理编码器异常：释放旧实例；Opus 首次异常先重建一次，仍失败或 ADPCM 异常则切换/重建 ADPCM 兜底。 */
    private fun handleBroken(old: AudioCodec) {
        if (old !== encoder) return
        encoder = null
        try {
            old.release()
        } catch (_: Throwable) {
        }
        // stop() 并发时不再重建，避免新编码器在 stop 释放后赋值造成泄漏
        if (!running) return
        // 仅 Opus 允许先尝试重建一次；ADPCM 异常直接重建 ADPCM 兜底
        val wasAdpcm = old.isAdpcm
        if (!wasAdpcm && !rebuildAttempted) {
            rebuildAttempted = true
            codecRebuilds++
            backlogBase = backlogDropped
            // 重建 Opus 时按当前音质档位的请求码率（而非默认 format.bitrate）
            val opus = OpusEncoder(opusFormat())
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

    /** 停止编码线程、清空采集队列并释放当前编码器。 */
    fun stop() {
        running = false
        try {
            thread?.interrupt()
            thread?.join(500)
        } catch (_: InterruptedException) {
        } catch (_: Throwable) {
        }
        thread = null
        // 清空尚未编码的采集帧与当前帧槽
        synchronized(lock) {
            captureQueue.clear()
            currentFrame = null
            lastPcmFeedUs = Long.MIN_VALUE
            pcmCatchUp = false
        }
        try {
            encoder?.release()
        } catch (_: Throwable) {
        }
        encoder = null
        AppLog.i(TAG, "源端管线已停止：编码帧=$encodedFrames 丢帧=$droppedFrames 编码=$codecName")
    }

    /** 日志 TAG、采集队列容量、ADPCM 展示码率与默认音频格式。 */
    companion object {
        private const val TAG = "SourcePipeline"
        // 采集帧队列默认容量上限（20ms 档 16 帧 = 320ms），超出时丢弃最旧帧
        private const val MAX_CAPTURE_QUEUE = 16
        // PCM 5ms 子帧采集队列上限（80 子帧 = 400ms），吸收源端编码/调度抖动，避免丢帧造成听感卡顿
        private const val PCM_CAPTURE_QUEUE = 80
        // ADPCM 兜底编码的展示码率（kbps）
        private const val ADPCM_BITRATE_KBPS = 384
        // PCM 子帧时间戳步进（us）：一个 20ms 采集帧拆为 4 个 5ms 子帧
        private const val PCM_SUBFRAME_US = 5_000L
        // PCM 均匀发送：采集队列积压达到 12 帧（约 60ms）时进入追赶，降到 4 帧（约 20ms）后恢复 5ms 节流
        private const val PCM_PACING_CATCHUP_QUEUE = 12
        private const val PCM_PACING_RESUME_QUEUE = 4
        // 默认音频格式：固定采样率、立体声、帧长与 Opus 目标码率（与协议一致）
        val DEFAULT_FORMAT = AudioCodec.Format(
            sampleRate = 48_000,
            channelCount = 2,
            bitrate = 256_000,
            frameDurationMs = 20,
        )
    }
}
