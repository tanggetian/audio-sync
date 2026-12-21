package com.audiostream.minisync.core

import android.os.SystemClock

/**
 * 单调时钟（微秒）。全链路（采集时间戳、时钟同步、播放调度）统一使用。
 * 真机使用 elapsedRealtimeNanos（含休眠），JVM 单测回退 System.nanoTime。
 */
object MonotonicClock {
    fun nowUs(): Long = nowNs() / 1000L

    fun nowNs(): Long = try {
        SystemClock.elapsedRealtimeNanos()
    } catch (t: Throwable) {
        System.nanoTime()
    }
}
