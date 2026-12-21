package com.audiostream.minisync

import android.Manifest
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
import com.audiostream.minisync.core.AppLog
import com.audiostream.minisync.takeover.LocalAudioMute
import com.audiostream.minisync.ui.SyncScreen
import com.audiostream.minisync.ui.SyncViewModel
import com.audiostream.minisync.util.PermissionManager

class MainActivity : ComponentActivity() {

    private val viewModel: SyncViewModel by viewModels()
    private var pendingProjectionAfterPermission = false
    private var pendingReceiverAfterPermission = false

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
            if (viewModel.hasRecordAudio.value) {
                requestSystemAudioCapture()
            } else {
                viewModel.onRecordAudioDenied()
            }
        }
    }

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 权限弹窗期间 Activity 重建时恢复待续动作，避免授权回调后不启动会话
        pendingProjectionAfterPermission = savedInstanceState?.getBoolean(KEY_PENDING_PROJECTION) ?: false
        pendingReceiverAfterPermission = savedInstanceState?.getBoolean(KEY_PENDING_RECEIVER) ?: false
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
                    )
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_PENDING_PROJECTION, pendingProjectionAfterPermission)
        outState.putBoolean(KEY_PENDING_RECEIVER, pendingReceiverAfterPermission)
    }

    override fun onStart() {
        super.onStart()
        viewModel.setUiActive(true)
    }

    override fun onStop() {
        viewModel.setUiActive(false)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshPermissions()
    }

    /** 接管本机发声期间，硬件音量键改为调节闹钟流，不解除媒体流静音。 */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (isVolumeKey(keyCode) && viewModel.shouldHandleTakeoverVolumeKeys()) {
            viewModel.adjustTakeoverAlarmVolume(keyCode == KeyEvent.KEYCODE_VOLUME_UP)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (isVolumeKey(keyCode) && viewModel.shouldHandleTakeoverVolumeKeys()) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun isVolumeKey(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN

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
        private const val TAG = "MainActivity"
        private const val KEY_PENDING_PROJECTION = "pending_projection_after_permission"
        private const val KEY_PENDING_RECEIVER = "pending_receiver_after_permission"
    }
}
