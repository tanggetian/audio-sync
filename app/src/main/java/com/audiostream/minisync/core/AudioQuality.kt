package com.audiostream.minisync.core

/** 音质档位：发送端选择，会话级统一；ADPCM 仅作 Opus 失败兜底，不在档位中。 */
enum class AudioQuality(
    val displayName: String,
    val frameDurationMs: Int,
    val bitrateKbps: Int,
    val isPcm: Boolean,
    val opusBitrateBps: Int?,
) {
    LOSSLESS("无损", 5, 1536, true, null),
    HIGH("高", 20, 384, false, 384_000),
    STANDARD("标准", 20, 256, false, 256_000),
    LOW("省流", 20, 128, false, 128_000);

    companion object {
        val DEFAULT = STANDARD
        fun fromKey(key: String?): AudioQuality = entries.firstOrNull { it.name == key } ?: DEFAULT
    }
}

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
