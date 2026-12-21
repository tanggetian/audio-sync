package com.audiostream.minisync.codec

/**
 * 音频编解码统一接口（纯逻辑接口，可在 JVM 单测中实现假编码器）。
 *
 * - Opus 编码器是流水线：feed 可能返回 false（输入槽不可用，调用方必须保留该帧重试），
 *   输出由 pollOutput 非阻塞取出，captureTimestampUs 来自 MediaCodec PTS（继承自输入）。
 * - ADPCM 兜底编码器同步完成编码，同样通过 feed/pollOutput 契约暴露。
 */
interface AudioCodec {
    data class EncodedFrame(
        val data: ByteArray,
        val size: Int,
        val sampleCount: Int,
        val captureTimestampUs: Long = 0L,
    )

    data class Format(
        val sampleRate: Int,
        val channelCount: Int,
        /** 目标码率（bps）。 */
        val bitrate: Int,
        val frameDurationMs: Int,
    )

    val format: Format

    /** true 表示输出为 ADPCM 帧（协议 flags bit0=1）。 */
    val isAdpcm: Boolean get() = false

    fun init(): Boolean

    /** 喂入一帧 PCM（size 字节）；false 表示未喂入，调用方可重试同一帧。 */
    fun feed(pcm: ByteArray, size: Int, captureTsUs: Long): Boolean

    /** 非阻塞取出一个编码输出；null 表示暂无输出（不丢帧）。 */
    fun pollOutput(): EncodedFrame?

    val isBroken: Boolean get() = false

    /** 输出队列满导致丢弃的最旧编码帧累计数（仅统计用途，默认 0）。 */
    val outputBacklogDropped: Long get() = 0L

    fun release()
}
