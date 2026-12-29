package com.audiostream.minisync

import com.audiostream.minisync.core.AppLanguage
import org.junit.Assert.assertEquals
import org.junit.Test

/** AppLanguage 的 key 解析与默认值测试（纯 JVM，不需要 Android Context）。 */
class AppLanguageTest {
    @Test
    fun fromKey_parsesKnownKeys() {
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromKey("system"))
        assertEquals(AppLanguage.CHINESE, AppLanguage.fromKey("zh"))
        assertEquals(AppLanguage.ENGLISH, AppLanguage.fromKey("en"))
    }

    @Test
    fun fromKey_fallsBackToSystemOnMissingOrUnknown() {
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromKey(null))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromKey(""))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromKey("fr"))
        assertEquals(AppLanguage.SYSTEM, AppLanguage.fromKey("SYSTEM"))
    }

    @Test
    fun default_isSystem() {
        assertEquals(AppLanguage.SYSTEM, AppLanguage.DEFAULT)
    }
}
