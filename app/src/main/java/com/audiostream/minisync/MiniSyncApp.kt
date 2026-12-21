package com.audiostream.minisync

import android.app.Application
import com.audiostream.minisync.takeover.LocalAudioMute

/** 进程启动兜底：恢复上次进程被杀时遗留的媒体流静音。 */
class MiniSyncApp : Application() {
    override fun onCreate() {
        super.onCreate()
        LocalAudioMute.restoreStaleIfNeeded(this)
    }
}
