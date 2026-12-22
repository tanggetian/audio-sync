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

    /**
     * 接管状态机阶段：WAITING 监听媒体声 → STARTING 触发接管 → PREPARING 初始化播放器并静音
     * → VERIFYING 静音后验证采集仍可用 → ACTIVE 延迟播放已对齐；STOPPED 为未运行或终态。
     */
    private enum class Phase { WAITING, STARTING, PREPARING, VERIFYING, ACTIVE, STOPPED }
    /** 待延迟播放的采集帧拷贝及其采集时间戳。 */
    private class Frame(val pcm: ByteArray, val captureTsUs: Long)

    // 保护 pending 与状态机可变状态的锁；AudioManager 调用和 scheduleDelayUs 回调必须在锁外执行
    private val lock = Object()
    // 待延迟提交的采集帧队列（按采集时间戳有序），超过 SourceMonitorMath.MAX_PENDING_FRAMES 时丢最旧
    private val pending = ArrayDeque<Frame>()
    // 接管状态机线程（约 2ms 循环），守护线程、最高优先级
    private var thread: Thread? = null

    // 接管是否运行中（跨线程可见）
    @Volatile private var running = false
    // 当前状态机阶段（配合 lock 读写）
    @Volatile private var phase = Phase.STOPPED
    // 对外展示的接管状态（LocalMonitorStatus，供 UI 读取）
    @Volatile
    var status: LocalMonitorStatus = LocalMonitorStatus.DISABLED
        private set

    // WAITING 阶段连续检测到起始信号的帧数，达到阈值进入 STARTING
    private var consecutiveSignal = 0
    // VERIFYING 阶段静音后连续检测到非静音的帧数
    private var verifySignalRun = 0
    // VERIFYING 阶段静音后连续检测到静音的帧数
    private var verifySilentFrames = 0
    // 连续验证失败次数，达到 MAX_VERIFY_FAILURES 后进入终态
    private var verifyFailures = 0
    // 失败冷却截止时刻（采集时间基准）：冷却期内忽略媒体声，避免静音切采集造成快速重试
    @Volatile private var rearmBlockedUntilUs = 0L
    // 完成静音时刻的时间基准，用于过滤静音前残留帧（VERIFY_GUARD_US）
    private var mutedAtUs = 0L
    // 进入 VERIFYING 阶段的本机时刻，用于验证总超时判断
    private var phaseStartedUs = 0L
    // 进入 VERIFYING 时锁存的播放输出延迟（微秒），用于计算延迟副本的提交时刻
    private var outputLatencyUs = 0L
    // 上次执行外部解除静音兜底检查的本机时刻
    private var lastUnmuteCheckUs = 0L

    /** 启动本机发声接管：重置状态机与计数；闹钟流不可听时直接标记 ALARM_SILENT，否则进入 WAITING 并启动接管线程。 */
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
            // 待播队列有界，满时丢最旧帧，避免延迟副本无限堆积
            if (pending.size >= SourceMonitorMath.MAX_PENDING_FRAMES) pending.removeFirst()
            pending.addLast(Frame(copy, captureTsUs))
            when (phase) {
                // WAITING：冷却期外连续检测到起始信号才进入 STARTING，否则连续计数清零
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
                // VERIFYING：跳过静音前残留帧后，按帧能量分别累计非静音/静音连续帧数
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

    /** 接管线程入口：捕获异常并记录，运行中异常时清理接管并置为 FAILED。 */
    private fun loop() {
        try {
            loopBody()
        } catch (t: Throwable) {
            AppLog.e(TAG, "接管线程异常：${t.message}")
            if (running) cleanupTakeover(LocalMonitorStatus.FAILED)
        }
    }

    /**
     * 状态机主循环（约 2ms）：按阶段推进准备接管、验证与周期兜底静音、到期帧提交；
     * AudioManager 跨进程调用与外部回调 scheduleDelayUs 一律在锁外执行。
     */
    private fun loopBody() {
        while (running) {
            val now = MonotonicClock.nowUs()
            var prepare = false
            var enforceMute = false
            var submitDue = false
            var rearmFailure = false
            var playerDead = false
            // 锁内只做阶段判定与状态迁移，耗时/跨进程操作留到锁外
            synchronized(lock) {
                when (phase) {
                    // STARTING：进入 PREPARING 并标记本轮需要执行准备接管
                    Phase.STARTING -> {
                        phase = Phase.PREPARING
                        prepare = true
                    }
                    // VERIFYING：周期兜底静音；播放器存活时判断验证成功（非静音帧达标）或失败（静音帧达标/超时）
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
                    // ACTIVE：已接管，仅检查播放器存活并周期兜底静音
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
                // 仅在验证/接管阶段且未失败、播放器存活、无准备动作时，才允许提交待播延迟帧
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
            // 执行准备接管（初始化并启动播放器、静音媒体流）并按结果迁移阶段或回滚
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
            // 取当前调度延迟 D 后在锁内按到期时刻提交延迟帧
            if (submitDue) {
                val delayUs = scheduleDelayUs()
                synchronized(lock) {
                    if (phase == Phase.VERIFYING || phase == Phase.ACTIVE) {
                        submitDueLocked(now, delayUs)
                    }
                }
            }
            // 交付延迟播放的播放器已停止：清理接管并置 FAILED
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

    /** 持有 lock 时提交所有到期延迟帧：未到期停止；超过迟到容限则丢弃，否则提交给闹钟流播放器。 */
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
        // 无论重武装还是进入终态，先回滚静音与播放器，恢复本机正常发声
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

    /** 回滚接管现场：停止延迟播放器并恢复媒体流原音量，异常全部吞掉以保证尽力恢复。 */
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

    /** 准备接管：确认闹钟流可听、初始化并启动延迟播放器、静音媒体流；任一步失败回滚对应资源并返回 false。 */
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
        // 无法静音（原本已静音或音量固定）时停止播放器并标记 CANNOT_MUTE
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

    /** 异常终止清理：停止播放器、恢复媒体音量并写入终态（不覆盖 stop() 已置的 DISABLED）。 */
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

    /** 停止接管：结束状态机线程、停止播放器、恢复媒体音量并重置状态与失败计数。 */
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

    /** 日志 TAG、验证失败次数上限与失败重武装冷却时长。 */
    companion object {
        private const val TAG = "SourceMonitor"
        // 连续验证失败达到该次数后停止接管并进入 CAPTURE_SILENCED 终态
        private const val MAX_VERIFY_FAILURES = 3
        // 验证失败后重新武装前的冷却时长（微秒），避免静音切采集导致快速重试
        private const val REARM_COOLDOWN_US = 2_000_000L
    }
}
