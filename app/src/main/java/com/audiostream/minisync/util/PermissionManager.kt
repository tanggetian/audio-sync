package com.audiostream.minisync.util

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/** 运行时权限（仅 RECORD_AUDIO 为业务必需，通知权限可选）。 */
object PermissionManager {
    fun runtimePermissions(): List<String> {
        val list = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return list
    }

    fun missingRuntime(context: Context): List<String> =
        runtimePermissions().filter {
            context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }

    fun hasRecordAudio(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
}
