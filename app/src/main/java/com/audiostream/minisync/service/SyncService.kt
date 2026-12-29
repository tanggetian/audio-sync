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
import com.audiostream.minisync.R
import com.audiostream.minisync.core.AppLanguage
import com.audiostream.minisync.core.AppLog
import com.audiostream.minisync.core.AudioQuality
import com.audiostream.minisync.core.SyncEngine
import com.audiostream.minisync.core.SyncRole
import com.audiostream.minisync.core.SyncStatus
import com.audiostream.minisync.core.TransportPolicy
import com.audiostream.minisync.transport.UdpPort
import com.audiostream.minisync.util.TextLocalizer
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
    /** 当前会话的 SyncEngine；仅在 worker 线程读写，启停由其串行执行。 */
    private var engine: SyncEngine? = null
    /** 当前持有的 MediaProjection；系统 onStop 回调会与捕获的引用比较，决定是否清理会话。 */
    @Volatile private var currentProjection: MediaProjection? = null
    /** 已注册的投影回调引用，释放前用于注销，避免释放后仍收到回调。 */
    private var projectionCallback: MediaProjection.Callback? = null
    /** 会话期间持有的 CPU 唤醒锁（熄屏后保持采集/播放运行）。 */
    private var wakeLock: PowerManager.WakeLock? = null
    /** 会话期间持有的高性能 Wi-Fi 锁（降低 Wi-Fi 省电策略导致的抖动）。 */
    private var wifiLock: WifiManager.WifiLock? = null
    /** 会话期间持有的组播锁（允许收发局域网组播/广播发现包）。 */
    private var multicastLock: WifiManager.MulticastLock? = null
    /** 前台通知是否处于激活状态；为 false 时周期刷新任务不更新通知。 */
    @Volatile private var notificationActive = false

    /** 通知去重键：角色、状态文案、错误信息与语言都未变化时无需重新 notify。 */
    private data class NotificationKey(
        val role: SyncRole,
        val stateText: String,
        val message: String,
        val language: String,
    )

    /** 上一次成功提交给 NotificationManager 的通知键；仅在提交成功后更新，失败时保留旧值以便重试。 */
    @Volatile private var lastNotifiedKey: NotificationKey? = null
    /** 当前 startForeground 使用的 foregroundServiceType 位掩码，重申前台时复用。 */
    private var foregroundTypes: Int = 0
    /** 主线程 Handler：用于通知周期刷新以及切回主线程执行 stopForeground/stopSelf。 */
    private val handler = Handler(Looper.getMainLooper())
    /** 单线程执行器：所有会话启停、MediaProjection 获取/释放与系统锁操作在此串行执行，避免主线程 ANR。 */
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SyncServiceWorker")
    }

    /** 周期性通知刷新任务：仅在通知键变化时更新通知，执行后按固定间隔重新投递自身。 */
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

    /** 不提供绑定通信：所有交互通过 Intent 命令与 SyncRuntime 状态完成，返回 null。 */
    override fun onBind(intent: Intent?): IBinder? = null

    /** 服务创建：安装 AppLog 的 Android 日志后端、创建通知渠道并启动周期通知刷新任务。 */
    override fun onCreate() {
        super.onCreate()
        // 将核心层 AppLog 路由到 android.util.Log，便于 logcat 统一查看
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

    /**
     * 处理启动源端/接收端与停止命令（主线程）：先提升前台通知，成功后把耗时的会话启动投递到 worker；
     * 已有会话运行时只重申前台通知；始终返回 START_NOT_STICKY，避免系统重建时无 Intent 重启空会话。
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 无 Intent（系统重建等异常场景）：直接停止，避免无会话空转
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent.action) {
            ACTION_START_SOURCE -> {
                // 已有会话（含启动中）时不重复启动，仅重申前台通知满足系统对每次启动的约束
                if (SyncRuntime.status.value.running) {
                    reaffirmForeground()
                    return START_NOT_STICKY
                }
                // Android 14+：源端同时使用媒体播放与媒体投影，需声明对应的前台服务类型
                val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                if (!promoteForeground(types, SyncRole.SOURCE, "正在启动…")) {
                    return START_NOT_STICKY
                }
                // 立即发布启动中状态：阻止重复启动/运行中切换角色，并让 UI 显示进度；
                // 同时带上本次请求的音质档位与传输策略，避免启动期间 UI 选择器闪回默认值
                SyncRuntime.publish(
                    SyncStatus(
                        role = SyncRole.SOURCE,
                        running = true,
                        stateText = "正在启动…",
                        quality = AudioQuality.fromKey(intent.getStringExtra(EXTRA_QUALITY)),
                        transportPolicy = TransportPolicy.fromKey(intent.getStringExtra(EXTRA_TRANSPORT_POLICY)),
                    ),
                )
                submitWorker { handleStartSource(intent) }
            }
            ACTION_START_RECEIVER -> {
                // 同源端：已在运行则仅重申前台通知
                if (SyncRuntime.status.value.running) {
                    reaffirmForeground()
                    return START_NOT_STICKY
                }
                // 接收端只涉及音频播放，仅声明 mediaPlayback 类型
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
                // 停止同样投递到 worker 串行执行，保证与前一次启动不交错
                submitWorker {
                    stopSessionInternal(resetRuntime = true)
                    finishForegroundAndService()
                }
            }
            else -> {
                // 未知 action：未处于前台时直接结束服务
                if (!notificationActive) stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    /** 向单线程 worker 投递任务；执行器已关闭等异常仅记录日志，不向上抛出。 */
    private fun submitWorker(task: () -> Unit) {
        try {
            worker.execute(task)
        } catch (t: Throwable) {
            AppLog.w(TAG, "投递后台任务失败：${t.message}")
        }
    }

    /**
     * worker 线程执行源端启动：清理旧会话，校验授权数据并获取 MediaProjection，注册系统停止回调，
     * 获取系统锁后创建并启动 SyncEngine；任一步失败都会释放资源并结束服务。
     */
    private fun handleStartSource(intent: Intent) {
        // 先清理可能残留的旧会话（保留当前“正在启动…”状态）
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
        // 系统回收投影（用户停止录屏/权限撤销）时，仅当仍是当前投影才停止会话，避免误停新会话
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
        // 开始采集前获取唤醒/Wi-Fi/组播锁
        acquireLocks()

        val deviceName = intent.getStringExtra(EXTRA_DEVICE_NAME) ?: Build.MODEL ?: "Android"
        // 读取本次请求的音质档位与传输策略；缺失或非法值由 fromKey 回退默认（标准 / 自动）
        val quality = AudioQuality.fromKey(intent.getStringExtra(EXTRA_QUALITY))
        val transportPolicy = TransportPolicy.fromKey(intent.getStringExtra(EXTRA_TRANSPORT_POLICY))
        val eng = SyncEngine(applicationContext)
        engine = eng
        val ok = eng.startSource(proj, deviceName, quality, transportPolicy)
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

    /** worker 线程执行接收端启动：清理旧会话、校验源地址、获取系统锁并启动 SyncEngine；失败时回滚并结束服务。 */
    private fun handleStartReceiver(intent: Intent) {
        stopSessionInternal(resetRuntime = false)

        val host = intent.getStringExtra(EXTRA_HOST) ?: ""
        val port = intent.getIntExtra(EXTRA_PORT, UdpPort.AUDIO_PORT)
        // 缺少源地址时无需获取系统锁，直接失败收尾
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
            // 记录前台类型与初始通知键，供后续重申前台与通知去重使用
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
        // 从未进入前台时无可重申，直接返回
        if (!notificationActive || foregroundTypes == 0) return
        try {
            val status = SyncRuntime.status.value
            startForeground(NOTIFICATION_ID, buildNotification(status), foregroundTypes)
            lastNotifiedKey = notificationKeyOf(status)
        } catch (_: Throwable) {
        }
    }

    /** 启动失败统一收尾：释放投影与系统锁、发布失败状态并退出前台服务。 */
    private fun failStart(role: SyncRole, message: String) {
        AppLog.e(TAG, message)
        releaseProjection()
        releaseLocks()
        SyncRuntime.publish(
            SyncStatus(role = role, running = false, stateText = "启动失败", message = message),
        )
        finishForegroundAndService()
    }

    /** 在主线程退出前台并停止服务；投递后再次检查 notificationActive，避免误停期间刚启动的新会话。 */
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

    /** 停止并释放当前引擎、MediaProjection 与系统锁；resetRuntime 为 true 时把运行状态重置为默认值。 */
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

    /** 获取会话所需的 WakeLock、高性能 WifiLock 与 MulticastLock（均为非引用计数）；单项失败仅记录日志并继续。 */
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

    /** 释放并清空所有系统锁；每把锁独立 try/catch，避免单次异常影响其余锁释放。 */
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

    /** 注销回调并停止当前 MediaProjection，随后清空引用；异常忽略，确保释放流程走完。 */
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

    /** 兼容各 Android 版本读取 MediaProjection 授权结果 Intent（Android 13+ 使用类型安全 API），异常返回 null。 */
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

    /** 从状态快照中提取用于通知去重的关键字段（含语言，切换语言后下一次刷新会重绘通知）。 */
    private fun notificationKeyOf(status: SyncStatus) =
        NotificationKey(
            role = status.role,
            stateText = status.stateText,
            message = status.message,
            language = AppLanguage.load(this).key,
        )

    /** 立即提交当前状态对应的通知；仅在提交成功后更新去重键，失败时保留旧键以便周期任务重试。 */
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

    /** 构建常驻前台通知：角色标题、状态/错误文案、点击回到主界面以及“停止”动作按钮。 */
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
        // 通知文案使用当前语言资源（AppLanguage 包装后的 Context）
        val lctx = AppLanguage.wrap(this)
        val res = lctx.resources
        val roleName = res.getString(if (status.role == SyncRole.SOURCE) R.string.role_source_short else R.string.role_receiver_short)
        val stateText = TextLocalizer.state(res, status.stateText)
        val msgText = TextLocalizer.message(res, status.message)
        val text = if (msgText.isNotBlank()) "$stateText · $msgText" else stateText
        return NotificationCompat.Builder(lctx, CHANNEL_ID)
            .setContentTitle(res.getString(R.string.notification_title_fmt, roleName))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, res.getString(R.string.notification_stop), stopIntent)
            .build()
    }

    /** 创建低重要性通知渠道（已存在则跳过），供前台服务常驻通知使用。 */
    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val lctx = AppLanguage.wrap(this)
        val channel = NotificationChannel(
            CHANNEL_ID,
            lctx.getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = lctx.getString(R.string.notification_channel_desc)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(channel)
    }

    /** 服务销毁：停止通知刷新，尽量在 worker 上停止会话并关闭执行器；执行器已关闭时退化为同步清理。 */
    override fun onDestroy() {
        handler.removeCallbacks(updater)
        try {
            worker.execute { stopSessionInternal(resetRuntime = false) }
        } catch (_: Throwable) {
            // worker 已关闭（如重复销毁）：在当前线程直接清理，避免投影/系统锁泄漏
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
        /** 日志标签。 */
        private const val TAG = "SyncService"
        /** 前台服务通知渠道 ID。 */
        private const val CHANNEL_ID = "minisync_service"
        /** 前台服务常驻通知 ID。 */
        private const val NOTIFICATION_ID = 2001
        /** 启动发送端命令。 */
        const val ACTION_START_SOURCE = "com.audiostream.minisync.action.START_SOURCE"
        /** 启动接收端命令。 */
        const val ACTION_START_RECEIVER = "com.audiostream.minisync.action.START_RECEIVER"
        /** 停止会话命令。 */
        const val ACTION_STOP = "com.audiostream.minisync.action.STOP"
        /** Intent 附加项：MediaProjection 授权 resultCode。 */
        const val EXTRA_RESULT_CODE = "resultCode"
        /** Intent 附加项：MediaProjection 授权结果 Intent。 */
        const val EXTRA_RESULT_DATA = "resultData"
        /** Intent 附加项：设备展示名。 */
        const val EXTRA_DEVICE_NAME = "deviceName"
        /** Intent 附加项：源端主机地址。 */
        const val EXTRA_HOST = "host"
        /** Intent 附加项：源端音频端口。 */
        const val EXTRA_PORT = "port"
        /** Intent 附加项：源端音质档位（取 AudioQuality.name，缺失/非法回退默认档位）。 */
        const val EXTRA_QUALITY = "quality"
        /** Intent 附加项：源端传输策略（取 TransportPolicy.name，缺失/非法回退自动）。 */
        const val EXTRA_TRANSPORT_POLICY = "transportPolicy"

        /** 构造启动发送端的 Intent 并通过 startForegroundService 拉起服务；启动失败返回 false。 */
        fun startSource(
            context: Context,
            resultCode: Int,
            resultData: Intent,
            deviceName: String,
            quality: AudioQuality = AudioQuality.DEFAULT,
            transportPolicy: TransportPolicy = TransportPolicy.DEFAULT,
        ): Boolean {
            return try {
                val intent = Intent(context, SyncService::class.java)
                    .setAction(ACTION_START_SOURCE)
                    .putExtra(EXTRA_RESULT_CODE, resultCode)
                    .putExtra(EXTRA_RESULT_DATA, resultData)
                    .putExtra(EXTRA_DEVICE_NAME, deviceName)
                    .putExtra(EXTRA_QUALITY, quality.name)
                    .putExtra(EXTRA_TRANSPORT_POLICY, transportPolicy.name)
                context.startForegroundService(intent)
                true
            } catch (t: Throwable) {
                AppLog.e(TAG, "启动发送端服务失败：${t.message}")
                false
            }
        }

        /** 构造启动接收端的 Intent 并通过 startForegroundService 拉起服务；启动失败返回 false。 */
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

        /** 请求停止会话：优先用 startService 发送停止命令以走正常的通知/前台收尾流程，失败时退回 stopService 直接结束。 */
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
