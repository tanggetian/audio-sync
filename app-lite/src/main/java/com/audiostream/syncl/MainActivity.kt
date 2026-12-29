package com.audiostream.syncl

import android.app.Activity
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.audiostream.syncl.compat.Api33
import com.audiostream.minisync.core.AppLanguage
import com.audiostream.minisync.core.AppLog
import com.audiostream.minisync.core.DiscoveredSource
import com.audiostream.minisync.core.DiscoveryCodec
import com.audiostream.minisync.core.MonotonicClock
import com.audiostream.minisync.core.Protocol
import com.audiostream.minisync.core.TransportMode
import com.audiostream.minisync.core.TransportPolicy
import com.audiostream.syncl.receiver.ReceiverRuntime
import com.audiostream.syncl.receiver.ReceiverStatus
import com.audiostream.syncl.service.ReceiverService
import com.audiostream.minisync.transport.DiscoveryManager
import com.audiostream.syncl.transport.UdpPort
import com.audiostream.syncl.util.Localizer

/**
 * 接收端主界面（纯原生 View，无 Compose/AndroidX 依赖）：
 * - 自动发现：界面在前台且未接收时监听 UDP 57430 的 BEACON，点击发现项填入地址；
 * - 手动连接：输入 IP 或 IP:端口（默认 57421），点击「开始接收」拉起前台服务；
 * - 状态刷新：每 200ms 轮询 ReceiverRuntime，展示状态、编码、传输方式与同步/丢包统计；
 * - 会话运行在 ReceiverService 中，退出界面不中断接收，可从通知栏停止。
 */
class MainActivity : Activity() {
    // 界面控件
    private lateinit var statusText: TextView
    private lateinit var statusMessage: TextView
    private lateinit var addressInput: EditText
    private lateinit var startStopButton: Button
    private lateinit var languageButton: Button
    private lateinit var discoveryStatus: TextView
    private lateinit var sourcesContainer: LinearLayout
    private lateinit var infoText: TextView

    // 主线程状态轮询与偏好存储
    private val handler = Handler(Looper.getMainLooper())
    private var prefs: android.content.SharedPreferences? = null

    // 自动发现状态（仅主线程访问）
    private var discovery: DiscoveryManager? = null
    private var discoveryMulticastLock: WifiManager.MulticastLock? = null
    private var discoveryGeneration = 0
    private var discoveryError = ""
    private var sources: List<DiscoveredSource> = emptyList()
    private var selectedSource: DiscoveredSource? = null

    // 界面生命周期与提示状态
    private var uiActive = false
    private var uiMessage = ""
    private var pendingStartAfterPermission = false
    private var lastRunning = false
    // 程序化填充地址时抑制 TextWatcher，避免误清选中项
    private var settingAddressText = false

    /** 每 200ms 刷新一次状态与指标（与前台服务通知刷新节奏独立）。 */
    private val statusPoller = object : Runnable {
        override fun run() {
            refreshStatusUi()
            handler.postDelayed(this, STATUS_POLL_MS)
        }
    }

    /** 地址输入监听：用户手动修改时清除已选发现项与旧提示。 */
    private val addressWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) {
            if (settingAddressText) return
            var changed = false
            if (selectedSource != null) {
                selectedSource = null
                changed = true
            }
            if (uiMessage.isNotEmpty()) {
                uiMessage = ""
                changed = true
            }
            if (changed) {
                renderSources()
                refreshStatusUi()
            }
        }
    }

    /** 语言选择在 base context 生效：界面重建后按当前语言加载资源。 */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguage.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE)
        statusText = findViewById(R.id.statusText)
        statusMessage = findViewById(R.id.statusMessage)
        addressInput = findViewById(R.id.addressInput)
        startStopButton = findViewById(R.id.startStopButton)
        discoveryStatus = findViewById(R.id.discoveryStatus)
        sourcesContainer = findViewById(R.id.sourcesContainer)
        infoText = findViewById(R.id.infoText)
        languageButton = findViewById(R.id.languageButton)
        updateLanguageButton()
        // 语言按钮循环切换：跟随系统 → 中文 → English → 跟随系统
        languageButton.setOnClickListener {
            val next = when (AppLanguage.load(this)) {
                AppLanguage.SYSTEM -> AppLanguage.CHINESE
                AppLanguage.CHINESE -> AppLanguage.ENGLISH
                AppLanguage.ENGLISH -> AppLanguage.SYSTEM
            }
            AppLanguage.save(this, next)
            recreate()
        }

        // 恢复上次输入的源地址，减少重复输入
        val saved = prefs?.getString(KEY_ADDRESS, "") ?: ""
        if (saved.isNotEmpty()) {
            settingAddressText = true
            addressInput.setText(saved)
            addressInput.setSelection(saved.length)
            settingAddressText = false
        }
        addressInput.addTextChangedListener(addressWatcher)
        // 输入法“完成”键等同于点击开始/停止
        addressInput.setOnEditorActionListener { _, actionId, event ->
            val enterDown = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_DONE || enterDown) {
                onStartStopClicked()
                true
            } else {
                false
            }
        }
        startStopButton.setOnClickListener { onStartStopClicked() }
        refreshStatusUi()
        renderSources()
    }

    override fun onResume() {
        super.onResume()
        uiActive = true
        handler.removeCallbacks(statusPoller)
        handler.post(statusPoller)
        // 第一次轮询会处理“运行中→停止发现”的状态切换；未运行时立即开启自动发现
        if (!ReceiverRuntime.status.running) {
            startDiscovery()
        } else {
            renderSources()
        }
    }

    override fun onPause() {
        uiActive = false
        handler.removeCallbacks(statusPoller)
        // 退后台停止自动发现与组播锁，降低旧机耗电
        stopDiscovery()
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(statusPoller)
        stopDiscovery()
        super.onDestroy()
    }

    /** 开始/停止按钮：运行中请求停止服务，否则校验地址并启动接收。 */
    private fun onStartStopClicked() {
        hideKeyboard()
        if (ReceiverRuntime.status.running) {
            uiMessage = ""
            ReceiverService.requestStop(this)
            refreshStatusUi()
            return
        }
        startReceiver()
    }

    /** 启动前按 Android 13+ 非阻塞申请通知权限（拒绝也继续启动）；旧系统直接启动。 */
    private fun startReceiver() {
        if (ReceiverRuntime.status.running) return
        val hp = DiscoveryCodec.parseManualAddress(addressInput.text.toString(), Protocol.AUDIO_PORT)
        if (hp == null) {
            uiMessage = getString(R.string.invalid_address)
            refreshStatusUi()
            return
        }
        uiMessage = ""
        if (Build.VERSION.SDK_INT >= 33 && !Api33.hasNotificationPermission(this)) {
            pendingStartAfterPermission = true
            Api33.requestNotificationPermission(this, REQUEST_NOTIFICATION)
            return
        }
        doStartReceiver()
    }

    /** 权限流程结束后执行真正的启动：保存地址、停止发现并拉起 ReceiverService。 */
    private fun doStartReceiver() {
        val hp = DiscoveryCodec.parseManualAddress(addressInput.text.toString(), Protocol.AUDIO_PORT)
        if (hp == null) {
            uiMessage = getString(R.string.invalid_address)
            refreshStatusUi()
            return
        }
        prefs?.edit()?.putString(KEY_ADDRESS, addressInput.text.toString().trim())?.apply()
        stopDiscovery()
        if (!ReceiverService.startReceiver(this, hp.host, hp.port)) {
            uiMessage = getString(R.string.start_service_failed)
            if (uiActive && !ReceiverRuntime.status.running) startDiscovery()
        }
        refreshStatusUi()
    }

    /** 处理 Android 13+ 通知权限结果：无论允许或拒绝都继续启动接收。 */
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_NOTIFICATION && pendingStartAfterPermission) {
            pendingStartAfterPermission = false
            doStartReceiver()
        }
    }

    /** 状态轮询入口：同步运行状态、按钮/输入框、状态文案、错误提示与会话指标。 */
    private fun refreshStatusUi() {
        val s = ReceiverRuntime.status
        if (s.running != lastRunning) {
            lastRunning = s.running
            if (s.running) {
                // 会话启动后停止自动发现，释放组播锁与发现端口
                stopDiscovery()
            } else if (uiActive) {
                startDiscovery()
            }
        }
        startStopButton.text = getString(if (s.running) R.string.stop_receive else R.string.start_receive)
        addressInput.isEnabled = !s.running

        statusText.text = Localizer.state(resources, s.stateText)
        val statusColor = when {
            s.stateText.contains("同步中") -> R.color.success
            s.stateText.contains("失败") -> R.color.error
            s.stateText.contains("连接") || s.stateText.contains("重连") || s.stateText.contains("等待") -> R.color.warning
            else -> R.color.text_primary
        }
        statusText.setTextColor(color(statusColor))

        val msg = if (uiMessage.isNotBlank()) uiMessage else Localizer.message(resources, s.message)
        if (msg.isBlank()) {
            statusMessage.visibility = View.GONE
        } else {
            statusMessage.text = msg
            statusMessage.visibility = View.VISIBLE
        }
        infoText.text = buildInfoText(s)
    }

    /** 构造会话信息文本：未启动时显示引导，其余情况展示当前协商参数与统计。 */
    private fun buildInfoText(s: ReceiverStatus): String {
        if (!s.running && s.stateText == "未启动" && s.sessionId == 0L) {
            return getString(R.string.info_idle)
        }
        val hostPort = if (s.host.isBlank()) "—" else "${s.host}:${s.port}"
        val localIp = s.localIp.ifBlank { "—" }
        val codec = if (s.codecName.isBlank()) "—" else "${s.codecName} · ${s.bitrateKbps} kbps · ${s.frameDurationMs} ms"
        val policy = Localizer.policy(resources, s.transportPolicy)
        val transport = if (s.transportMode == TransportMode.MULTICAST) {
            val group = s.multicastGroup.ifBlank { "—" }
            getString(R.string.transport_multicast_fmt, group, s.multicastPort, policy)
        } else {
            getString(R.string.transport_unicast_fmt, policy)
        }
        val sb = StringBuilder()
        sb.append(getString(R.string.info_source, hostPort)).append('\n')
        sb.append(getString(R.string.info_local_ip, localIp)).append('\n')
        sb.append(getString(R.string.info_delay, s.delayMs)).append('\n')
        sb.append(getString(R.string.info_codec, codec)).append('\n')
        sb.append(getString(R.string.info_transport, transport)).append('\n')
        sb.append(getString(R.string.info_buffer, s.bufferedFrames)).append('\n')
        sb.append(getString(R.string.info_rtt, s.rttMs)).append('\n')
        sb.append(getString(R.string.info_sync_error, s.syncErrorMs)).append('\n')
        sb.append(getString(R.string.info_frames, s.receivedFrames, s.playedFrames)).append('\n')
        sb.append(getString(R.string.info_loss, s.lossFrames, s.lateFrames, s.underruns)).append('\n')
        sb.append(getString(R.string.info_suggested, s.suggestedDelayMs))
        return sb.toString()
    }

    /** 按当前发现状态重建发现列表区域（无变化时不频繁重建，仅在事件/状态切换时调用）。 */
    private fun renderSources() {
        val running = ReceiverRuntime.status.running
        sourcesContainer.removeAllViews()
        when {
            running -> {
                discoveryStatus.text = getString(R.string.discovery_running)
            }
            discovery == null -> {
                discoveryStatus.text = if (discoveryError.isNotBlank()) {
                    Localizer.message(resources, discoveryError)
                } else {
                    getString(R.string.discovery_idle)
                }
            }
            sources.isEmpty() -> {
                discoveryStatus.text = getString(R.string.discovery_searching)
            }
            else -> {
                discoveryStatus.text = getString(R.string.discovery_tap_hint)
                for (src in sources) {
                    sourcesContainer.addView(buildSourceRow(src), sourceRowLayoutParams())
                }
            }
        }
    }

    /** 构造单个发现项：显示设备名与端点，点击后填入地址输入框。 */
    private fun buildSourceRow(src: DiscoveredSource): TextView {
        val tv = TextView(this)
        tv.text = getString(R.string.source_item, Localizer.sourceName(resources, src.name), src.endpoint)
        tv.textSize = 15f
        tv.setTextColor(color(R.color.text_primary))
        tv.setLineSpacing(0f, 1.15f)
        val pad = dp(12f)
        tv.setPadding(pad, pad, pad, pad)
        tv.background = resources.getDrawable(R.drawable.bg_item, theme)
        tv.isClickable = true
        tv.isFocusable = true
        val sel = selectedSource
        tv.isSelected = sel != null && sel.host == src.host && sel.audioPort == src.audioPort
        tv.setOnClickListener { selectSource(src) }
        return tv
    }

    private fun sourceRowLayoutParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8f)
        }

    /** 选中发现项：填入端点并高亮，等待用户点击「开始接收」。 */
    private fun selectSource(src: DiscoveredSource) {
        settingAddressText = true
        addressInput.setText(src.endpoint)
        addressInput.setSelection(addressInput.text.length)
        settingAddressText = false
        selectedSource = src
        uiMessage = ""
        hideKeyboard()
        renderSources()
        refreshStatusUi()
    }

    /** 开启自动发现并持有 Wi-Fi 组播锁；仅在界面前台且会话未运行时运行。 */
    private fun startDiscovery() {
        if (!uiActive || ReceiverRuntime.status.running) return
        if (discovery != null) return
        val gen = ++discoveryGeneration
        discoveryError = ""
        discoveryStatus.text = getString(R.string.discovery_searching)
        val lock = acquireDiscoveryMulticastLock()
        val dm = DiscoveryManager(
            bindPort = UdpPort.DISCOVERY_PORT,
            clock = { MonotonicClock.nowUs() },
            // 非阻塞停止后旧发现线程可能晚到回调，按代际号丢弃
            onSourcesChanged = { list ->
                runOnUiThread {
                    if (gen == discoveryGeneration && !ReceiverRuntime.status.running) {
                        sources = list
                        val sel = selectedSource
                        if (sel != null && list.none { it.host == sel.host && it.audioPort == sel.audioPort }) {
                            selectedSource = null
                        }
                        renderSources()
                    }
                }
            },
            onError = { msg ->
                runOnUiThread {
                    if (gen == discoveryGeneration) {
                        discoveryError = msg
                        renderSources()
                    }
                }
            },
        )
        if (dm.start()) {
            discovery = dm
            discoveryMulticastLock = lock
        } else {
            // 启动失败：onError 已同步/异步设置错误文案，释放组播锁并保持手动输入可用
            releaseDiscoveryMulticastLock(lock)
            discovery = null
        }
        renderSources()
    }

    /** 停止自动发现：递增代际、异步停止（不阻塞主线程）、释放组播锁并清空列表。 */
    private fun stopDiscovery() {
        discoveryGeneration++
        val dm = discovery
        discovery = null
        try {
            // 主线程不等待发现线程 join，避免界面/生命周期回调阻塞
            dm?.stop(join = false)
        } catch (_: Throwable) {
        }
        val lock = discoveryMulticastLock
        discoveryMulticastLock = null
        releaseDiscoveryMulticastLock(lock)
        sources = emptyList()
        selectedSource = null
        discoveryError = ""
        renderSources()
    }

    /** 获取 Wi-Fi 组播锁以便接收发现广播（非引用计数）；失败返回 null 不阻塞发现启动。 */
    private fun acquireDiscoveryMulticastLock(): WifiManager.MulticastLock? {
        return try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wm?.createMulticastLock("syncl:discovery")?.apply {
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

    /** 刷新语言按钮文案：语言：跟随系统 / 中文 / English。 */
    private fun updateLanguageButton() {
        val label = getString(
            when (AppLanguage.load(this)) {
                AppLanguage.SYSTEM -> R.string.lang_system
                AppLanguage.CHINESE -> R.string.lang_chinese
                AppLanguage.ENGLISH -> R.string.lang_english
            },
        )
        languageButton.text = getString(R.string.language_button, label)
    }

    /** 收起软键盘（点击开始或选中发现项后调用）。 */
    private fun hideKeyboard() {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(addressInput.windowToken, 0)
        } catch (_: Throwable) {
        }
    }

    /** 读取颜色兼容旧系统（getColor(int) 在 API 22 可用，API 23+ 标记为过时）。 */
    @Suppress("DEPRECATION")
    private fun color(id: Int): Int = resources.getColor(id)

    /** dp 转像素。 */
    private fun dp(value: Float): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        /** 日志标签。 */
        private const val TAG = "MainActivity"
        /** UI 偏好文件名。 */
        private const val PREFS_UI = "syncl_ui"
        /** 上次输入源地址的偏好键。 */
        private const val KEY_ADDRESS = "source_address"
        /** 通知权限请求码。 */
        private const val REQUEST_NOTIFICATION = 1001
        /** 状态轮询间隔（毫秒）。 */
        private const val STATUS_POLL_MS = 200L
    }
}
