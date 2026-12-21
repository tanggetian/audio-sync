package com.audiostream.minisync.core

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 新协议版本 1 常量。所有整数小端序。
 *
 * 固定包头 32 字节：
 *  0  4  magic=0x4D534E43 ("MSNC")
 *  4  1  version=1
 *  5  1  type
 *  6  2  flags（bit0=1 表示 AUDIO 为 ADPCM 帧）
 *  8  8  sessionId（源端每次会话随机非 0；HELLO/PROBE 为 0）
 * 16  2  peerId（源端固定 0；接收端 1..N；未分配 0xFFFF）
 * 18  2  dstId（目标 peerId；广播 0xFFFF）
 * 20  4  seq
 * 24  8  captureTsUs（AUDIO：源端采集时刻；控制包：发送时刻）
 * 32     payload
 */
object Protocol {
    const val MAGIC = 0x4D534E43
    const val VERSION = 1
    const val HEADER_SIZE = 32
    const val MAX_PACKET_BYTES = 1500

    const val AUDIO_PORT = 57421
    const val DISCOVERY_PORT = 57430

    const val BROADCAST_ID = 0xFFFF
    const val SOURCE_PEER_ID = 0
    const val INVALID_PEER_ID = 0xFFFF
    const val MAX_PEER_ID = 65534

    /** AUDIO 包头 flags bit0：负载为 ADPCM 帧。 */
    const val FLAG_ADPCM = 1
}

enum class PacketType(val code: Int) {
    AUDIO(1),
    HELLO(2),
    HELLO_ACK(3),
    PING(4),
    PONG(5),
    STATS(6),
    SET_DELAY(7),
    BEACON(8),
    PROBE(9);

    companion object {
        /** 未知 code 返回 null（调用方必须丢弃，不能默认 AUDIO）。 */
        fun fromCode(code: Int): PacketType? = entries.firstOrNull { it.code == code }
    }
}

data class Packet(
    val type: PacketType,
    val flags: Int = 0,
    val sessionId: Long = 0L,
    val peerId: Int = Protocol.INVALID_PEER_ID,
    val dstId: Int = Protocol.BROADCAST_ID,
    val seq: Long = 0L,
    val timestampUs: Long = 0L,
    val payload: ByteArray = ByteArray(0),
) {
    fun encode(): ByteArray {
        val buf = ByteBuffer.allocate(Protocol.HEADER_SIZE + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(Protocol.MAGIC)
        buf.put(Protocol.VERSION.toByte())
        buf.put(type.code.toByte())
        buf.putShort((flags and 0xFFFF).toShort())
        buf.putLong(sessionId)
        buf.putShort((peerId and 0xFFFF).toShort())
        buf.putShort((dstId and 0xFFFF).toShort())
        buf.putInt((seq and 0xFFFFFFFFL).toInt())
        buf.putLong(timestampUs)
        buf.put(payload)
        return buf.array()
    }

    companion object {
        /**
         * 严格解码：长度不足/超出、magic/version/type 不匹配一律返回 null；绝不抛异常。
         */
        fun decode(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Packet? {
            if (offset < 0 || length < Protocol.HEADER_SIZE || length > Protocol.MAX_PACKET_BYTES) return null
            if (offset > data.size - length) return null
            return try {
                val buf = ByteBuffer.wrap(data, offset, length).order(ByteOrder.LITTLE_ENDIAN)
                if (buf.int != Protocol.MAGIC) return null
                val version = buf.get().toInt() and 0xFF
                if (version != Protocol.VERSION) return null
                val type = PacketType.fromCode(buf.get().toInt() and 0xFF) ?: return null
                val flags = buf.short.toInt() and 0xFFFF
                val sessionId = buf.long
                val peerId = buf.short.toInt() and 0xFFFF
                val dstId = buf.short.toInt() and 0xFFFF
                val seq = buf.int.toLong() and 0xFFFFFFFFL
                val ts = buf.long
                val payloadLen = length - Protocol.HEADER_SIZE
                val payload = ByteArray(payloadLen)
                buf.get(payload)
                Packet(type, flags, sessionId, peerId, dstId, seq, ts, payload)
            } catch (t: Throwable) {
                null
            }
        }
    }
}

/** HELLO 负载（20 字节）：deviceId[16] + localPort(u16) + preferredDelayMs(u16)。 */
data class HelloPayload(
    val deviceId: ByteArray,
    val localPort: Int,
    val preferredDelayMs: Int,
) {
    companion object {
        const val SIZE = 20

        fun encode(p: HelloPayload): ByteArray {
            val buf = ByteBuffer.allocate(SIZE).order(ByteOrder.LITTLE_ENDIAN)
            val id = ByteArray(16)
            System.arraycopy(p.deviceId, 0, id, 0, minOf(16, p.deviceId.size))
            buf.put(id)
            buf.putShort(p.localPort.coerceIn(0, 0xFFFF).toShort())
            buf.putShort(p.preferredDelayMs.coerceIn(0, 0xFFFF).toShort())
            return buf.array()
        }

        fun decode(data: ByteArray, size: Int = data.size): HelloPayload? {
            if (size != SIZE || size > data.size) return null
            val buf = ByteBuffer.wrap(data, 0, size).order(ByteOrder.LITTLE_ENDIAN)
            val id = ByteArray(16)
            buf.get(id)
            val localPort = buf.short.toInt() and 0xFFFF
            val preferred = buf.short.toInt() and 0xFFFF
            return HelloPayload(id, localPort, preferred)
        }
    }
}

/** HELLO_ACK 负载（8 字节）：assignedPeerId(u16) + delayMs(u16) + delayEpoch(u32)。 */
data class HelloAckPayload(
    val assignedPeerId: Int,
    val delayMs: Int,
    val delayEpoch: Long,
) {
    companion object {
        const val SIZE = 8

        fun encode(p: HelloAckPayload): ByteArray {
            val buf = ByteBuffer.allocate(SIZE).order(ByteOrder.LITTLE_ENDIAN)
            buf.putShort(p.assignedPeerId.coerceIn(0, 0xFFFF).toShort())
            buf.putShort(p.delayMs.coerceIn(0, 0xFFFF).toShort())
            buf.putInt((p.delayEpoch and 0xFFFFFFFFL).toInt())
            return buf.array()
        }

        fun decode(data: ByteArray, size: Int = data.size): HelloAckPayload? {
            if (size != SIZE || size > data.size) return null
            val buf = ByteBuffer.wrap(data, 0, size).order(ByteOrder.LITTLE_ENDIAN)
            val peerId = buf.short.toInt() and 0xFFFF
            val delayMs = buf.short.toInt() and 0xFFFF
            val epoch = buf.int.toLong() and 0xFFFFFFFFL
            return HelloAckPayload(peerId, delayMs, epoch)
        }
    }
}

/** PONG 负载（30 字节）：echoT1(u64) + t2(u64) + t3(u64) + delayMs(u16) + delayEpoch(u32)。 */
data class PongPayload(
    val echoT1: Long,
    val t2: Long,
    val t3: Long,
    val delayMs: Int,
    val delayEpoch: Long,
) {
    companion object {
        const val SIZE = 30

        fun encode(p: PongPayload): ByteArray {
            val buf = ByteBuffer.allocate(SIZE).order(ByteOrder.LITTLE_ENDIAN)
            buf.putLong(p.echoT1)
            buf.putLong(p.t2)
            buf.putLong(p.t3)
            buf.putShort(p.delayMs.coerceIn(0, 0xFFFF).toShort())
            buf.putInt((p.delayEpoch and 0xFFFFFFFFL).toInt())
            return buf.array()
        }

        fun decode(data: ByteArray, size: Int = data.size): PongPayload? {
            if (size != SIZE || size > data.size) return null
            val buf = ByteBuffer.wrap(data, 0, size).order(ByteOrder.LITTLE_ENDIAN)
            val echo = buf.long
            val t2 = buf.long
            val t3 = buf.long
            val delayMs = buf.short.toInt() and 0xFFFF
            val epoch = buf.int.toLong() and 0xFFFFFFFFL
            return PongPayload(echo, t2, t3, delayMs, epoch)
        }
    }
}

/** STATS 负载（16 字节）：8 个 u16 字段。 */
data class StatsPayload(
    val maxTransitMs: Int,
    val jitterMs: Int,
    val lateFrames: Int,
    val lossFrames: Int,
    val underruns: Int,
    val bufferedFrames: Int,
    val suggestedDelayMs: Int,
    val reserved: Int = 0,
) {
    companion object {
        const val SIZE = 16

        fun encode(p: StatsPayload): ByteArray {
            val buf = ByteBuffer.allocate(SIZE).order(ByteOrder.LITTLE_ENDIAN)
            buf.putShort(p.maxTransitMs.coerceIn(0, 0xFFFF).toShort())
            buf.putShort(p.jitterMs.coerceIn(0, 0xFFFF).toShort())
            buf.putShort(p.lateFrames.coerceIn(0, 0xFFFF).toShort())
            buf.putShort(p.lossFrames.coerceIn(0, 0xFFFF).toShort())
            buf.putShort(p.underruns.coerceIn(0, 0xFFFF).toShort())
            buf.putShort(p.bufferedFrames.coerceIn(0, 0xFFFF).toShort())
            buf.putShort(p.suggestedDelayMs.coerceIn(0, 0xFFFF).toShort())
            buf.putShort(p.reserved.coerceIn(0, 0xFFFF).toShort())
            return buf.array()
        }

        fun decode(data: ByteArray, size: Int = data.size): StatsPayload? {
            if (size != SIZE || size > data.size) return null
            val buf = ByteBuffer.wrap(data, 0, size).order(ByteOrder.LITTLE_ENDIAN)
            fun u16(): Int = buf.short.toInt() and 0xFFFF
            return StatsPayload(u16(), u16(), u16(), u16(), u16(), u16(), u16(), u16())
        }
    }
}

/** SET_DELAY 负载（6 字节）：delayMs(u16) + delayEpoch(u32)。 */
data class SetDelayPayload(
    val delayMs: Int,
    val delayEpoch: Long,
) {
    companion object {
        const val SIZE = 6

        fun encode(p: SetDelayPayload): ByteArray {
            val buf = ByteBuffer.allocate(SIZE).order(ByteOrder.LITTLE_ENDIAN)
            buf.putShort(p.delayMs.coerceIn(0, 0xFFFF).toShort())
            buf.putInt((p.delayEpoch and 0xFFFFFFFFL).toInt())
            return buf.array()
        }

        fun decode(data: ByteArray, size: Int = data.size): SetDelayPayload? {
            if (size != SIZE || size > data.size) return null
            val buf = ByteBuffer.wrap(data, 0, size).order(ByteOrder.LITTLE_ENDIAN)
            val delayMs = buf.short.toInt() and 0xFFFF
            val epoch = buf.int.toLong() and 0xFFFFFFFFL
            return SetDelayPayload(delayMs, epoch)
        }
    }
}
