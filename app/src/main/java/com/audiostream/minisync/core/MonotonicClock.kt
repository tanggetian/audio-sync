package com.audiostream.minisync.core

import android.os.SystemClock

/**
 * 单调时钟（微秒）。全链路（采集时间戳、时钟同步、播放调度）统一使用。
 * 真机使用 elapsedRealtimeNanos（含休眠），JVM 单测回退 System.nanoTime。
 */
object MonotonicClock {
    /** 返回微秒级单调时间戳，用于协议时间字段、延迟计算与播放调度（不受系统时钟跳变影响）。 */
    fun nowUs(): Long = nowNs() / 1000L

    /** 返回纳秒级单调时间；真机优先 elapsedRealtimeNanos（含休眠时间），JVM 单测环境不可用时回退 System.nanoTime。 */
    fun nowNs(): Long = try {
        SystemClock.elapsedRealtimeNanos()
    } catch (t: Throwable) {
        // 纯 JVM 单测中 SystemClock 是未实现的桩，会抛异常，这里回退到 JVM 单调时钟
        System.nanoTime()
    }
}
