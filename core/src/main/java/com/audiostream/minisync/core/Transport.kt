package com.audiostream.minisync.core

/** 音频传输策略：自动（优先组播，异常回退单播）/ 强制组播 / 强制单播。 */
enum class TransportPolicy(val displayName: String) {
    AUTO("自动"), MULTICAST("组播"), UNICAST("单播");

    companion object {
        val DEFAULT = AUTO
        fun fromKey(key: String?): TransportPolicy = entries.firstOrNull { it.name == key } ?: DEFAULT
    }
}

/** 当前会话实际生效的音频传输方式。 */
enum class TransportMode { UNICAST, MULTICAST }
