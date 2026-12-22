package com.audiostream.minisync.core

/** 设备角色：同一 APK 内含发送端与接收端。 */
enum class SyncRole(val displayName: String) {
    /** 发送端：采集本机系统音频并广播给接收端。 */
    SOURCE("发送端"),
    /** 接收端：接收源端音频并按同步时间线播放。 */
    RECEIVER("接收端"),
}
