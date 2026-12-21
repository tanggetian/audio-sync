package com.audiostream.minisync.core

/**
 * 轻量日志门面（纯 Kotlin，JVM 单测可用）。
 * Android 侧在 Application/Activity 启动时注入 android.util.Log 后端。
 */
object AppLog {
    fun interface Backend {
        fun log(level: Level, tag: String, message: String)
    }

    enum class Level { DEBUG, INFO, WARN, ERROR }

    @Volatile
    private var backend: Backend? = null

    fun install(backend: Backend?) {
        this.backend = backend
    }

    fun d(tag: String, message: String) = emit(Level.DEBUG, tag, message)
    fun i(tag: String, message: String) = emit(Level.INFO, tag, message)
    fun w(tag: String, message: String) = emit(Level.WARN, tag, message)
    fun e(tag: String, message: String) = emit(Level.ERROR, tag, message)

    private fun emit(level: Level, tag: String, message: String) {
        backend?.log(level, tag, message)
    }
}
