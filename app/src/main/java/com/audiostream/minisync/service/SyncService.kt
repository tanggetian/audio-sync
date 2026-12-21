package com.audiostream.minisync.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.audiostream.minisync.MainActivity
import com.audiostream.minisync.core.AppLog
import com.audiostream.minisync.core.SyncEngine
import com.audiostream.minisync.core.SyncRole
import com.audiostream.minisync.core.SyncStatus
import com.audiostream.minisync.transport.UdpPort
import java.util.concurrent.Executors

/**
 * 前台服务：持有 SyncEngine、MediaProjection、唤醒/WiFi/组播锁，发布常驻通知。
 *
 * 线程模型：主线程只做生命周期敏感操作（startForeground、通知、stopSelf）；
 * 会话启停/MediaProjection 获取与释放/锁获取全部在单线程 worker 顺序执行，
 * 避免主线程执行多段 join 造成 ANR，也保证启动/停止/系统回收 MediaProjection 的串行化。
 *
 * 关键顺序（Android 14+）：先 startForeground(mediaPlayback|mediaProjection)，再 getMediaProjection。
 */
class SyncService : Service() {
    private var engine: SyncEngine? = null
    @Volatile private var currentProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    @Volatile private var notificationActive = false

    private data class NotificationKey(
        val role: SyncRole,
        val stateText: String,
        val message: String,
    )

    @Volatile private var lastNotifiedKey: NotificationKey? = null
    private var foregroundTypes: Int = 0
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SyncServiceWorker")
    }

    private val updater = object : Runnable {
        override fun run() {
            if (notificationActive) {
                val status = SyncRuntime.status.value
                if (notificationKeyOf(status) != lastNotifiedKey) {
                    updateNotificationNow(status)
                }
            }
            handler.postDelayed(this, 500L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AppLog.install { level, tag, message ->
            when (level) {
                AppLog.Level.DEBUG -> Log.d(tag, message)
                AppLog.Level.INFO -> Log.i(tag, message)
                AppLog.Level.WARN -> Log.w(tag, message)
                AppLog.Level.ERROR -> Log.e(tag, message)
            }
        }
        createChannel()
        handler.postDelayed(updater, 500L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent.action) {
            ACTION_START_SOURCE -> {
                if (SyncRuntime.status.value.running) {
                    reaffirmForeground()
                    return START_NOT_STICKY
                }
                val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                if (!promoteForeground(types, SyncRole.SOURCE, "正在启动…")) {
                    return START_NOT_STICKY
                }
                // 立即发布启动中状态：阻止重复启动/运行中切换角色，并让 UI 显示进度
                SyncRuntime.publish(SyncStatus(role = SyncRole.SOURCE, running = true, stateText = "正在启动…"))
                submitWorker { handleStartSource(intent) }
            }
            ACTION_START_RECEIVER -> {
                if (SyncRuntime.status.value.running) {
                    reaffirmForeground()
                    return START_NOT_STICKY
                }
                if (!promoteForeground(
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                        SyncRole.RECEIVER,
                        "正在启动…",
                    )
                ) {
                    return START_NOT_STICKY
                }
                SyncRuntime.publish(SyncStatus(role = SyncRole.RECEIVER, running = true, stateText = "正在启动…"))
                submitWorker { handleStartReceiver(intent) }
            }
            ACTION_STOP -> {
                submitWorker {
                    stopSessionInternal(resetRuntime = true)
                    finishForegroundAndService()
                }
            }
            else -> {
                if (!notificationActive) stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun submitWorker(task: () -> Unit) {
        try {
            worker.execute(task)
        } catch (t: Throwable) {
            AppLog.w(TAG, "投递后台任务失败：${t.message}")
        }
    }

    private fun handleStartSource(intent: Intent) {
        stopSessionInternal(resetRuntime = false)

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val data = getResultData(intent)
        if (data == null) {
            failStart(SyncRole.SOURCE, "缺少系统音频授权数据")
            return
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        if (mpm == null) {
            failStart(SyncRole.SOURCE, "设备不支持系统音频捕获")
            return
        }
        val proj = try {
            mpm.getMediaProjection(resultCode, data)
        } catch (t: Throwable) {
            AppLog.e(TAG, "获取 MediaProjection 失败：${t.message}")
            null
        }
        if (proj == null) {
            failStart(SyncRole.SOURCE, "获取系统音频授权失败，请重新授权")
            return
        }
        currentProjection = proj
        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                AppLog.w(TAG, "MediaProjection 已被系统停止")
                submitWorker {
                    if (currentProjection === proj) {
                        stopSessionInternal(resetRuntime = true)
                        finishForegroundAndService()
                    }
                }
            }
        }
        projectionCallback = cb
        try {
            proj.registerCallback(cb, handler)
        } catch (t: Throwable) {
            AppLog.w(TAG, "注册 MediaProjection 回调失败：${t.message}")
        }
        acquireLocks()

        val deviceName = intent.getStringExtra(EXTRA_DEVICE_NAME) ?: Build.MODEL ?: "Android"
        val eng = SyncEngine(applicationContext)
        engine = eng
        val ok = eng.startSource(proj, deviceName)
        if (!ok) {
            // 引擎已自行停止并发布失败状态，保留该状态供 UI 展示
            engine = null
            releaseProjection()
            releaseLocks()
            finishForegroundAndService()
            return
        }
        AppLog.i(TAG, "MediaProjection 创建成功（前台服务已生效）")
        updateNotificationNow(SyncRuntime.status.value)
    }

    private fun handleStartReceiver(intent: Intent) {
        stopSessionInternal(resetRuntime = false)

        val host = intent.getStringExtra(EXTRA_HOST) ?: ""
        val port = intent.getIntExtra(EXTRA_PORT, UdpPort.AUDIO_PORT)
        if (host.isBlank()) {
            failStart(SyncRole.RECEIVER, "缺少源地址")
            return
        }
        acquireLocks()
        val eng = SyncEngine(applicationContext)
        engine = eng
        val ok = eng.startReceiver(host, port, Build.MODEL ?: "Android")
        if (!ok) {
            engine = null
            releaseLocks()
            finishForegroundAndService()
            return
        }
        updateNotificationNow(SyncRuntime.status.value)
    }

    /** 仅主线程调用：在 5s 内进入前台（Android 14+ 先 startForeground 再取 MediaProjection）。 */
    private fun promoteForeground(types: Int, role: SyncRole, text: String): Boolean {
        createChannel()
        val starting = SyncStatus(role = role, running = true, stateText = text)
        val notification = buildNotification(starting)
        return try {
            startForeground(NOTIFICATION_ID, notification, types)
            foregroundTypes = types
            notificationActive = true
            lastNotifiedKey = notificationKeyOf(starting)
            true
        } catch (t: Throwable) {
            AppLog.e(TAG, "startForeground 失败：${t.message}")
            SyncRuntime.publish(
                SyncStatus(
                    role = role,
                    running = false,
                    stateText = "启动失败",
                    message = "前台服务启动失败：${t.message}",
                ),
            )
            stopSelf()
            false
        }
    }

    /** 重复 startForegroundService 时重申前台通知，满足系统对每次启动的 startForeground 约束。 */
    private fun reaffirmForeground() {
        if (!notificationActive || foregroundTypes == 0) return
        try {
            val status = SyncRuntime.status.value
            startForeground(NOTIFICATION_ID, buildNotification(status), foregroundTypes)
            lastNotifiedKey = notificationKeyOf(status)
        } catch (_: Throwable) {
        }
    }

    private fun failStart(role: SyncRole, message: String) {
        AppLog.e(TAG, message)
        releaseProjection()
        releaseLocks()
        SyncRuntime.publish(
            SyncStatus(role = role, running = false, stateText = "启动失败", message = message),
        )
        finishForegroundAndService()
    }

    private fun finishForegroundAndService() {
        notificationActive = false
        handler.post {
            if (!notificationActive) {
                try {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } catch (_: Throwable) {
                }
                stopSelf()
            }
        }
    }

    private fun stopSessionInternal(resetRuntime: Boolean) {
        val eng = engine
        engine = null
        try {
            eng?.stop()
        } catch (t: Throwable) {
            AppLog.w(TAG, "停止引擎异常：${t.message}")
        }
        releaseProjection()
        releaseLocks()
        if (resetRuntime) SyncRuntime.reset()
    }

    private fun acquireLocks() {
        try {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "minisync:session")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (t: Throwable) {
            AppLog.w(TAG, "获取 WakeLock 失败：${t.message}")
        }
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "minisync:wifi")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (t: Throwable) {
            AppLog.w(TAG, "获取 WifiLock 失败：${t.message}")
        }
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wm?.createMulticastLock("minisync:multicast")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (t: Throwable) {
            AppLog.w(TAG, "获取 MulticastLock 失败：${t.message}")
        }
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {
        }
        wakeLock = null
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Throwable) {
        }
        wifiLock = null
        try {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        } catch (_: Throwable) {
        }
        multicastLock = null
    }

    private fun releaseProjection() {
        val p = currentProjection
        val cb = projectionCallback
        currentProjection = null
        projectionCallback = null
        if (p != null) {
            if (cb != null) {
                try {
                    p.unregisterCallback(cb)
                } catch (_: Throwable) {
                }
            }
            try {
                p.stop()
            } catch (_: Throwable) {
            }
        }
    }

    private fun getResultData(intent: Intent): Intent? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_RESULT_DATA)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun notificationKeyOf(status: SyncStatus) =
        NotificationKey(role = status.role, stateText = status.stateText, message = status.message)

    private fun updateNotificationNow(status: SyncStatus) {
        if (!notificationActive) return
        try {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            manager.notify(NOTIFICATION_ID, buildNotification(status))
            // 仅在通知提交成功后记录 key；失败时保留旧 key 让 500ms updater 重试
            lastNotifiedKey = notificationKeyOf(status)
        } catch (_: Throwable) {
        }
    }

    private fun buildNotification(status: SyncStatus): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, SyncService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val roleName = if (status.role == SyncRole.SOURCE) "发送端" else "接收端"
        val text = if (status.message.isNotBlank()) {
            "${status.stateText} · ${status.message}"
        } else {
            status.stateText
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("音频同步 · $roleName")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", stopIntent)
            .build()
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "音频同步服务",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "保持局域网音频同步会话在前台运行"
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(channel)
    }

    override fun onDestroy() {
        handler.removeCallbacks(updater)
        try {
            worker.execute { stopSessionInternal(resetRuntime = false) }
        } catch (_: Throwable) {
            try {
                stopSessionInternal(resetRuntime = false)
            } catch (_: Throwable) {
            }
        }
        worker.shutdown()
        notificationActive = false
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SyncService"
        private const val CHANNEL_ID = "minisync_service"
        private const val NOTIFICATION_ID = 2001
        const val ACTION_START_SOURCE = "com.audiostream.minisync.action.START_SOURCE"
        const val ACTION_START_RECEIVER = "com.audiostream.minisync.action.START_RECEIVER"
        const val ACTION_STOP = "com.audiostream.minisync.action.STOP"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"
        const val EXTRA_DEVICE_NAME = "deviceName"
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"

        fun startSource(context: Context, resultCode: Int, resultData: Intent, deviceName: String): Boolean {
            return try {
                val intent = Intent(context, SyncService::class.java)
                    .setAction(ACTION_START_SOURCE)
                    .putExtra(EXTRA_RESULT_CODE, resultCode)
                    .putExtra(EXTRA_RESULT_DATA, resultData)
                    .putExtra(EXTRA_DEVICE_NAME, deviceName)
                context.startForegroundService(intent)
                true
            } catch (t: Throwable) {
                AppLog.e(TAG, "启动发送端服务失败：${t.message}")
                false
            }
        }

        fun startReceiver(context: Context, host: String, port: Int, deviceName: String): Boolean {
            return try {
                val intent = Intent(context, SyncService::class.java)
                    .setAction(ACTION_START_RECEIVER)
                    .putExtra(EXTRA_HOST, host)
                    .putExtra(EXTRA_PORT, port)
                    .putExtra(EXTRA_DEVICE_NAME, deviceName)
                context.startForegroundService(intent)
                true
            } catch (t: Throwable) {
                AppLog.e(TAG, "启动接收端服务失败：${t.message}")
                false
            }
        }

        fun requestStop(context: Context) {
            try {
                context.startService(
                    Intent(context, SyncService::class.java).setAction(ACTION_STOP),
                )
            } catch (t: Throwable) {
                try {
                    context.stopService(Intent(context, SyncService::class.java))
                } catch (_: Throwable) {
                }
            }
        }
    }
}
