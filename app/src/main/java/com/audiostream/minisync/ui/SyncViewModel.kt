package com.audiostream.minisync.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.audiostream.minisync.R
import com.audiostream.minisync.core.AppLanguage
import com.audiostream.minisync.core.AppLog
import com.audiostream.minisync.core.AudioQuality
import com.audiostream.minisync.core.DiscoveredSource
import com.audiostream.minisync.core.DiscoveryCodec
import com.audiostream.minisync.core.MonotonicClock
import com.audiostream.minisync.core.SyncRole
import com.audiostream.minisync.core.SyncStatus
import com.audiostream.minisync.core.TransportPolicy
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
    // 使用 applicationContext 持有全局上下文，避免泄漏 Activity
    private val app = application.applicationContext
    // UI 偏好：记住上次所选角色
    private val prefs = app.getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE)

    // 会话状态直接复用 SyncRuntime 的全局状态流（由前台服务驱动更新）
    val status: StateFlow<SyncStatus> = SyncRuntime.status

    // 当前角色：首次进入从偏好恢复；私有可变流 + 只读公开流
    private val _role = MutableStateFlow(loadRole())
    val role: StateFlow<SyncRole> = _role

    // 音质档位：首次进入从偏好恢复（缺失/非法回退默认标准档）
    private val _quality = MutableStateFlow(AudioQuality.fromKey(prefs.getString(KEY_QUALITY, null)))
    val quality: StateFlow<AudioQuality> = _quality

    // 传输策略：首次进入从偏好恢复（缺失/非法回退自动）
    private val _transportPolicy = MutableStateFlow(TransportPolicy.fromKey(prefs.getString(KEY_TRANSPORT_POLICY, null)))
    val transportPolicy: StateFlow<TransportPolicy> = _transportPolicy

    // 自动发现到的源端列表（仅接收端、未运行且界面在前台时更新）
    private val _sources = MutableStateFlow<List<DiscoveredSource>>(emptyList())
    val sources: StateFlow<List<DiscoveredSource>> = _sources

    // 用户在发现列表中选中的源端；手动修改地址时会清空
    private val _selectedSource = MutableStateFlow<DiscoveredSource?>(null)
    val selectedSource: StateFlow<DiscoveredSource?> = _selectedSource

    // 手动输入的源地址（选中发现项时自动填入其端点）
    private val _manualAddress = MutableStateFlow("")
    val manualAddress: StateFlow<String> = _manualAddress

    // 界面提示文案（错误/校验失败），空串表示不展示
    private val _message = MutableStateFlow("")
    val message: StateFlow<String> = _message

    // 当前界面语言：跟随系统 / 中文 / English（界面重建后按该偏好应用资源）
    private val _language = MutableStateFlow(AppLanguage.load(app))
    val language: StateFlow<AppLanguage> = _language

    // 当前是否已持有录音权限，用于发送端提示与授权入口显隐
    private val _hasRecordAudio = MutableStateFlow(PermissionManager.hasRecordAudio(app))
    val hasRecordAudio: StateFlow<Boolean> = _hasRecordAudio

    /** 读取当前语言对应的字符串资源（服务/界面提示统一走这里）。 */
    private fun tr(id: Int, vararg args: Any): String = AppLanguage.wrap(app).getString(id, *args)

    /** 切换界面语言并持久化；清空旧语言提示，界面由 Activity 重建后生效。 */
    fun selectLanguage(lang: AppLanguage) {
        if (_language.value == lang) return
        AppLanguage.save(app, lang)
        _language.value = lang
        _message.value = ""
    }

    // 界面是否在前台：退后台停止自动发现与组播锁，回前台恢复
    private val _uiActive = MutableStateFlow(true)

    // 自动发现管理状态：以下字段仅在主线程（ViewModel 回调/收集器）访问
    private var discovery: DiscoveryManager? = null
    // 发现线程是否已成功启动
    private var discoveryActive = false
    // 发现期间持有的 Wi-Fi 组播锁，停止发现时释放
    private var discoveryMulticastLock: WifiManager.MulticastLock? = null
    // 发现代际号：每次启停递增，用于丢弃旧发现线程晚到的回调
    private var discoveryGeneration = 0

    // 仅在「接收端 + 会话未运行 + 界面在前台」时自动运行发现，其余情况停止发现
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

    /** 读取上次保存的角色；读取异常或未保存过时默认发送端。 */
    private fun loadRole(): SyncRole {
        return try {
            val v = prefs.getString(KEY_ROLE, null)
            if (v == SyncRole.RECEIVER.name) SyncRole.RECEIVER else SyncRole.SOURCE
        } catch (_: Throwable) {
            SyncRole.SOURCE
        }
    }

    /** 切换角色并持久化；会话运行中禁止切换，重复选择当前角色直接忽略。 */
    fun selectRole(r: SyncRole) {
        if (SyncRuntime.status.value.running) {
            _message.value = tr(R.string.msg_role_running)
            return
        }
        if (_role.value == r) return
        _role.value = r
        prefs.edit().putString(KEY_ROLE, r.name).apply()
        _message.value = ""
    }

    /** 切换音质档位并持久化；会话运行中禁止修改，重复选择当前档位直接忽略。 */
    fun selectQuality(q: AudioQuality) {
        if (SyncRuntime.status.value.running) {
            _message.value = tr(R.string.running_readonly_hint)
            return
        }
        if (_quality.value == q) return
        _quality.value = q
        prefs.edit().putString(KEY_QUALITY, q.name).apply()
        _message.value = ""
    }

    /** 切换传输策略并持久化；会话运行中禁止修改，重复选择当前策略直接忽略。 */
    fun selectTransportPolicy(p: TransportPolicy) {
        if (SyncRuntime.status.value.running) {
            _message.value = tr(R.string.running_readonly_hint)
            return
        }
        if (_transportPolicy.value == p) return
        _transportPolicy.value = p
        prefs.edit().putString(KEY_TRANSPORT_POLICY, p.name).apply()
        _message.value = ""
    }

    /** 权限申请/返回后刷新录音权限状态。 */
    fun refreshPermissions() {
        _hasRecordAudio.value = PermissionManager.hasRecordAudio(app)
    }

    /** 录音权限被拒时在界面展示错误提示。 */
    fun onRecordAudioDenied() {
        _message.value = tr(R.string.msg_record_denied)
    }

    /** 系统音频捕获（媒体投影）授权被拒时展示提示。 */
    fun onProjectionDenied() {
        _message.value = tr(R.string.msg_projection_denied)
    }

    /** 当前设备不支持系统音频捕获时展示提示。 */
    fun onProjectionUnsupported() {
        _message.value = tr(R.string.msg_projection_unsupported)
    }

    /** 手动编辑源地址：更新输入、清除已选源端与旧提示，避免选中态与输入不一致。 */
    fun onManualAddressChange(value: String) {
        _manualAddress.value = value
        if (_selectedSource.value != null) _selectedSource.value = null
        _message.value = ""
    }

    /** 选中发现列表中的源端：同步填入其地址并清空提示。 */
    fun selectSource(source: DiscoveredSource) {
        _selectedSource.value = source
        _manualAddress.value = source.endpoint
        _message.value = ""
    }

    /** 手动刷新发现：仅接收端且会话未运行时可用，重启一次发现会话。 */
    fun refreshDiscovery() {
        if (_role.value != SyncRole.RECEIVER || SyncRuntime.status.value.running) return
        stopDiscovery()
        startDiscovery()
    }

    /** 按期望状态启停发现（幂等）：需要时启动，不需要且曾启动时停止。 */
    private fun updateDiscovery(shouldRun: Boolean) {
        if (shouldRun) {
            if (!discoveryActive) startDiscovery()
        } else {
            if (discoveryActive || discovery != null) stopDiscovery()
        }
    }

    /** 启动自动发现并持有组播锁；回调按代际号过滤，丢弃非阻塞停止后旧线程的晚到事件。 */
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

    /** 获取 Wi-Fi 组播锁以便接收发现广播（非引用计数）；失败返回 null 不阻塞发现启动。 */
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

    /** 释放组播锁；仅在确实持有时释放，异常忽略。 */
    private fun releaseDiscoveryMulticastLock(lock: WifiManager.MulticastLock?) {
        try {
            if (lock?.isHeld == true) lock.release()
        } catch (_: Throwable) {
        }
    }

    /** 停止发现：递增代际、异步停止发现线程（不阻塞主线程）、释放组播锁并清空列表与选中项。 */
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

    /** 校验手动地址并启动接收端前台服务；启动失败时展示提示并主动恢复自动发现。 */
    fun startReceiver() {
        if (SyncRuntime.status.value.running) return
        val hp = DiscoveryCodec.parseManualAddress(_manualAddress.value)
        if (hp == null) {
            _message.value = tr(R.string.msg_invalid_address)
            return
        }
        _message.value = ""
        stopDiscovery()
        if (!SyncService.startReceiver(app, hp.host, hp.port, deviceName())) {
            _message.value = tr(R.string.msg_start_receiver_failed)
            // startForegroundService 失败时没有状态流变化，主动恢复自动发现
            if (_role.value == SyncRole.RECEIVER && !SyncRuntime.status.value.running) {
                updateDiscovery(true)
            }
        }
    }

    /** 携带媒体投影授权结果启动发送端前台服务；失败时展示提示。 */
    fun startSource(resultCode: Int, data: Intent) {
        if (SyncRuntime.status.value.running) return
        _message.value = ""
        if (!SyncService.startSource(app, resultCode, data, deviceName(), _quality.value, _transportPolicy.value)) {
            _message.value = tr(R.string.msg_start_source_failed)
        }
    }

    /** 请求停止当前会话（由 SyncService 异步完成资源清理）。 */
    fun stop() {
        _message.value = ""
        SyncService.requestStop(app)
    }

    /** 取设备型号作为广播显示名；为空时回退为 Android。 */
    private fun deviceName(): String = Build.MODEL?.ifBlank { "Android" } ?: "Android"

    /** 接管本机发声期间，物理音量键改为调节闹钟流且不解除媒体静音。 */
    fun shouldHandleTakeoverVolumeKeys(): Boolean {
        val s = SyncRuntime.status.value
        if (s.role != SyncRole.SOURCE || !s.running) return false
        return s.takeoverStatus == LocalMonitorStatus.VERIFYING.displayName ||
            s.takeoverStatus == LocalMonitorStatus.ACTIVE.displayName
    }

    /** 接管发声期间按步进（±1 档）调节闹钟流音量并夹取到合法范围，异常只记日志。 */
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

    /** ViewModel 销毁时停止自动发现并释放组播锁。 */
    override fun onCleared() {
        stopDiscovery()
        super.onCleared()
    }

    /** 日志 TAG 与 UI 偏好存储键。 */
    companion object {
        /** 日志 TAG。 */
        private const val TAG = "SyncViewModel"
        /** UI 偏好文件名。 */
        private const val PREFS_UI = "minisync_ui"
        /** 保存所选角色的偏好键。 */
        private const val KEY_ROLE = "role"
        /** 保存音质档位的偏好键。 */
        private const val KEY_QUALITY = "quality_tier"
        /** 保存传输策略的偏好键。 */
        private const val KEY_TRANSPORT_POLICY = "transport_policy"
    }
}
