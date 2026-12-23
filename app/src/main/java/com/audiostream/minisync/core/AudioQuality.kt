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
