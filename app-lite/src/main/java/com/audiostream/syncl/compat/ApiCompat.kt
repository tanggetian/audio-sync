package com.audiostream.syncl.compat

import android.Manifest
import android.annotation.TargetApi
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import com.audiostream.minisync.core.AppLanguage
import com.audiostream.syncl.R

/**
 * 高版本 Android API 的隔离封装。
 *
 * Android 5.1（API 22）的 ART 在类校验/解析阶段可能对不存在的新 API 报错，
 * 因此把 NotificationChannel、startForeground(…, type)、startForegroundService、
 * POST_NOTIFICATIONS 运行时权限等调用放进仅在对应版本才加载的独立对象中；
 * 旧系统运行路径永远不会加载这些类。
 */
@TargetApi(26)
internal object Api26 {
    /** 前台服务通知渠道 ID（与旧版通知去重键无关）。 */
    const val CHANNEL_ID = "syncl_service"

    /** 创建低重要性通知渠道（已存在则跳过），供前台服务常驻通知使用；名称按当前语言本地化。 */
    fun createChannel(context: Context, manager: NotificationManager) {
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val lctx = AppLanguage.wrap(context)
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

    /** Android 8+ 启动前台服务（5 秒内必须调用 startForeground）。 */
    fun startForegroundService(context: Context, intent: Intent) {
        context.startForegroundService(intent)
    }

    /** 使用通知渠道构建常驻通知。 */
    @Suppress("DEPRECATION")
    fun buildNotification(
        context: Context,
        title: String,
        text: String,
        contentIntent: PendingIntent,
        stopIntent: PendingIntent,
        stopLabel: String,
    ): Notification {
        return Notification.Builder(context, CHANNEL_ID)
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

/** Android 10+ 带 foregroundServiceType 的前台服务提升（声明 mediaPlayback 类型）。 */
@TargetApi(29)
internal object Api29 {
    fun startForeground(service: Service, id: Int, notification: Notification) {
        service.startForeground(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
    }
}

/** Android 13+ 通知运行时权限（拒绝也允许前台服务运行，只是通知栏不显示）。 */
@TargetApi(33)
internal object Api33 {
    fun hasNotificationPermission(activity: Activity): Boolean =
        activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun requestNotificationPermission(activity: Activity, requestCode: Int) {
        activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), requestCode)
    }
}
