package com.audiostream.minisync.service

import com.audiostream.minisync.core.SyncStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 进程内运行状态总线（StateFlow），Service/引擎写入，UI 订阅。 */
object SyncRuntime {
    private val _status = MutableStateFlow(SyncStatus())
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    fun publish(s: SyncStatus) {
        _status.value = s
    }

    fun reset() {
        _status.value = SyncStatus()
    }
}
