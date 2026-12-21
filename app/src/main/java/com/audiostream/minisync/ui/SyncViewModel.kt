package com.audiostream.minisync.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.audiostream.minisync.core.AppLog
import com.audiostream.minisync.core.DiscoveredSource
import com.audiostream.minisync.core.DiscoveryCodec
import com.audiostream.minisync.core.MonotonicClock
import com.audiostream.minisync.core.SyncRole
import com.audiostream.minisync.core.SyncStatus
import com.audiostream.minisync.service.SyncRuntime
import com.audiostream.minisync.service.SyncService
import com.audiostream.minisync.takeover.LocalMonitorStatus
import com.audiostream.minisync.transport.DiscoveryManager
import com.audiostream.minisync.transport.UdpPort
import com.audiostream.minisync.util.PermissionManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** UI 状态与动作：角色选择、发现管理、会话启停、接管音量键处理。 */
class SyncViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application.applicationContext
    private val prefs = app.getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE)

    val status: StateFlow<SyncStatus> = SyncRuntime.status

    private val _role = MutableStateFlow(loadRole())
    val role: StateFlow<SyncRole> = _role

    private val _sources = MutableStateFlow<List<DiscoveredSource>>(emptyList())
    val sources: StateFlow<List<DiscoveredSource>> = _sources

    private val _selectedSource = MutableStateFlow<DiscoveredSource?>(null)
    val selectedSource: StateFlow<DiscoveredSource?> = _selectedSource

    private val _manualAddress = MutableStateFlow("")
    val manualAddress: StateFlow<String> = _manualAddress

    private val _message = MutableStateFlow("")
    val message: StateFlow<String> = _message

    private val _hasRecordAudio = MutableStateFlow(PermissionManager.hasRecordAudio(app))
    val hasRecordAudio: StateFlow<Boolean> = _hasRecordAudio

    private val _uiActive = MutableStateFlow(true)

    private var discovery: DiscoveryManager? = null
    private var discoveryActive = false
    private var discoveryMulticastLock: WifiManager.MulticastLock? = null
    private var discoveryGeneration = 0

    init {
        viewModelScope.launch {
            combine(_role, SyncRuntime.status, _uiActive) { r, s, ui ->
                r == SyncRole.RECEIVER && !s.running && ui
            }.collect { shouldRun ->
                updateDiscovery(shouldRun)
            }
        }
    }

    /** 界面前后台切换：退后台停止自动发现线程与组播锁，回前台恢复。 */
    fun setUiActive(active: Boolean) {
        _uiActive.value = active
    }

    private fun loadRole(): SyncRole {
        return try {
            val v = prefs.getString(KEY_ROLE, null)
            if (v == SyncRole.RECEIVER.name) SyncRole.RECEIVER else SyncRole.SOURCE
        } catch (_: Throwable) {
            SyncRole.SOURCE
        }
    }

    fun selectRole(r: SyncRole) {
        if (SyncRuntime.status.value.running) {
            _message.value = "会话运行中，请先停止再切换角色"
            return
        }
        if (_role.value == r) return
        _role.value = r
        prefs.edit().putString(KEY_ROLE, r.name).apply()
        _message.value = ""
    }

    fun refreshPermissions() {
        _hasRecordAudio.value = PermissionManager.hasRecordAudio(app)
    }

    fun onRecordAudioDenied() {
        _message.value = "未授予录音权限，无法采集系统音频"
    }

    fun onProjectionDenied() {
        _message.value = "未授予系统音频捕获权限"
    }

    fun onProjectionUnsupported() {
        _message.value = "当前设备不支持系统音频捕获"
    }

    fun onManualAddressChange(value: String) {
        _manualAddress.value = value
        if (_selectedSource.value != null) _selectedSource.value = null
        _message.value = ""
    }

    fun selectSource(source: DiscoveredSource) {
        _selectedSource.value = source
        _manualAddress.value = source.endpoint
        _message.value = ""
    }

    fun refreshDiscovery() {
        if (_role.value != SyncRole.RECEIVER || SyncRuntime.status.value.running) return
        stopDiscovery()
        startDiscovery()
    }

    private fun updateDiscovery(shouldRun: Boolean) {
        if (shouldRun) {
            if (!discoveryActive) startDiscovery()
        } else {
            if (discoveryActive || discovery != null) stopDiscovery()
        }
    }

    private fun startDiscovery() {
        if (discovery != null) return
        val gen = ++discoveryGeneration
        val lock = acquireDiscoveryMulticastLock()
        val dm = DiscoveryManager(
            bindPort = UdpPort.DISCOVERY_PORT,
            clock = { MonotonicClock.nowUs() },
            // 非阻塞停止后旧发现线程可能晚到回调，按代际丢弃
            onSourcesChanged = { list -> if (gen == discoveryGeneration) _sources.value = list },
            onError = { msg -> if (gen == discoveryGeneration) _message.value = msg },
        )
        if (dm.start()) {
            discovery = dm
            discoveryActive = true
            discoveryMulticastLock = lock
        } else {
            discovery = null
            discoveryActive = false
            releaseDiscoveryMulticastLock(lock)
        }
    }

    private fun acquireDiscoveryMulticastLock(): WifiManager.MulticastLock? {
        return try {
            val wm = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wm?.createMulticastLock("minisync:discovery")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (t: Throwable) {
            AppLog.w(TAG, "获取发现组播锁失败：${t.message}")
            null
        }
    }

    private fun releaseDiscoveryMulticastLock(lock: WifiManager.MulticastLock?) {
        try {
            if (lock?.isHeld == true) lock.release()
        } catch (_: Throwable) {
        }
    }

    private fun stopDiscovery() {
        discoveryGeneration++
        val dm = discovery
        discovery = null
        discoveryActive = false
        try {
            // 主线程不等待发现线程 join，避免界面/生命周期回调阻塞
            dm?.stop(join = false)
        } catch (_: Throwable) {
        }
        val lock = discoveryMulticastLock
        discoveryMulticastLock = null
        releaseDiscoveryMulticastLock(lock)
        _sources.value = emptyList()
        _selectedSource.value = null
    }

    fun startReceiver() {
        if (SyncRuntime.status.value.running) return
        val hp = DiscoveryCodec.parseManualAddress(_manualAddress.value)
        if (hp == null) {
            _message.value = "请输入合法的源地址（如 192.168.1.10 或 192.168.1.10:57421）"
            return
        }
        _message.value = ""
        stopDiscovery()
        if (!SyncService.startReceiver(app, hp.host, hp.port, deviceName())) {
            _message.value = "启动接收端服务失败"
            // startForegroundService 失败时没有状态流变化，主动恢复自动发现
            if (_role.value == SyncRole.RECEIVER && !SyncRuntime.status.value.running) {
                updateDiscovery(true)
            }
        }
    }

    fun startSource(resultCode: Int, data: Intent) {
        if (SyncRuntime.status.value.running) return
        _message.value = ""
        if (!SyncService.startSource(app, resultCode, data, deviceName())) {
            _message.value = "启动发送端服务失败"
        }
    }

    fun stop() {
        _message.value = ""
        SyncService.requestStop(app)
    }

    private fun deviceName(): String = Build.MODEL?.ifBlank { "Android" } ?: "Android"

    /** 接管本机发声期间，物理音量键改为调节闹钟流且不解除媒体静音。 */
    fun shouldHandleTakeoverVolumeKeys(): Boolean {
        val s = SyncRuntime.status.value
        if (s.role != SyncRole.SOURCE || !s.running) return false
        return s.takeoverStatus == LocalMonitorStatus.VERIFYING.displayName ||
            s.takeoverStatus == LocalMonitorStatus.ACTIVE.displayName
    }

    fun adjustTakeoverAlarmVolume(raise: Boolean) {
        try {
            val am = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM).coerceAtLeast(1)
            val cur = am.getStreamVolume(AudioManager.STREAM_ALARM)
            val target = (cur + if (raise) 1 else -1).coerceIn(0, max)
            am.setStreamVolume(AudioManager.STREAM_ALARM, target, 0)
        } catch (t: Throwable) {
            AppLog.w(TAG, "调节闹钟音量失败：${t.message}")
        }
    }

    override fun onCleared() {
        stopDiscovery()
        super.onCleared()
    }

    companion object {
        private const val TAG = "SyncViewModel"
        private const val PREFS_UI = "minisync_ui"
        private const val KEY_ROLE = "role"
    }
}
