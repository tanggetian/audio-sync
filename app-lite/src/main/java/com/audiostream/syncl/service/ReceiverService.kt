package com.audiostream.syncl.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import com.audiostream.syncl.MainActivity
import com.audiostream.syncl.R
import com.audiostream.syncl.compat.Api26
import com.audiostream.syncl.compat.Api29
import com.audiostream.minisync.core.AppLanguage
import com.audiostream.minisync.core.AppLog
import com.audiostream.minisync.core.Protocol
import com.audiostream.syncl.receiver.ReceiverEngine
import com.audiostream.syncl.receiver.ReceiverRuntime
import com.audiostream.syncl.receiver.ReceiverStatus
import com.audiostream.syncl.util.Localizer
import java.util.concurrent.Executors

/**
 * 接收端前台服务：持有 ReceiverEngine、唤醒/Wi-Fi/组播锁，发布常驻通知。
 *
 * 线程模型：主线程只做生命周期敏感操作（startForeground、通知、stopSelf）；
 * 会话启停、DNS 解析与系统锁操作全部在单线程 worker 顺序执行，避免主线程 ANR。
 * 兼容 Android 5.1（API 22）到 Android 14（API 34）：通知渠道、前台服务类型、
 * PendingIntent 不可变标志与 startForegroundService 均按版本分支处理。
 */
class ReceiverService : Service() {
    /** 当前会话的接收引擎；仅在 worker 线程读写，启停由其串行执行。 */
    private var engine: ReceiverEngine? = null
    /** 会话期间持有的 CPU 唤醒锁（熄屏后保持收包与播放运行）。 */
    private var wakeLock: PowerManager.WakeLock? = null
    /** 会话期间持有的高性能 Wi-Fi 锁（降低 Wi-Fi 省电策略导致的抖动）。 */
    private var wifiLock: WifiManager.WifiLock? = null
    /** 会话期间持有的组播锁（允许收发局域网组播/广播发现包）。 */
    private var multicastLock: WifiManager.MulticastLock? = null
    /** 前台通知是否处于激活状态；为 false 时周期刷新任务不更新通知。 */
    @Volatile private var notificationActive = false
    /** 上一次成功提交通知的去重键（状态文案 + 错误信息）。 */
    @Volatile private var lastNotifiedKey: String? = null
    /** 主线程 Handler：用于通知周期刷新以及切回主线程执行 stopForeground/stopSelf。 */
    private val handler = Handler(Looper.getMainLooper())
    /** 单线程执行器：所有会话启停与系统锁操作在此串行执行，避免主线程 ANR。 */
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ReceiverServiceWorker")
    }

    /** 周期性通知刷新任务：仅在通知键变化时更新通知，执行后按固定间隔重新投递自身。 */
    private val updater = object : Runnable {
        override fun run() {
            if (notificationActive) {
                val status = ReceiverRuntime.status
                if (notificationKeyOf(status) != lastNotifiedKey) {
                    updateNotificationNow(status)
                }
            }
            handler.postDelayed(this, 500L)
        }
    }

    /** 不提供绑定通信：所有交互通过 Intent 命令与 ReceiverRuntime 状态完成，返回 null。 */
    override fun onBind(intent: Intent?): IBinder? = null

    /** 服务创建：创建通知渠道并启动周期通知刷新任务。 */
    override fun onCreate() {
        super.onCreate()
        createChannel()
        handler.postDelayed(updater, 500L)
    }

    /**
     * 处理启动/停止命令（主线程）：先提升前台通知，成功后把耗时的会话启动投递到 worker；
     * 始终返回 START_NOT_STICKY，避免系统重建时无 Intent 重启空会话。
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 无 Intent（系统重建等异常场景）：直接停止，避免无会话空转
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent.action) {
            ACTION_START -> {
                // 已有会话（含启动中）时不重复启动，仅重申前台通知满足系统对每次启动的约束
                if (ReceiverRuntime.status.running) {
                    reaffirmForeground()
                    return START_NOT_STICKY
                }
                // 接收端只涉及音频播放，声明 mediaPlayback 类型
                if (!promoteForeground("正在启动…")) {
                    return START_NOT_STICKY
                }
                val host = intent.getStringExtra(EXTRA_HOST) ?: ""
                val port = intent.getIntExtra(EXTRA_PORT, Protocol.AUDIO_PORT)
                // 立即发布启动中状态，让界面显示进度并阻止重复启动
                ReceiverRuntime.publish(
                    ReceiverStatus(running = true, stateText = "正在启动…", host = host, port = port),
                )
                submitWorker { handleStart(host, port) }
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

    /** worker 线程执行接收端启动：清理旧会话、校验源地址、获取系统锁并启动接收引擎；失败时回滚并结束服务。 */
    private fun handleStart(host: String, port: Int) {
        stopSessionInternal(resetRuntime = false)

        // 缺少源地址时无需获取系统锁，直接失败收尾
        if (host.isBlank()) {
            failStart("缺少源地址")
            return
        }
        acquireLocks()
        val eng = ReceiverEngine(applicationContext)
        engine = eng
        val ok = eng.startReceiver(host, port, ReceiverEngine.loadOrCreateDeviceId(applicationContext))
        if (!ok) {
            // 引擎已自行发布失败状态，保留该状态供界面展示
            engine = null
            releaseLocks()
            finishForegroundAndService()
            return
        }
        updateNotificationNow(ReceiverRuntime.status)
    }

    /** 仅主线程调用：在 5s 内进入前台（Android 10+ 声明 mediaPlayback 类型）。 */
    private fun promoteForeground(text: String): Boolean {
        createChannel()
        val starting = ReceiverStatus(running = true, stateText = text)
        val notification = buildNotification(starting)
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                Api29.startForeground(this, NOTIFICATION_ID, notification)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            notificationActive = true
            lastNotifiedKey = notificationKeyOf(starting)
            true
        } catch (t: Throwable) {
            AppLog.e(TAG, "startForeground 失败：${t.message}")
            ReceiverRuntime.publish(
                ReceiverStatus(
                    running = false,
                    stateText = "启动失败",
                    message = "前台服务启动失败：${t.message}",
                ),
            )
            stopSelf()
            false
        }
    }

    /** 重复启动命令时重申前台通知，满足系统对每次启动的 startForeground 约束。 */
    private fun reaffirmForeground() {
        if (!notificationActive) return
        try {
            val status = ReceiverRuntime.status
            val notification = buildNotification(status)
            if (Build.VERSION.SDK_INT >= 29) {
                Api29.startForeground(this, NOTIFICATION_ID, notification)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            lastNotifiedKey = notificationKeyOf(status)
        } catch (_: Throwable) {
        }
    }

    /** 启动失败统一收尾：释放系统锁、发布失败状态并退出前台服务。 */
    private fun failStart(message: String) {
        AppLog.e(TAG, message)
        releaseLocks()
        val cur = ReceiverRuntime.status
        ReceiverRuntime.publish(
            ReceiverStatus(
                running = false,
                stateText = "启动失败",
                message = message,
                host = cur.host,
                port = cur.port,
                localIp = cur.localIp,
                delayMs = 160,
            ),
        )
        finishForegroundAndService()
    }

    /** 在主线程退出前台并停止服务；投递后再次检查 notificationActive，避免误停期间刚启动的新会话。 */
    private fun finishForegroundAndService() {
        notificationActive = false
        handler.post {
            if (!notificationActive) {
                try {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                } catch (_: Throwable) {
                }
                stopSelf()
            }
        }
    }

    /** 停止并释放当前引擎与系统锁；resetRuntime 为 true 时把运行状态重置为默认值。 */
    private fun stopSessionInternal(resetRuntime: Boolean) {
        val eng = engine
        engine = null
        try {
            eng?.stop()
        } catch (t: Throwable) {
            AppLog.w(TAG, "停止引擎异常：${t.message}")
        }
        releaseLocks()
        if (resetRuntime) ReceiverRuntime.reset()
    }

    /** 获取会话所需的 WakeLock、高性能 WifiLock 与 MulticastLock（均为非引用计数）；单项失败仅记录日志并继续。 */
    @SuppressLint("WakelockTimeout")
    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "syncl:session")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (t: Throwable) {
            AppLog.w(TAG, "获取 WakeLock 失败：${t.message}")
        }
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "syncl:wifi")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (t: Throwable) {
            AppLog.w(TAG, "获取 WifiLock 失败：${t.message}")
        }
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wm?.createMulticastLock("syncl:multicast")?.apply {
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

    /** 从状态快照中提取用于通知去重的关键字段（含语言，切换语言后下一次刷新会重绘通知）。 */
    private fun notificationKeyOf(status: ReceiverStatus): String =
        "${status.stateText}|${status.message}|${AppLanguage.load(this).key}"

    /** 立即提交当前状态对应的通知；仅在提交成功后更新去重键，失败时保留旧键以便周期任务重试。 */
    private fun updateNotificationNow(status: ReceiverStatus) {
        if (!notificationActive) return
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            manager.notify(NOTIFICATION_ID, buildNotification(status))
            lastNotifiedKey = notificationKeyOf(status)
        } catch (_: Throwable) {
        }
    }

    /** 构建常驻前台通知：标题、状态/错误文案、点击回到主界面以及“停止”动作按钮。 */
    private fun buildNotification(status: ReceiverStatus): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            pendingFlags(),
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ReceiverService::class.java).setAction(ACTION_STOP),
            pendingFlags(),
        )
        // 通知文案按当前语言资源生成
        val lctx = AppLanguage.wrap(this)
        val res = lctx.resources
        val stateText = Localizer.state(res, status.stateText)
        val msgText = Localizer.message(res, status.message)
        val text = if (msgText.isNotBlank()) "$stateText · $msgText" else stateText
        val title = res.getString(R.string.notification_title)
        val stopLabel = res.getString(R.string.stop_receive)
        return if (Build.VERSION.SDK_INT >= 26) {
            Api26.buildNotification(lctx, title, text, contentIntent, stopIntent, stopLabel)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(lctx)
                .setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_stat_sync)
                .setOngoing(true)
                .setPriority(Notification.PRIORITY_LOW)
                .setContentIntent(contentIntent)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, stopLabel, stopIntent)
                .build()
        }
    }

    /** PendingIntent 标志：Android 6.0+ 追加 FLAG_IMMUTABLE（Android 12+ 强制要求），旧系统仅用 UPDATE_CURRENT。 */
    private fun pendingFlags(): Int =
        if (Build.VERSION.SDK_INT >= 23) {
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }

    /** 创建低重要性通知渠道（Android 8+；旧系统无操作）。 */
    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            Api26.createChannel(this, manager)
        } catch (_: Throwable) {
        }
    }

    /** 服务销毁：停止通知刷新，尽量在 worker 上停止会话并释放锁；执行器已关闭时退化为同步清理。 */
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
        /** 日志标签。 */
        private const val TAG = "ReceiverService"
        /** 前台服务常驻通知 ID。 */
        private const val NOTIFICATION_ID = 2001
        /** 启动接收端命令。 */
        const val ACTION_START = "com.audiostream.syncl.action.START_RECEIVER"
        /** 停止会话命令。 */
        const val ACTION_STOP = "com.audiostream.syncl.action.STOP"
        /** Intent 附加项：源端主机地址。 */
        const val EXTRA_HOST = "host"
        /** Intent 附加项：源端音频端口。 */
        const val EXTRA_PORT = "port"

        /** 构造启动接收端的 Intent 并通过 startForegroundService（Android 8+）/startService 拉起服务。 */
        fun startReceiver(context: Context, host: String, port: Int): Boolean {
            return try {
                val intent = Intent(context, ReceiverService::class.java)
                    .setAction(ACTION_START)
                    .putExtra(EXTRA_HOST, host)
                    .putExtra(EXTRA_PORT, port)
                if (Build.VERSION.SDK_INT >= 26) {
                    Api26.startForegroundService(context, intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (t: Throwable) {
                AppLog.e(TAG, "启动接收端服务失败：${t.message}")
                false
            }
        }

        /** 请求停止会话：优先用 startService 发送停止命令走正常通知/前台收尾流程，失败时退回 stopService。 */
        fun requestStop(context: Context) {
            try {
                context.startService(
                    Intent(context, ReceiverService::class.java).setAction(ACTION_STOP),
                )
            } catch (t: Throwable) {
                try {
                    context.stopService(Intent(context, ReceiverService::class.java))
                } catch (_: Throwable) {
                }
                // 服务未正常走收尾流程时，至少把状态复位，避免界面停留在运行中
                ReceiverRuntime.reset()
            }
        }
    }
}
