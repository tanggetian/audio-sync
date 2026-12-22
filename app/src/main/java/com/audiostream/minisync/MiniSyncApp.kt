package com.audiostream.minisync

import android.app.Application
import com.audiostream.minisync.takeover.LocalAudioMute

/** 应用入口 Application：负责进程级兜底初始化（恢复上次进程被杀时遗留的媒体流静音）。 */
class MiniSyncApp : Application() {
    /** 进程创建时调用：在任意界面启动前恢复遗留的静音状态，避免整机媒体长期无声。 */
    override fun onCreate() {
        super.onCreate()
        LocalAudioMute.restoreStaleIfNeeded(this)
    }
}
