package com.audiostream.minisync.core

/** 引擎发布给 UI 的会话状态（不可变快照）。 */
data class SyncStatus(
    val role: SyncRole = SyncRole.SOURCE,
    val running: Boolean = false,
    val stateText: String = "未启动",
    val message: String = "",
    val receiverCount: Int = 0,
    val delayMs: Int = 160,
    val bitrateKbps: Int = 0,
    val codecName: String = "",
    val sentFrames: Long = 0L,
    val droppedFrames: Long = 0L,
    val takeoverStatus: String = "",
    val localIp: String = "",
    val rttMs: Long = 0L,
    val bufferedFrames: Int = 0,
    val e2eLatencyMs: Long = 0L,
    val syncErrorMs: Long = 0L,
    val receivedFrames: Long = 0L,
    val playedFrames: Long = 0L,
    val lateFrames: Long = 0L,
    val lossFrames: Long = 0L,
    val underruns: Long = 0L,
    val suggestedDelayMs: Int = 0,
    val isAdpcm: Boolean = false,
)
