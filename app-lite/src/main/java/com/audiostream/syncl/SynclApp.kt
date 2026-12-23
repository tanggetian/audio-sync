package com.audiostream.syncl

import android.app.Application
import android.util.Log
import com.audiostream.minisync.core.AppLog

/** 应用入口：将核心层 AppLog 路由到 android.util.Log，便于 logcat 统一查看。 */
class SynclApp : Application() {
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
    }
}
