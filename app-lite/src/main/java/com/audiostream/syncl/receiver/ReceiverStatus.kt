package com.audiostream.syncl.receiver

import com.audiostream.minisync.core.Protocol
import com.audiostream.minisync.core.TransportMode
import com.audiostream.minisync.core.TransportPolicy

/** 接收引擎发布给界面与通知的状态快照（不可变）。 */
data class ReceiverStatus(
    /** 是否处于运行或启动中；false 表示未启动/已停止/启动失败。 */
    val running: Boolean = false,
    /** 展示给界面的状态文案（未启动 / 连接中 / 已连接 · 同步中 / 重连中 / 启动失败）。 */
    val stateText: String = "未启动",
    /** 附加提示或错误信息；空串表示无异常。 */
    val message: String = "",
    /** 源端主机地址。 */
    val host: String = "",
    /** 源端音频端口。 */
    val port: Int = Protocol.AUDIO_PORT,
    /** 本机局域网 IPv4 地址。 */
    val localIp: String = "",
    /** 当前会话延迟 D（ms）。 */
    val delayMs: Int = 160,
    /** 协商码率（kbps）；ADPCM 兜底时展示 384。 */
    val bitrateKbps: Int = 0,
    /** 当前编解码格式名称（PCM / ADPCM / Opus）。 */
    val codecName: String = "",
    /** 单帧时长（ms）：无损 PCM 为 5，其余为 20。 */
    val frameDurationMs: Int = 20,
    /** 当前音频流是否为无损 PCM 直通。 */
    val isPcm: Boolean = false,
    /** 当前音频流是否为 ADPCM 兜底。 */
    val isAdpcm: Boolean = false,
    /** 协商传输策略（自动/组播/单播）。 */
    val transportPolicy: TransportPolicy = TransportPolicy.AUTO,
    /** 当前生效的传输方式（单播/组播）。 */
    val transportMode: TransportMode = TransportMode.UNICAST,
    /** 协商的组播组地址（形如 "239.255.x.y"）；未启用时为空串。 */
    val multicastGroup: String = "",
    /** 协商的组播端口；未启用时为 0。 */
    val multicastPort: Int = 0,
    /** 到源端的往返时延 RTT（ms）。 */
    val rttMs: Long = 0L,
    /** 抖动缓冲当前待播放帧数。 */
    val bufferedFrames: Int = 0,
    /** 端到端延迟估算（ms，已连接时等于当前 D）。 */
    val e2eLatencyMs: Long = 0L,
    /** 播放同步误差（ms，平均绝对调度误差）。 */
    val syncErrorMs: Long = 0L,
    /** 已收到的音频帧数。 */
    val receivedFrames: Long = 0L,
    /** 已提交播放的音频帧数。 */
    val playedFrames: Long = 0L,
    /** 累计迟到帧数。 */
    val lateFrames: Long = 0L,
    /** 累计丢帧数。 */
    val lossFrames: Long = 0L,
    /** 累计欠载次数。 */
    val underruns: Long = 0L,
    /** 最近上报给源端的建议延迟（ms）。 */
    val suggestedDelayMs: Int = 0,
    /** 当前会话标识（0 表示尚未握手成功）。 */
    val sessionId: Long = 0L,
    /** 源端分配的 peerId。 */
    val peerId: Int = 0,
)
