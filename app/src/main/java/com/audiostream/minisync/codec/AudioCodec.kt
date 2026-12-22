/**
 * 音频编解码契约：定义编码帧与格式数据结构，以及编码器的初始化、喂入、取出与释放流程。
 */
package com.audiostream.minisync.codec

/**
 * 音频编解码统一接口（纯逻辑接口，可在 JVM 单测中实现假编码器）。
 *
 * - Opus 编码器是流水线：feed 可能返回 false（输入槽不可用，调用方必须保留该帧重试），
 *   输出由 pollOutput 非阻塞取出，captureTimestampUs 来自 MediaCodec PTS（继承自输入）。
 * - ADPCM 兜底编码器同步完成编码，同样通过 feed/pollOutput 契约暴露。
 */
interface AudioCodec {
    /**
     * 单帧编码输出：编码负载及其对应的采集时间戳。
     */
    data class EncodedFrame(
        /** 编码后数据缓冲（容量可能大于有效负载，仅前 size 字节有效）。 */
        val data: ByteArray,
        /** 本帧有效负载字节数。 */
        val size: Int,
        /** 本帧包含的 PCM 采样点数（按每声道采样计）。 */
        val sampleCount: Int,
        /** 对应输入帧的采集时间戳（us，源时钟轴），供接收端调度播放。 */
        val captureTimestampUs: Long = 0L,
    )

    /**
     * 编解码格式描述：采样率、声道数、目标码率与帧时长。
     */
    data class Format(
        /** 采样率（Hz）。 */
        val sampleRate: Int,
        /** 声道数（1 为单声道，2 为立体声）。 */
        val channelCount: Int,
        /** 目标码率（bps）。 */
        val bitrate: Int,
        /** 单帧 PCM 时长（ms）。 */
        val frameDurationMs: Int,
    )

    /** 当前编解码器采用的格式。 */
    val format: Format

    /** true 表示输出为 ADPCM 帧（协议 flags bit0=1）。 */
    val isAdpcm: Boolean get() = false

    /** true 表示输出为无损 PCM 直通帧（协议 flags bit0=0 且 HelloAck audioFormat=PCM）。 */
    val isPcm: Boolean get() = false

    /** 本编码器单帧输出时长（毫秒）；ADPCM/Opus 默认 20ms，PCM 直通为 5ms 子帧。 */
    val frameDurationMs: Int get() = 20

    /** 初始化底层编解码器；true 表示就绪，失败后不应继续喂入。 */
    fun init(): Boolean

    /** 喂入一帧 PCM（size 字节）；false 表示未喂入，调用方可重试同一帧。 */
    fun feed(pcm: ByteArray, size: Int, captureTsUs: Long): Boolean

    /** 非阻塞取出一个编码输出；null 表示暂无输出（不丢帧）。 */
    fun pollOutput(): EncodedFrame?

    /** true 表示编解码器已发生故障，需要上层释放并重建。 */
    val isBroken: Boolean get() = false

    /** 输出队列满导致丢弃的最旧编码帧累计数（仅统计用途，默认 0）。 */
    val outputBacklogDropped: Long get() = 0L

    /** 释放底层编解码器资源并清空内部队列；应可重复调用。 */
    fun release()
}
