package com.audiostream.minisync.codec

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Opus 解码所需的编解码器特定数据（CSD）构造工具（纯 JVM，可在单测覆盖）。
 *
 * - 旧版系统（Android 5.0–9，OMX.google.opus.decoder）使用标准三件套 CSD：
 *   csd-0 = OpusHead（RFC 7845，19 字节）、csd-1 = 编码延迟（ns，LE64）、csd-2 = 重同步预滚（ns，LE64）；
 * - Android 10+（Codec2 C2SoftOpusDec）使用 AOPUS 统一 CSD，把 OpusHead / CodecDelay / SeekPreRoll
 *   合并在 csd-0 中，避免 C2 解码器把前两帧真实音频误当延迟配置消费导致无声；
 * - 本接收端只解码发送端实时编码的裸 Opus 帧（每帧 20ms），无需容器级预跳：旧版 CSD 的
 *   OpusHead pre-skip 置 0、延迟/预滚置 0，使每个输入包稳定产出一帧 20ms PCM 且时间戳按输入一一对应。
 */
object OpusHeaders {
    /** OpusHead 固定长度（字节，RFC 7845 §5.1）。 */
    const val OPUS_HEAD_SIZE = 19
    /** 编码器预跳采样数（Android 10+ 统一 CSD 使用，与原发送端保持一致）。 */
    const val OPUS_PRE_SKIP_SAMPLES = 312
    /** 旧版 CSD 的 pre-skip：发送端实时流无容器预跳，置 0 避免旧解码器裁掉有效样本。 */
    const val LEGACY_PRE_SKIP_SAMPLES = 0
    /** 统一 CSD 的编码延迟（ns）。 */
    const val OPUS_CODEC_DELAY_NS = 6_500_000L
    /** 统一 CSD 的重同步预滚时长（ns）。 */
    const val OPUS_SEEK_PRE_ROLL_NS = 80_000_000L
    /** MediaFormat KEY_ENCODER_DELAY 使用的编码延迟（us）。 */
    const val OPUS_CODEC_DELAY_US = 6_500L
    /** Opus 解码固定输出采样率（Hz）。 */
    const val SAMPLE_RATE = 48_000

    /** 构造 19 字节 OpusHead（映射族 0，输入采样率固定 48kHz，输出增益 0）。 */
    fun buildOpusHead(channels: Int, preSkipSamples: Int = OPUS_PRE_SKIP_SAMPLES): ByteArray {
        val head = ByteArray(OPUS_HEAD_SIZE)
        val magic = "OpusHead".toByteArray(Charsets.US_ASCII)
        System.arraycopy(magic, 0, head, 0, 8)
        head[8] = 1
        head[9] = channels.toByte()
        head[10] = (preSkipSamples and 0xFF).toByte()
        head[11] = ((preSkipSamples shr 8) and 0xFF).toByte()
        head[12] = (SAMPLE_RATE and 0xFF).toByte()
        head[13] = ((SAMPLE_RATE shr 8) and 0xFF).toByte()
        head[14] = ((SAMPLE_RATE shr 16) and 0xFF).toByte()
        head[15] = ((SAMPLE_RATE shr 24) and 0xFF).toByte()
        return head
    }

    /** 旧版（API 21–28）csd-0：OpusHead，pre-skip 置 0。 */
    fun buildLegacyOpusHead(channels: Int): ByteArray = buildOpusHead(channels, LEGACY_PRE_SKIP_SAMPLES)

    /** 旧版 csd-1/csd-2：8 字节小端 0（编码延迟 0ns / 预滚 0ns）。 */
    fun buildZeroU64Le(): ByteArray = ByteArray(8)

    /**
     * Android 10+ AOPUS 统一 CSD（83 字节）：
     *   "AOPUSHDR" | LE64(19) | OpusHead(19)
     *   "AOPUSDLY" | LE64(8)  | LE64(CodecDelay ns)
     *   "AOPUSPRL" | LE64(8)  | LE64(SeekPreRoll ns)
     */
    fun buildUnifiedCsd(channels: Int): ByteArray {
        val head = buildOpusHead(channels)
        val out = ByteBuffer.allocate(8 + 8 + head.size + 24 + 24).order(ByteOrder.LITTLE_ENDIAN)
        out.put("AOPUSHDR".toByteArray(Charsets.US_ASCII))
        out.putLong(head.size.toLong())
        out.put(head)
        out.put("AOPUSDLY".toByteArray(Charsets.US_ASCII))
        out.putLong(8L)
        out.putLong(OPUS_CODEC_DELAY_NS)
        out.put("AOPUSPRL".toByteArray(Charsets.US_ASCII))
        out.putLong(8L)
        out.putLong(OPUS_SEEK_PRE_ROLL_NS)
        return out.array()
    }
}
