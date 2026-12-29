package com.audiostream.minisync.core

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import java.util.Locale

/**
 * 应用内界面语言：跟随系统 / 简体中文 / English。
 * 选择保存在 SharedPreferences 中，两个应用各自独立保存。
 */
enum class AppLanguage(val key: String) {
    SYSTEM("system"),
    CHINESE("zh"),
    ENGLISH("en");

    companion object {
        /** 语言偏好文件名。 */
        const val PREFS = "minisync_language"
        /** 语言偏好的键。 */
        const val KEY_LANGUAGE = "language"
        /** 默认选择：跟随系统。 */
        val DEFAULT = SYSTEM

        /** 按保存的 key 解析语言；缺失/非法回退跟随系统。 */
        fun fromKey(key: String?): AppLanguage = entries.firstOrNull { it.key == key } ?: DEFAULT

        /** 读取已保存的语言选择。 */
        fun load(context: Context): AppLanguage {
            return try {
                val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                fromKey(prefs.getString(KEY_LANGUAGE, null))
            } catch (_: Throwable) {
                DEFAULT
            }
        }

        /** 保存语言选择。 */
        fun save(context: Context, language: AppLanguage) {
            try {
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString(KEY_LANGUAGE, language.key).apply()
            } catch (_: Throwable) {
            }
        }

        /** 返回应用了当前语言选择的 Context（跟随系统时返回原 Context）。 */
        fun wrap(context: Context): Context {
            val lang = load(context)
            if (lang == SYSTEM) {
                // 跟随系统时也同步进程默认 Locale，避免切换后残留旧语言
                Locale.setDefault(systemLocale())
                return context
            }
            val locale = when (lang) {
                CHINESE -> Locale.SIMPLIFIED_CHINESE
                ENGLISH -> Locale.ENGLISH
                else -> return context
            }
            Locale.setDefault(locale)
            val config = Configuration(context.resources.configuration)
            config.setLocale(locale)
            config.setLayoutDirection(locale)
            return context.createConfigurationContext(config)
        }

        /** 取系统当前 Locale（兼容 API 22：API 24 前读取 Configuration.locale）。 */
        @Suppress("DEPRECATION")
        private fun systemLocale(): Locale {
            val sysConfig = Resources.getSystem().configuration
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val locales = sysConfig.locales
                if (!locales.isEmpty) locales[0] else Locale.getDefault()
            } else {
                sysConfig.locale ?: Locale.getDefault()
            }
        }
    }
}
