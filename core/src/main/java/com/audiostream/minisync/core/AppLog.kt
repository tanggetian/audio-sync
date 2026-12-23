package com.audiostream.minisync.core

/**
 * 轻量日志门面（纯 Kotlin，JVM 单测可用）。
 * Android 侧在 Application/Activity 启动时注入 android.util.Log 后端。
 */
object AppLog {
    /** 日志输出后端抽象：由宿主注入具体实现（Android 侧为 android.util.Log）。 */
    fun interface Backend {
        /** 输出一条日志；实现方应自行吞掉异常，避免日志调用影响业务流程。 */
        fun log(level: Level, tag: String, message: String)
    }

    /** 日志级别，与 Android Log 的 d/i/w/e 一一对应。 */
    enum class Level { DEBUG, INFO, WARN, ERROR }

    /** 当前日志后端；为 null 时所有日志调用静默丢弃。@Volatile 保证跨线程安装后立即可见。 */
    @Volatile
    private var backend: Backend? = null

    /** 安装或清除日志后端（传 null 即关闭日志）；通常在 Application/Activity 启动时调用。 */
    fun install(backend: Backend?) {
        this.backend = backend
    }

    /** 记录 DEBUG 级别日志。 */
    fun d(tag: String, message: String) = emit(Level.DEBUG, tag, message)
    /** 记录 INFO 级别日志。 */
    fun i(tag: String, message: String) = emit(Level.INFO, tag, message)
    /** 记录 WARN 级别日志。 */
    fun w(tag: String, message: String) = emit(Level.WARN, tag, message)
    /** 记录 ERROR 级别日志。 */
    fun e(tag: String, message: String) = emit(Level.ERROR, tag, message)

    /** 统一分发入口；未安装后端时静默忽略。 */
    private fun emit(level: Level, tag: String, message: String) {
        // 后端缺失时不做任何事，也不缓存日志，保证纯 JVM 单测无需初始化即可运行
        backend?.log(level, tag, message)
    }
}
