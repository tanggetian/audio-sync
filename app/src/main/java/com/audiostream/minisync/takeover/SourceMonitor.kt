package com.audiostream.minisync.takeover

import android.content.Context
import android.media.AudioAttributes
import com.audiostream.minisync.core.AppLog
import com.audiostream.minisync.core.MonotonicClock
import com.audiostream.minisync.playback.AudioPlayer

/**
 * 源端「接管本机发声」：
 * 检测到系统音频采集里有媒体声音后静音 STREAM_MUSIC，把采集到的 PCM 用 USAGE_ALARM 流
 * 在 captureTs + D - 输出延迟 时刻延迟播放，使本机与接收端同一时间轴出声；
 * 静音后验证采集是否仍可用（部分 ROM 静音会切断采集）；接管期间调节音量不停止接管。
 */
class SourceMonitor(
    context: Context,
    sampleRate: Int,
    frameDurationMs: Int,
    private val scheduleDelayUs: () -> Long,
) {
    private val mute = LocalAudioMute(context)
    private val player = AudioPlayer(
        sampleRate = sampleRate,
        channelCount = 2,
        frameDurationMs = frameDurationMs,
        usage = AudioAttributes.USAGE_ALARM,
        contentType = AudioAttributes.CONTENT_TYPE_MUSIC,
        outputLatencyHintMs = AudioPlayer.queryOutputLatencyMs(context),
    )

    private enum class Phase { WAITING, STARTING, PREPARING, VERIFYING, ACTIVE, STOPPED }
    private class Frame(val pcm: ByteArray, val captureTsUs: Long)

    private val lock = Object()
    private val pending = ArrayDeque<Frame>()
    private var thread: Thread? = null

    @Volatile private var running = false
    @Volatile private var phase = Phase.STOPPED
    @Volatile
    var status: LocalMonitorStatus = LocalMonitorStatus.DISABLED
        private set

    private var consecutiveSignal = 0
    private var verifySignalRun = 0
    private var verifySilentFrames = 0
    private var verifyFailures = 0
    @Volatile private var rearmBlockedUntilUs = 0L
    private var mutedAtUs = 0L
    private var phaseStartedUs = 0L
    private var outputLatencyUs = 0L
    private var lastUnmuteCheckUs = 0L

    fun start() {
        synchronized(lock) {
            pending.clear()
            consecutiveSignal = 0
            verifySignalRun = 0
            verifySilentFrames = 0
            verifyFailures = 0
            rearmBlockedUntilUs = 0L
            mutedAtUs = 0L
            phaseStartedUs = 0L
            outputLatencyUs = 0L
            lastUnmuteCheckUs = 0L
            phase = Phase.WAITING
        }
        if (!mute.isAlarmAudible()) {
            status = LocalMonitorStatus.ALARM_SILENT
            phase = Phase.STOPPED
            AppLog.w(TAG, "闹钟音量为 0，放弃接管本机发声")
            return
        }
        status = LocalMonitorStatus.WAITING
        running = true
        thread = Thread({ loop() }, "SourceMonitor").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }
        AppLog.i(TAG, "本机发声接管已启用，等待媒体声音")
    }

    /** 采集线程回调：只做拷贝与能量判断，不做阻塞操作。 */
    fun onCapturedFrame(data: ByteArray, size: Int, captureTsUs: Long) {
        if (!running) return
        val safeSize = size.coerceIn(0, data.size)
        if (safeSize <= 0) return
        val rms = SourceMonitorMath.pcmRms(data, safeSize)
        val copy = data.copyOf(safeSize)
        synchronized(lock) {
            if (!running) return
            if (pending.size >= SourceMonitorMath.MAX_PENDING_FRAMES) pending.removeFirst()
            pending.addLast(Frame(copy, captureTsUs))
            when (phase) {
                Phase.WAITING -> {
                    if (captureTsUs < rearmBlockedUntilUs) {
                        // 冷却期内不触发重新接管，避免 ROM 静音立即切采集导致快速死循环
                        consecutiveSignal = 0
                    } else if (SourceMonitorMath.isStartSignal(rms)) {
                        consecutiveSignal++
                        if (consecutiveSignal >= SourceMonitorMath.TRIGGER_CONSECUTIVE_FRAMES) {
                            phase = Phase.STARTING
                        }
                    } else {
                        consecutiveSignal = 0
                    }
                }
                Phase.VERIFYING -> {
                    if (captureTsUs > mutedAtUs + SourceMonitorMath.VERIFY_GUARD_US) {
                        if (SourceMonitorMath.isNonSilent(rms)) {
                            verifySignalRun++
                            verifySilentFrames = 0
                        } else {
                            verifySignalRun = 0
                            verifySilentFrames++
                        }
                    }
                }
                else -> Unit
            }
        }
    }

    private fun loop() {
        try {
            loopBody()
        } catch (t: Throwable) {
            AppLog.e(TAG, "接管线程异常：${t.message}")
            if (running) cleanupTakeover(LocalMonitorStatus.FAILED)
        }
    }

    private fun loopBody() {
        while (running) {
            val now = MonotonicClock.nowUs()
            var prepare = false
            var enforceMute = false
            var submitDue = false
            var rearmFailure = false
            var playerDead = false
            synchronized(lock) {
                when (phase) {
                    Phase.STARTING -> {
                        phase = Phase.PREPARING
                        prepare = true
                    }
                    Phase.VERIFYING -> {
                        if (now - lastUnmuteCheckUs >= SourceMonitorMath.UNMUTE_CHECK_INTERVAL_US) {
                            lastUnmuteCheckUs = now
                            enforceMute = true
                        }
                        if (!player.isRunning()) {
                            playerDead = true
                        } else if (verifySignalRun >= SourceMonitorMath.VERIFY_SIGNAL_FRAMES) {
                            phase = Phase.ACTIVE
                            status = LocalMonitorStatus.ACTIVE
                            verifyFailures = 0
                            AppLog.i(TAG, "接管生效：静音后仍能采集，已切换为闹钟流延迟播放")
                        } else if (verifySilentFrames >= SourceMonitorMath.VERIFY_SILENT_FRAMES ||
                            now - phaseStartedUs > SourceMonitorMath.VERIFY_TIMEOUT_US
                        ) {
                            rearmFailure = true
                        }
                    }
                    Phase.ACTIVE -> {
                        if (!player.isRunning()) {
                            playerDead = true
                        } else if (now - lastUnmuteCheckUs >= SourceMonitorMath.UNMUTE_CHECK_INTERVAL_US) {
                            lastUnmuteCheckUs = now
                            enforceMute = true
                        }
                    }
                    else -> Unit
                }
                if ((phase == Phase.VERIFYING || phase == Phase.ACTIVE) &&
                    !rearmFailure && !playerDead && !prepare
                ) {
                    submitDue = true
                }
            }
            // AudioManager binder 调用与 scheduleDelayUs 回调一律在锁外执行
            if (enforceMute && !playerDead && !rearmFailure) {
                try {
                    mute.enforceMuteAndSyncAlarmVolume()
                } catch (t: Throwable) {
                    AppLog.w(TAG, "音量同步异常：${t.message}")
                }
            }
            if (rearmFailure) {
                handleVerifyFailure()
                if (!running) break
                continue
            }
            if (prepare) {
                val ok = prepareTakeover()
                var rollbackAfterPrepare = false
                synchronized(lock) {
                    if (ok) {
                        if (running) {
                            phase = Phase.VERIFYING
                            status = LocalMonitorStatus.VERIFYING
                            verifySignalRun = 0
                            verifySilentFrames = 0
                            mutedAtUs = MonotonicClock.nowUs()
                            phaseStartedUs = mutedAtUs
                            outputLatencyUs = SourceMonitorMath.clampOutputLatencyMs(
                                player.outputLatencyMs(),
                            ) * 1000L
                            lastUnmuteCheckUs = mutedAtUs
                        } else {
                            phase = Phase.STOPPED
                            rollbackAfterPrepare = true
                        }
                    } else {
                        phase = Phase.STOPPED
                        running = false
                    }
                }
                if (rollbackAfterPrepare) rollbackTakeover()
                continue
            }
            if (submitDue) {
                val delayUs = scheduleDelayUs()
                synchronized(lock) {
                    if (phase == Phase.VERIFYING || phase == Phase.ACTIVE) {
                        submitDueLocked(now, delayUs)
                    }
                }
            }
            if (playerDead) {
                cleanupTakeover(LocalMonitorStatus.FAILED)
                continue
            }
            try {
                Thread.sleep(2)
            } catch (e: InterruptedException) {
                break
            }
        }
    }

    private fun submitDueLocked(nowUs: Long, delayUs: Long) {
        while (pending.isNotEmpty()) {
            val frame = pending.first()
            val dueUs = SourceMonitorMath.submitDueUs(frame.captureTsUs, delayUs, outputLatencyUs)
            if (nowUs < dueUs) break
            pending.removeFirst()
            if (SourceMonitorMath.isLate(nowUs, dueUs)) continue
            player.submit(frame.pcm, frame.pcm.size)
        }
    }

    /** 验证失败：最多 3 次，前两次冷却 2s 后重武装；第 3 次终态停止接管。 */
    private fun handleVerifyFailure() {
        val rearm: Boolean
        synchronized(lock) {
            pending.clear()
            consecutiveSignal = 0
            verifySignalRun = 0
            verifySilentFrames = 0
            verifyFailures++
            rearm = verifyFailures < MAX_VERIFY_FAILURES
            if (rearm) {
                phase = Phase.WAITING
                status = LocalMonitorStatus.WAITING
                rearmBlockedUntilUs = MonotonicClock.nowUs() + REARM_COOLDOWN_US
            } else {
                phase = Phase.STOPPED
                running = false
            }
        }
        rollbackTakeover()
        if (rearm) {
            AppLog.w(TAG, "静音后采集不可用（第 $verifyFailures 次），冷却后重新等待媒体声音")
        } else {
            synchronized(lock) {
                // stop() 的 join 超时兜底可能已写入 DISABLED，避免终态误覆盖
                if (status != LocalMonitorStatus.DISABLED) {
                    status = LocalMonitorStatus.CAPTURE_SILENCED
                }
            }
            AppLog.w(TAG, "本机发声接管失败：连续 $verifyFailures 次静音后无法采集")
        }
    }

    private fun rollbackTakeover() {
        try {
            player.stop()
        } catch (_: Throwable) {
        }
        try {
            mute.restore()
        } catch (_: Throwable) {
        }
    }

    private fun prepareTakeover(): Boolean {
        if (!running) return false
        if (!mute.isAlarmAudible()) {
            status = LocalMonitorStatus.ALARM_SILENT
            return false
        }
        if (!player.init()) {
            status = LocalMonitorStatus.FAILED
            AppLog.w(TAG, "延迟播放初始化失败，不静音本机")
            return false
        }
        player.start()
        if (!player.isRunning()) {
            player.stop()
            status = LocalMonitorStatus.FAILED
            return false
        }
        if (!mute.muteForTakeover()) {
            player.stop()
            status = LocalMonitorStatus.CANNOT_MUTE
            AppLog.w(TAG, "无法静音媒体流（原本静音或音量固定）")
            return false
        }
        if (!running) {
            // stop() 可能在静音期间并发完成：这里再次回滚，避免遗留持久静音
            rollbackTakeover()
            return false
        }
        AppLog.i(TAG, "已静音媒体流，开始验证采集是否仍然可用")
        return true
    }

    private fun cleanupTakeover(finalStatus: LocalMonitorStatus) {
        AppLog.w(TAG, "本机发声接管结束：${finalStatus.displayName}")
        try {
            player.stop()
        } catch (_: Throwable) {
        }
        mute.restore()
        synchronized(lock) {
            pending.clear()
            phase = Phase.STOPPED
            running = false
            // 与 handleVerifyFailure 相同：stop() 的 join 超时兜底已写入 DISABLED 时不覆盖
            if (status != LocalMonitorStatus.DISABLED) {
                status = finalStatus
            }
        }
    }

    fun stop() {
        running = false
        try {
            thread?.interrupt()
            thread?.join(1000)
        } catch (_: InterruptedException) {
        } catch (_: Throwable) {
        }
        thread = null
        try {
            player.stop()
        } catch (_: Throwable) {
        }
        mute.restore()
        synchronized(lock) {
            pending.clear()
            phase = Phase.STOPPED
            status = LocalMonitorStatus.DISABLED
            verifyFailures = 0
            rearmBlockedUntilUs = 0L
        }
    }

    companion object {
        private const val TAG = "SourceMonitor"
        private const val MAX_VERIFY_FAILURES = 3
        private const val REARM_COOLDOWN_US = 2_000_000L
    }
}
