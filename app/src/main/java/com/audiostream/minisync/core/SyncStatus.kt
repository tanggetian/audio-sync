package com.audiostream.minisync.core

/** 引擎发布给 UI 的会话状态（不可变快照）。 */
data class SyncStatus(
    /** 当前角色（发送端 / 接收端）。 */
    val role: SyncRole = SyncRole.SOURCE,
    /** 会话是否处于运行或启动中；false 表示未启动/已停止/启动失败。 */
    val running: Boolean = false,
    /** 展示给 UI 的状态文案（如“未启动”“已启动”）。 */
    val stateText: String = "未启动",
    /** 附加提示或错误信息；为空表示无异常。 */
    val message: String = "",
    /** 源端：当前已接入的接收端数量。 */
    val receiverCount: Int = 0,
    /** 当前生效的目标延迟（毫秒），源端由自适应延迟控制器决策后下发。 */
    val delayMs: Int = 160,
    /** 码率估算（kbps）：源端为编码输出码率，接收端按编解码格式估算。 */
    val bitrateKbps: Int = 0,
    /** 编解码器名称（如 Opus / ADPCM）。 */
    val codecName: String = "",
    /** 源端：已编码发送的音频帧数。 */
    val sentFrames: Long = 0L,
    /** 源端：丢弃帧数（编码管线丢帧与 UDP 发送失败合计）。 */
    val droppedFrames: Long = 0L,
    /** 源端：本机发声接管状态文案。 */
    val takeoverStatus: String = "",
    /** 本机局域网 IPv4 地址。 */
    val localIp: String = "",
    /** 接收端：测得的往返时延 RTT（毫秒）。 */
    val rttMs: Long = 0L,
    /** 接收端：当前缓冲的待播放帧数。 */
    val bufferedFrames: Int = 0,
    /** 端到端延迟估算（毫秒）。 */
    val e2eLatencyMs: Long = 0L,
    /** 接收端：播放同步误差（毫秒，由平均绝对误差换算）。 */
    val syncErrorMs: Long = 0L,
    /** 接收端：已收到的音频帧数。 */
    val receivedFrames: Long = 0L,
    /** 接收端：已播放的音频帧数。 */
    val playedFrames: Long = 0L,
    /** 接收端：累计迟到帧数。 */
    val lateFrames: Long = 0L,
    /** 接收端：累计丢帧数。 */
    val lossFrames: Long = 0L,
    /** 接收端：累计欠载次数。 */
    val underruns: Long = 0L,
    /** 接收端：上报给源端的建议延迟（毫秒）。 */
    val suggestedDelayMs: Int = 0,
    /** 当前音频流是否为 ADPCM 编码（否则为 Opus）。 */
    val isAdpcm: Boolean = false,
)
