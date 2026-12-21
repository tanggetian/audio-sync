package com.audiostream.minisync.core

/** 设备角色：同一 APK 内含发送端与接收端。 */
enum class SyncRole(val displayName: String) {
    SOURCE("发送端"),
    RECEIVER("接收端"),
}
