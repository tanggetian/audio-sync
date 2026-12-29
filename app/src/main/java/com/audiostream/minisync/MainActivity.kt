package com.audiostream.minisync

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.Modifier
import com.audiostream.minisync.core.AppLanguage
import com.audiostream.minisync.core.AppLog
import com.audiostream.minisync.takeover.LocalAudioMute
import com.audiostream.minisync.ui.SyncScreen
import com.audiostream.minisync.ui.SyncViewModel
import com.audiostream.minisync.util.PermissionManager

/** 主界面 Activity（Jetpack Compose）：承载 SyncScreen，负责运行时权限申请、系统音频捕获授权（MediaProjection）与系统设置跳转，并将启停动作委托给 SyncViewModel。 */
class MainActivity : ComponentActivity() {

    /** 界面状态持有者（Activity 作用域 ViewModel），跨配置变更保留会话状态。 */
    private val viewModel: SyncViewModel by viewModels()
    /** 运行时权限申请返回后是否继续发起系统音频捕获授权；随实例状态保存以支持重建恢复。 */
    private var pendingProjectionAfterPermission = false
    /** 运行时权限申请返回后是否继续启动接收端；随实例状态保存以支持重建恢复。 */
    private var pendingReceiverAfterPermission = false

    /** 运行时权限申请结果回调：刷新权限状态，并按 pending 标记继续被权限弹窗打断的启动流程。 */
    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        viewModel.refreshPermissions()
        if (pendingReceiverAfterPermission) {
            pendingReceiverAfterPermission = false
            // 通知权限申请完成（无论允许或拒绝）后继续启动接收端
            viewModel.startReceiver()
        }
        if (pendingProjectionAfterPermission) {
            pendingProjectionAfterPermission = false
            // 录音权限是源端采集的前置条件：已授予才继续申请系统音频捕获，否则通知 ViewModel
            if (viewModel.hasRecordAudio.value) {
                requestSystemAudioCapture()
            } else {
                viewModel.onRecordAudioDenied()
            }
        }
    }

    /** 系统音频捕获（MediaProjection）授权结果回调：用户取消或无数据时上报拒绝，否则携带授权结果启动源端。 */
    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val data: Intent? = result.data
        if (result.resultCode != RESULT_OK || data == null) {
            AppLog.w(TAG, "用户未授予系统音频捕获权限")
            viewModel.onProjectionDenied()
            return@registerForActivityResult
        }
        viewModel.startSource(result.resultCode, data)
    }

    /** 语言选择在 base context 生效：重建 Activity 后界面资源按当前语言加载。 */
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguage.wrap(newBase))
    }

    /** 生命周期入口：恢复 pending 标记、安装日志后端、执行静音兜底与权限刷新，并设置 Compose 界面。 */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 权限弹窗期间 Activity 重建时恢复待续动作，避免授权回调后不启动会话
        pendingProjectionAfterPermission = savedInstanceState?.getBoolean(KEY_PENDING_PROJECTION) ?: false
        pendingReceiverAfterPermission = savedInstanceState?.getBoolean(KEY_PENDING_RECEIVER) ?: false
        // 注入 Android 日志后端，使核心层 AppLog 输出到 logcat
        AppLog.install { level, tag, message ->
            when (level) {
                AppLog.Level.DEBUG -> Log.d(tag, message)
                AppLog.Level.INFO -> Log.i(tag, message)
                AppLog.Level.WARN -> Log.w(tag, message)
                AppLog.Level.ERROR -> Log.e(tag, message)
            }
        }
        LocalAudioMute.restoreStaleIfNeeded(this)
        viewModel.refreshPermissions()

        // Compose 界面：回调只做权限/授权编排，具体启停由 ViewModel 驱动
        setContent {
            MaterialTheme(colorScheme = lightColorScheme()) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    SyncScreen(
                        viewModel = viewModel,
                        onStartSource = {
                            // 录音权限或 Android 13+ 通知权限缺失都先走权限申请（通知被拒不阻塞接管）
                            if (PermissionManager.missingRuntime(this@MainActivity).isNotEmpty()) {
                                pendingProjectionAfterPermission = true
                                requestPermissions()
                            } else {
                                requestSystemAudioCapture()
                            }
                        },
                        onStartReceiver = { startReceiverWithNotificationPermission() },
                        onRequestPermissions = {
                            pendingProjectionAfterPermission = false
                            requestPermissions()
                        },
                        onOpenBatterySettings = { openBatterySettings() },
                        onOpenAppSettings = { openAppSettings() },
                        onSelectLanguage = { lang ->
                            viewModel.selectLanguage(lang)
                            recreate()
                        },
                    )
                }
            }
        }
    }

    /** 保存 pending 标记，避免权限弹窗期间 Activity 重建后丢失后续启动动作。 */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_PENDING_PROJECTION, pendingProjectionAfterPermission)
        outState.putBoolean(KEY_PENDING_RECEIVER, pendingReceiverAfterPermission)
    }

    /** 界面可见时通知 ViewModel 启动前台刷新/状态收集。 */
    override fun onStart() {
        super.onStart()
        viewModel.setUiActive(true)
    }

    /** 界面不可见时通知 ViewModel 停止前台刷新，降低后台开销。 */
    override fun onStop() {
        viewModel.setUiActive(false)
        super.onStop()
    }

    /** 回到前台时重新检查权限（用户可能刚从系统设置页返回）。 */
    override fun onResume() {
        super.onResume()
        viewModel.refreshPermissions()
    }

    /** 接管本机发声期间，硬件音量键改为调节闹钟流，不解除媒体流静音。 */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (isVolumeKey(keyCode) && viewModel.shouldHandleTakeoverVolumeKeys()) {
            // 接管期间音量键改写为调节闹钟流，避免误调媒体音量破坏静音兜底
            viewModel.adjustTakeoverAlarmVolume(keyCode == KeyEvent.KEYCODE_VOLUME_UP)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    /** 接管期间同样消费音量键抬起事件，避免系统继续处理而改变媒体音量。 */
    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (isVolumeKey(keyCode) && viewModel.shouldHandleTakeoverVolumeKeys()) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    /** 判断按键是否为音量加/减键。 */
    private fun isVolumeKey(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN

    /** 发起运行时权限申请；若无缺失权限则直接刷新状态并继续被挂起的源端启动流程。 */
    private fun requestPermissions() {
        val missing = PermissionManager.missingRuntime(this)
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        } else {
            viewModel.refreshPermissions()
            if (pendingProjectionAfterPermission) {
                pendingProjectionAfterPermission = false
                if (viewModel.hasRecordAudio.value) {
                    requestSystemAudioCapture()
                } else {
                    viewModel.onRecordAudioDenied()
                }
            }
        }
    }

    /** 跳转到本应用系统详情设置页（供用户手动开启权限）；失败仅记录日志。 */
    private fun openAppSettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName"),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (t: Throwable) {
            AppLog.w(TAG, "打开应用设置失败：${t.message}")
        }
    }

    /** 接收端启动前非阻塞申请 Android 13+ 通知权限；拒绝也继续启动接收服务。 */
    private fun startReceiverWithNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingReceiverAfterPermission = true
            try {
                permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                return
            } catch (t: Throwable) {
                pendingReceiverAfterPermission = false
                AppLog.w(TAG, "申请通知权限失败：${t.message}")
            }
        }
        viewModel.startReceiver()
    }

    /** 发起系统音频捕获授权请求；设备不支持或拉起授权界面失败时通知 ViewModel 显示不支持。 */
    private fun requestSystemAudioCapture() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        if (mpm == null) {
            viewModel.onProjectionUnsupported()
            return
        }
        try {
            projectionLauncher.launch(mpm.createScreenCaptureIntent())
        } catch (t: Throwable) {
            AppLog.e(TAG, "启动系统音频捕获授权失败：${t.message}")
            viewModel.onProjectionUnsupported()
        }
    }

    /** 打开电池优化设置页；失败时回退到应用详情设置页。 */
    private fun openBatterySettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (t: Throwable) {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName"),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            } catch (t2: Throwable) {
                AppLog.w(TAG, "打开电池优化设置失败：${t2.message}")
            }
        }
    }

    companion object {
        /** 日志标签。 */
        private const val TAG = "MainActivity"
        /** onSaveInstanceState 中保存“权限后继续申请投影授权”标记的键。 */
        private const val KEY_PENDING_PROJECTION = "pending_projection_after_permission"
        /** onSaveInstanceState 中保存“权限后继续启动接收端”标记的键。 */
        private const val KEY_PENDING_RECEIVER = "pending_receiver_after_permission"
    }
}
