package com.audiostream.minisync.service

import com.audiostream.minisync.core.SyncStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 进程内运行状态总线（StateFlow），Service/引擎写入，UI 订阅。 */
object SyncRuntime {
    /** 私有可变状态源，只允许通过 [publish] / [reset] 写入。 */
    private val _status = MutableStateFlow(SyncStatus())
    /** 对外的只读状态流；Service/引擎写入，UI 与通知刷新逻辑订阅。 */
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    /** 发布新的状态快照（整体覆盖）；StateFlow 会保证订阅者（含主线程收集者）读到最新值。 */
    fun publish(s: SyncStatus) {
        _status.value = s
    }

    /** 重置为默认的未启动状态，用于会话彻底结束后清空 UI 展示。 */
    fun reset() {
        _status.value = SyncStatus()
    }
}
