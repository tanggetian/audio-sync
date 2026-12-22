package com.audiostream.minisync.util

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/** 运行时权限（仅 RECORD_AUDIO 为业务必需，通知权限可选）。 */
object PermissionManager {
    /** 返回需要申请的运行时权限列表：RECORD_AUDIO 为业务必需，Android 13+ 追加可选的通知权限。 */
    fun runtimePermissions(): List<String> {
        val list = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return list
    }

    /** 返回当前尚未授予的运行时权限列表（空列表表示全部已授予）。 */
    fun missingRuntime(context: Context): List<String> =
        runtimePermissions().filter {
            context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }

    /** 判断录音权限是否已授予（源端采集的前置条件）。 */
    fun hasRecordAudio(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
}
