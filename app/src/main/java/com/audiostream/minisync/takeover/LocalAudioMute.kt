package com.audiostream.minisync.takeover

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Build
import com.audiostream.minisync.core.AppLog

/**
 * 源端接管本机发声时对媒体流的静音/恢复。
 * 普通应用只能静音整条 STREAM_MUSIC，因此用 SharedPreferences 记录原音量并在下次启动兜底恢复。
 * 接管期间监听音量变化广播，把媒体档位变化换算到闹钟流并立刻重新静音媒体流。
 * 所有静音/恢复/兜底检查共用进程级锁，避免 Activity 重建时的兜底恢复与接管静音交错误恢复。
 */
class LocalAudioMute(context: Context) {
    // 应用上下文、系统音频服务与偏好存储：偏好记录是否由本应用静音及原始媒体音量，用于进程被杀后的兜底恢复
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // 本实例是否正由本应用保持媒体静音（在 STATE_LOCK 内读写）
    @Volatile
    private var mutedByUs = false
    // 接管期间最近一次记录的媒体音量档位，-1 表示未记录
    private var lastMediaVolume: Int = -1
    // 音量变化广播是否已注册（避免重复注册/注销）
    private var receiverRegistered = false

    /** 音量变化广播接收器：接管期间把用户调整媒体音量的动作换算为闹钟音量变化并保持媒体静音。 */
    private val volumeReceiver = object : BroadcastReceiver() {
        /** 只处理媒体流（STREAM_MUSIC）的音量变化，新音量大于 0 时交给 applyExternalMediaVolume。 */
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_VOLUME_CHANGED) return
            val stream = intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, -1)
            if (stream != AudioManager.STREAM_MUSIC) return
            val newVolume = intent.getIntExtra(EXTRA_VOLUME_STREAM_VALUE, -1)
            if (newVolume <= 0) return
            applyExternalMediaVolume(newVolume)
        }
    }

    /** 判断媒体流是否静音（静音标志或音量为 0）；服务缺失或异常时保守返回 true。 */
    fun isMediaSilent(): Boolean {
        val am = audioManager ?: return true
        return try {
            am.isStreamMute(AudioManager.STREAM_MUSIC) ||
                am.getStreamVolume(AudioManager.STREAM_MUSIC) <= 0
        } catch (t: Throwable) {
            true
        }
    }

    /** 判断闹钟流是否可发声（未静音且音量大于 0）；服务缺失或异常返回 false。 */
    fun isAlarmAudible(): Boolean {
        val am = audioManager ?: return false
        return try {
            !am.isStreamMute(AudioManager.STREAM_ALARM) &&
                am.getStreamVolume(AudioManager.STREAM_ALARM) > 0
        } catch (t: Throwable) {
            false
        }
    }

    /** 接管开始：保存原音量并静音 STREAM_MUSIC；失败或原本已静音时返回 false。 */
    fun muteForTakeover(): Boolean = synchronized(STATE_LOCK) {
        val am = audioManager ?: return@synchronized false
        if (isMediaSilent()) return@synchronized false
        var original = -1
        try {
            if (am.isVolumeFixed) return@synchronized false
            original = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (original <= 0) return@synchronized false
            lastMediaVolume = original
            // 先置进程内接管标记再持久化，避免 Activity 兜底恢复在提交与置位之间误恢复
            takeoverActive = true
            prefs.edit()
                .putBoolean(KEY_MUTED, true)
                .putInt(KEY_VOLUME, original)
                .commit()
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
            if (!isMediaSilent()) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            }
            mutedByUs = true
            val silent = isMediaSilent()
            if (silent) {
                registerVolumeReceiver()
                true
            } else {
                // 无法确认静音：恢复原音量并清掉持久标记，避免下次启动误恢复
                mutedByUs = false
                lastMediaVolume = -1
                takeoverActive = false
                unregisterVolumeReceiver()
                restoreMediaVolumeLocked(am, original)
                prefs.edit().remove(KEY_MUTED).remove(KEY_VOLUME).commit()
                false
            }
        } catch (t: Throwable) {
            AppLog.w(TAG, "静音媒体流失败：${t.message}")
            unregisterVolumeReceiver()
            mutedByUs = false
            lastMediaVolume = -1
            takeoverActive = false
            try {
                if (isMediaSilent()) restoreMediaVolumeLocked(am, original)
            } catch (_: Throwable) {
            }
            prefs.edit().remove(KEY_MUTED).remove(KEY_VOLUME).commit()
            false
        }
    }

    /** 是否由本应用静音但媒体流已被外部解除静音（供周期兜底检查）。 */
    fun isExternallyUnmuted(): Boolean = mutedByUs && !isMediaSilent()

    /** 周期性兜底检查：媒体流被外部解除静音时换算音量并重新静音，不停止接管。 */
    fun enforceMuteAndSyncAlarmVolume() {
        synchronized(STATE_LOCK) {
            val am = audioManager ?: return
            if (!isExternallyUnmuted()) return
            val newMedia = try {
                am.getStreamVolume(AudioManager.STREAM_MUSIC)
            } catch (t: Throwable) {
                return
            }
            applyExternalMediaVolume(newMedia)
        }
    }

    /** 持有 STATE_LOCK 时把外部媒体音量变化换算为闹钟音量档位变化（至少 1 档），并重新静音媒体流。 */
    private fun applyExternalMediaVolume(newVolume: Int) {
        synchronized(STATE_LOCK) {
            if (!mutedByUs || newVolume <= 0) return
            val am = audioManager ?: return
            try {
                val maxMedia = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                val maxAlarm = am.getStreamMaxVolume(AudioManager.STREAM_ALARM).coerceAtLeast(1)
                val prev = if (lastMediaVolume >= 0) lastMediaVolume else prefs.getInt(KEY_VOLUME, newVolume)
                var delta = if (newVolume == prev) {
                    0
                } else {
                    SourceMonitorMath.alarmVolumeDeltaForMediaChange(prev, newVolume, maxMedia, maxAlarm)
                }
                // 边界修正：媒体从较高档位降到最低档附近时，档位变化按 +1 处理
                if (delta < 0 && prev > 2 && newVolume <= 1) delta = 1
                if (delta != 0) {
                    val currentAlarm = am.getStreamVolume(AudioManager.STREAM_ALARM)
                    val target = (currentAlarm + delta).coerceIn(0, maxAlarm)
                    am.setStreamVolume(AudioManager.STREAM_ALARM, target, 0)
                    AppLog.i(TAG, "接管期间调节音量：媒体 $prev→$newVolume，闹钟音量 → $target/$maxAlarm")
                }
                // 记录最新媒体音量并再次静音媒体流，维持接管状态
                lastMediaVolume = newVolume
                reMuteMedia(am)
            } catch (t: Throwable) {
                AppLog.w(TAG, "同步音量失败：${t.message}")
                try { reMuteMedia(am) } catch (_: Throwable) {}
            }
        }
    }

    /** 注册媒体音量变化广播；Android 13+ 使用 RECEIVER_NOT_EXPORTED；已注册时直接返回。 */
    private fun registerVolumeReceiver() {
        if (receiverRegistered) return
        try {
            val filter = IntentFilter(ACTION_VOLUME_CHANGED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(volumeReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                appContext.registerReceiver(volumeReceiver, filter)
            }
            receiverRegistered = true
        } catch (t: Throwable) {
            AppLog.w(TAG, "注册音量变化监听失败：${t.message}")
        }
    }

    /** 注销媒体音量变化广播并复位注册标志；未注册或注销异常时安全忽略。 */
    private fun unregisterVolumeReceiver() {
        if (!receiverRegistered) return
        try {
            appContext.unregisterReceiver(volumeReceiver)
        } catch (_: Throwable) {
        }
        receiverRegistered = false
    }

    /** 持有 STATE_LOCK 时重新静音媒体流：先系统静音，仍不静音则直接置音量 0。 */
    private fun reMuteMedia(am: AudioManager) {
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
        if (!isMediaSilent()) {
            am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
        }
    }

    /** 持有 STATE_LOCK 时恢复媒体流音量；返回是否已确认恢复完成。 */
    private fun restoreMediaVolumeLocked(am: AudioManager, original: Int): Boolean {
        return try {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
            if (original > 0) {
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                am.setStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    original.coerceIn(1, maxOf(1, max)),
                    0,
                )
            }
            true
        } catch (t: Throwable) {
            AppLog.w(TAG, "恢复媒体音量失败：${t.message}")
            false
        }
    }

    /** 解除接管并恢复媒体流原音量：确认恢复后才清除持久化标记，失败则保留标记供下次启动重试。 */
    fun restore() {
        synchronized(STATE_LOCK) {
            unregisterVolumeReceiver()
            val wasMuted = mutedByUs || prefs.getBoolean(KEY_MUTED, false)
            if (!wasMuted) {
                mutedByUs = false
                takeoverActive = false
                return
            }
            val original = prefs.getInt(KEY_VOLUME, -1)
            val am = audioManager
            val restored = when {
                am == null -> false
                isMediaSilent() -> restoreMediaVolumeLocked(am, original)
                else -> true
            }
            mutedByUs = false
            lastMediaVolume = -1
            if (restored) {
                prefs.edit().remove(KEY_MUTED).remove(KEY_VOLUME).commit()
            } else {
                // 恢复音量失败时保留持久化标记，下次启动/界面重建继续兜底恢复
                AppLog.w(TAG, "媒体音量恢复未完成，保留持久化标记待重试")
            }
            // 恢复到持久化状态清理完成后再清进程内标记，避免中途重建被误判为遗留静音
            takeoverActive = false
        }
    }

    /** 偏好键、系统音量广播常量及进程级接管状态与锁。 */
    companion object {
        // 日志 TAG
        private const val TAG = "LocalAudioMute"
        // 记录接管静音状态的 SharedPreferences 文件名
        private const val PREFS_NAME = "local_audio_mute"
        /** 偏好键：是否处于接管静音。 */
        private const val KEY_MUTED = "muted"
        /** 偏好键：接管前的媒体原音量档位。 */
        private const val KEY_VOLUME = "original_volume"
        /** 系统音量变化广播的 Action 与附加字段名（字符串与系统常量一致，避免引用隐藏 API）。 */
        private const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        private const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        private const val EXTRA_VOLUME_STREAM_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"

        /** 进程内静音/恢复/兜底检查共用的锁。 */
        private val STATE_LOCK = Any()

        /** 当前进程内是否正处于接管静音（用于 Activity 重建时不误恢复）。 */
        @Volatile
        private var takeoverActive = false

        /** 当前进程内是否正处于接管静音（供 Activity 重建时判断是否需要兜底恢复）。 */
        fun isTakeoverActive(): Boolean = takeoverActive

        /** 进程启动/界面创建时调用：若上次进程被杀时仍处于接管静音，恢复原音量。 */
        fun restoreStaleIfNeeded(context: Context) {
            val app = context.applicationContext
            synchronized(STATE_LOCK) {
                if (takeoverActive) return
                val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                if (!prefs.getBoolean(KEY_MUTED, false)) return
                AppLog.w(TAG, "发现上次会话遗留的媒体静音，尝试恢复原音量")
                LocalAudioMute(app).restore()
            }
        }
    }
}
