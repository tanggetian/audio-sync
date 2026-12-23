package com.audiostream.minisync.core

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 新协议版本 2 常量。所有整数小端序。
 *
 * 固定包头 32 字节：
 *  0  4  magic=0x4D534E43 ("MSNC")
 *  4  1  version=2
 *  5  1  type
 *  6  2  flags（bit0=1 表示 AUDIO 为 ADPCM 帧；bit1=1 表示 AUDIO 为 PCM 帧）
 *  8  8  sessionId（源端每次会话随机非 0；HELLO/PROBE 为 0）
 * 16  2  peerId（源端固定 0；接收端 1..N；未分配 0xFFFF）
 * 18  2  dstId（目标 peerId；广播 0xFFFF）
 * 20  4  seq
 * 24  8  captureTsUs（AUDIO：源端采集时刻；控制包：发送时刻）
 * 32     payload
 *
 * v2 负载变化：
 *  - HELLO_ACK 扩展为 20 字节（新增音质档位、传输策略/模式与组播地址）；
 *  - STATS 扩展为 18 字节（原保留字段改为 rttMs 与 multicastRxFrames）；
 *  - 新增 MCAST_PROBE/MCAST_ACK（各 4 字节）与 SET_TRANSPORT（5 字节）。
 */
object Protocol {
    /** 固定魔数 "MSNC"，用于快速识别本协议包。 */
    const val MAGIC = 0x4D534E43
    /** 协议版本号；解码时版本不一致直接丢弃。 */
    const val VERSION = 2
    /** 固定包头长度（字节），负载紧随其后。 */
    const val HEADER_SIZE = 32
    /** 单个 UDP 包允许的最大字节数，解码时超过即判为非法。 */
    const val MAX_PACKET_BYTES = 1500

    /** 音频数据及控制包使用的 UDP 端口。 */
    const val AUDIO_PORT = 57421
    /** 自动发现（BEACON/PROBE）使用的 UDP 端口。 */
    const val DISCOVERY_PORT = 57430

    /** 广播目标 peerId：表示发给所有接收端。 */
    const val BROADCAST_ID = 0xFFFF
    /** 源端固定使用的 peerId。 */
    const val SOURCE_PEER_ID = 0
    /** 尚未分配/无效的 peerId 哨兵值。 */
    const val INVALID_PEER_ID = 0xFFFF
    /** 可分配 peerId 的上界（由字段宽度和哨兵值约束决定）。 */
    const val MAX_PEER_ID = 65534

    /** AUDIO 包头 flags bit0：负载为 ADPCM 帧。 */
    const val FLAG_ADPCM = 1
    /** AUDIO 包头 flags bit1：负载为 PCM 帧。 */
    const val FLAG_PCM = 2
}

/** 协议包类型及线上编码；各类型负载格式见对应 Payload 数据类。 */
enum class PacketType(val code: Int) {
    /** 源端发出的音频帧（时间戳为源端采集时刻）。 */
    AUDIO(1),
    /** 接收端加入会话的握手请求（sessionId 为 0，携带设备 ID 与本地端口）。 */
    HELLO(2),
    /** 源端对 HELLO 的应答：分配 peerId 并下发初始延迟。 */
    HELLO_ACK(3),
    /** 接收端发起的时钟同步探测。 */
    PING(4),
    /** 源端对 PING 的应答，回显时间戳并附带当前延迟。 */
    PONG(5),
    /** 接收端上报的播放统计，供源端自适应延迟决策。 */
    STATS(6),
    /** 源端下发新的延迟值与 epoch。 */
    SET_DELAY(7),
    /** 源端发现广播/单播应答，携带音频端口与设备名。 */
    BEACON(8),
    /** 接收端发现探测，源端收到后单播回复 BEACON。 */
    PROBE(9),
    /** 接收端组播探测（携带探测序号，用于验证组播路径是否可用）。 */
    MCAST_PROBE(10),
    /** 源端对组播探测的应答（回显探测序号）。 */
    MCAST_ACK(11),
    /** 源端下发切换当前会话音频传输方式（单播/组播）及版本号。 */
    SET_TRANSPORT(12);

    companion object {
        /** 未知 code 返回 null（调用方必须丢弃，不能默认 AUDIO）。 */
        fun fromCode(code: Int): PacketType? = entries.firstOrNull { it.code == code }
    }
}

/** 协议统一包结构：固定 32 字节头 + 负载；所有时间字段均为 MonotonicClock 微秒时间戳。 */
data class Packet(
    /** 包类型。 */
    val type: PacketType,
    /** 类型相关标志位（如 [Protocol.FLAG_ADPCM]）。 */
    val flags: Int = 0,
    /** 会话标识（源端每次会话生成随机非 0 值）。 */
    val sessionId: Long = 0L,
    /** 发送方 peerId。 */
    val peerId: Int = Protocol.INVALID_PEER_ID,
    /** 目标 peerId；广播时为 [Protocol.BROADCAST_ID]。 */
    val dstId: Int = Protocol.BROADCAST_ID,
    /** 序号（线上为 u32，编码时截断低位）。 */
    val seq: Long = 0L,
    /** 时间戳：AUDIO 为采集时刻，控制包为发送时刻（微秒）。 */
    val timestampUs: Long = 0L,
    /** 类型相关负载字节。 */
    val payload: ByteArray = ByteArray(0),
) {
    /** 按小端序编码为 包头 + 负载；flags/peerId/dstId 按 u16、seq 按 u32 截断。 */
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
            // 边界校验：长度不足包头、超过最大包长或缓冲区范围不足时直接拒绝
            if (offset < 0 || length < Protocol.HEADER_SIZE || length > Protocol.MAX_PACKET_BYTES) return null
            if (offset > data.size - length) return null
            return try {
                // 统一小端序解析固定头
                val buf = ByteBuffer.wrap(data, offset, length).order(ByteOrder.LITTLE_ENDIAN)
                // magic / version / type 任一不匹配都视为非法包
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
                // 剩余字节全部作为负载（总长度已在入口处受 MAX_PACKET_BYTES 限制）
                val payloadLen = length - Protocol.HEADER_SIZE
                val payload = ByteArray(payloadLen)
                buf.get(payload)
                Packet(type, flags, sessionId, peerId, dstId, seq, ts, payload)
            } catch (t: Throwable) {
                // 不可信网络输入绝不向调用方抛异常
                null
            }
        }
    }
}

/** HELLO 负载（20 字节）：deviceId[16] + localPort(u16) + preferredDelayMs(u16)。 */
data class HelloPayload(
    /** 接收端设备唯一标识（16 字节，不足部分补零）。 */
    val deviceId: ByteArray,
    /** 接收端本地音频 UDP 端口（源端向该端口发送音频）。 */
    val localPort: Int,
    /** 接收端期望的初始延迟（毫秒）。 */
    val preferredDelayMs: Int,
) {
    companion object {
        /** 负载固定字节数。 */
        const val SIZE = 20

        /** 编码 HELLO 负载：deviceId 不足 16 字节时剩余字节保持 0，端口与延迟按 u16 截断。 */
        fun encode(p: HelloPayload): ByteArray {
            val buf = ByteBuffer.allocate(SIZE).order(ByteOrder.LITTLE_ENDIAN)
            val id = ByteArray(16)
            System.arraycopy(p.deviceId, 0, id, 0, minOf(16, p.deviceId.size))
            buf.put(id)
            buf.putShort(p.localPort.coerceIn(0, 0xFFFF).toShort())
            buf.putShort(p.preferredDelayMs.coerceIn(0, 0xFFFF).toShort())
            return buf.array()
        }

        /** 解码 HELLO 负载；长度必须精确等于 [SIZE]，否则返回 null。 */
        fun decode(data: ByteArray, size: Int = data.size): HelloPayload? {
            // 固定长度负载：长度不符直接拒绝，避免读到错位字段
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

/**
 * HELLO_ACK 负载（20 字节）：
 * assignedPeerId(u16) + delayMs(u16) + delayEpoch(u32) + audioFormat(u8) + frameDurationMs(u8) +
 * bitrateKbps(u16) + transportPolicy(u8) + transportMode(u8) + multicastGroup(4B 网络序) + multicastPort(u16)。
 */
data class HelloAckPayload(
    /** 源端为接收端分配的 peerId。 */
    val assignedPeerId: Int,
    /** 源端当前的目标延迟（毫秒）。 */
    val delayMs: Int,
    /** 延迟版本号：每次延迟变化由源端严格递增，接收端只接受不比当前值旧的 epoch。 */
    val delayEpoch: Long,
    /** 音频编码格式（[FORMAT_OPUS]/[FORMAT_ADPCM]/[FORMAT_PCM]）。 */
    val audioFormat: Int,
    /** 音频帧时长（毫秒）。 */
    val frameDurationMs: Int,
    /** 音频码率（kbps）。 */
    val bitrateKbps: Int,
    /** 传输策略（[TransportPolicy] ordinal：0=自动，1=组播，2=单播）。 */
    val transportPolicy: Int,
    /** 当前生效的传输方式（[TransportMode] ordinal：0=单播，1=组播）。 */
    val transportMode: Int,
    /** 组播组地址（IPv4 按主机序 int 表示，如 0xEFFF0A14）。 */
    val multicastGroup: Int,
    /** 组播端口（0 表示未启用组播）。 */
    val multicastPort: Int,
) {
    companion object {
        /** 负载固定字节数。 */
        const val SIZE = 20

        /** 音频格式：Opus 编码帧。 */
        const val FORMAT_OPUS = 0
        /** 音频格式：ADPCM 兜底编码帧。 */
        const val FORMAT_ADPCM = 1
        /** 音频格式：原始 PCM 帧。 */
        const val FORMAT_PCM = 2

        /** 编码 HELLO_ACK 负载（小端序；组播地址按 IPv4 字节顺序写入）。 */
        fun encode(p: HelloAckPayload): ByteArray {
            val buf = ByteBuffer.allocate(SIZE).order(ByteOrder.LITTLE_ENDIAN)
            buf.putShort(p.assignedPeerId.coerceIn(0, 0xFFFF).toShort())
            buf.putShort(p.delayMs.coerceIn(0, 0xFFFF).toShort())
            buf.putInt((p.delayEpoch and 0xFFFFFFFFL).toInt())
            buf.put(p.audioFormat.toByte())
            buf.put(p.frameDurationMs.toByte())
            buf.putShort(p.bitrateKbps.coerceIn(0, 0xFFFF).toShort())
            buf.put(p.transportPolicy.toByte())
            buf.put(p.transportMode.toByte())
            // IPv4 a.b.c.d 按字节顺序写入
            buf.put(((p.multicastGroup ushr 24) and 0xFF).toByte())
            buf.put(((p.multicastGroup ushr 16) and 0xFF).toByte())
            buf.put(((p.multicastGroup ushr 8) and 0xFF).toByte())
            buf.put((p.multicastGroup and 0xFF).toByte())
            buf.putShort(p.multicastPort.coerceIn(0, 0xFFFF).toShort())
            return buf.array()
        }

        /** 解码 HELLO_ACK 负载；长度必须精确等于 [SIZE] 且策略/模式取值合法，否则返回 null。 */
        fun decode(data: ByteArray, size: Int = data.size): HelloAckPayload? {
            if (size != SIZE || size > data.size) return null
            val buf = ByteBuffer.wrap(data, 0, size).order(ByteOrder.LITTLE_ENDIAN)
            val peerId = buf.short.toInt() and 0xFFFF
            val delayMs = buf.short.toInt() and 0xFFFF
            val epoch = buf.int.toLong() and 0xFFFFFFFFL
            val format = buf.get().toInt() and 0xFF
            val frameMs = buf.get().toInt() and 0xFF
            val bitrate = buf.short.toInt() and 0xFFFF
            val policy = buf.get().toInt() and 0xFF
            val mode = buf.get().toInt() and 0xFF
            val group = ((buf.get().toInt() and 0xFF) shl 24) or ((buf.get().toInt() and 0xFF) shl 16) or
                ((buf.get().toInt() and 0xFF) shl 8) or (buf.get().toInt() and 0xFF)
            val port = buf.short.toInt() and 0xFFFF
            if (policy !in 0..2 || mode !in 0..1) return null
            return HelloAckPayload(peerId, delayMs, epoch, format, frameMs, bitrate, policy, mode, group, port)
        }
    }
}

/** PONG 负载（30 字节）：echoT1(u64) + t2(u64) + t3(u64) + delayMs(u16) + delayEpoch(u32)。 */
data class PongPayload(
    /** 回显接收端发送 PING 时的本地时间戳（t1）。 */
    val echoT1: Long,
    /** 源端收到 PING 时的本地时间戳（t2）。 */
    val t2: Long,
    /** 源端发出 PONG 时的本地时间戳（t3）。 */
    val t3: Long,
    /** 源端当前的目标延迟（毫秒）。 */
    val delayMs: Int,
    /** 延迟版本号，语义与 [HelloAckPayload.delayEpoch] 一致。 */
    val delayEpoch: Long,
) {
    companion object {
        /** 负载固定字节数。 */
        const val SIZE = 30

        /** 编码 PONG 负载：三个 u64 时间戳 + u16 延迟 + u32 epoch（小端序）。 */
        fun encode(p: PongPayload): ByteArray {
            val buf = ByteBuffer.allocate(SIZE).order(ByteOrder.LITTLE_ENDIAN)
            buf.putLong(p.echoT1)
            buf.putLong(p.t2)
            buf.putLong(p.t3)
            buf.putShort(p.delayMs.coerceIn(0, 0xFFFF).toShort())
            buf.putInt((p.delayEpoch and 0xFFFFFFFFL).toInt())
            return buf.array()
        }

        /** 解码 PONG 负载；长度必须精确等于 [SIZE]，否则返回 null。 */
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

/** STATS 负载（18 字节）：9 个 u16 字段。 */
data class StatsPayload(
    /** 统计周期内观测到的最大传输耗时（毫秒）。 */
    val maxTransitMs: Int,
    /** 统计周期内观测到的抖动（毫秒）。 */
    val jitterMs: Int,
    /** 迟到帧累计数。 */
    val lateFrames: Int,
    /** 丢帧累计数。 */
    val lossFrames: Int,
    /** 欠载（缓冲区播空）累计次数。 */
    val underruns: Int,
    /** 当前缓冲的待播放帧数。 */
    val bufferedFrames: Int,
    /** 接收端依据统计建议的延迟（毫秒），供源端自适应延迟控制器决策。 */
    val suggestedDelayMs: Int,
    /** 接收端测得的到源端往返时延（毫秒），未知/未启用时填 0。 */
    val rttMs: Int = 0,
    /** 统计周期内通过组播接收到的音频帧数，未启用组播时填 0。 */
    val multicastRxFrames: Int = 0,
) {
    companion object {
        /** 负载固定字节数。 */
        const val SIZE = 18

        /** 编码 STATS 负载：9 个 u16 依次按小端序写入，越界值截断。 */
        fun encode(p: StatsPayload): ByteArray {
            val buf = ByteBuffer.allocate(SIZE).order(ByteOrder.LITTLE_ENDIAN)
            buf.putShort(p.maxTransitMs.coerceIn(0, 0xFFFF).toShort())
            buf.putShort(p.jitterMs.coerceIn(0, 0xFFFF).toShort())
            buf.putShort(p.lateFrames.coerceIn(0, 0xFFFF).toShort())
            buf.putShort(p.lossFrames.coerceIn(0, 0xFFFF).toShort())
            buf.putShort(p.underruns.coerceIn(0, 0xFFFF).toShort())
            buf.putShort(p.bufferedFrames.coerceIn(0, 0xFFFF).toShort())
            buf.putShort(p.suggestedDelayMs.coerceIn(0, 0xFFFF).toShort())
            buf.putShort(p.rttMs.coerceIn(0, 0xFFFF).toShort())
            buf.putShort(p.multicastRxFrames.coerceIn(0, 0xFFFF).toShort())
            return buf.array()
        }

        /** 解码 STATS 负载；长度必须精确等于 [SIZE]，按写入顺序还原 9 个无符号 u16。 */
        fun decode(data: ByteArray, size: Int = data.size): StatsPayload? {
            if (size != SIZE || size > data.size) return null
            val buf = ByteBuffer.wrap(data, 0, size).order(ByteOrder.LITTLE_ENDIAN)
            // 局部辅助函数：读取有符号 short 并按无符号 u16 还原
            fun u16(): Int = buf.short.toInt() and 0xFFFF
            return StatsPayload(u16(), u16(), u16(), u16(), u16(), u16(), u16(), u16(), u16())
        }
    }
}

/** MCAST_PROBE 负载（4 字节）：probeSeq(u32)。 */
data class McastProbePayload(
    /** 组播探测序号，源端在 MCAST_ACK 中原样回显。 */
    val probeSeq: Long,
) {
    companion object {
        /** 负载固定字节数。 */
        const val SIZE = 4

        /** 编码 MCAST_PROBE 负载：probeSeq 截断为 u32 小端序。 */
        fun encode(p: McastProbePayload): ByteArray =
            ByteBuffer.allocate(SIZE).order(ByteOrder.LITTLE_ENDIAN).putInt((p.probeSeq and 0xFFFFFFFFL).toInt()).array()

        /** 解码 MCAST_PROBE 负载；长度必须精确等于 [SIZE]，否则返回 null。 */
        fun decode(data: ByteArray, size: Int = data.size): McastProbePayload? {
            if (size != SIZE || size > data.size) return null
            val buf = ByteBuffer.wrap(data, 0, size).order(ByteOrder.LITTLE_ENDIAN)
            return McastProbePayload(buf.int.toLong() and 0xFFFFFFFFL)
        }
    }
}

/** MCAST_ACK 负载（4 字节）：probeSeq(u32)，回显对应 MCAST_PROBE 的序号。 */
data class McastAckPayload(
    /** 回显的组播探测序号。 */
    val probeSeq: Long,
) {
    companion object {
        /** 负载固定字节数。 */
        const val SIZE = 4

        /** 编码 MCAST_ACK 负载：probeSeq 截断为 u32 小端序。 */
        fun encode(p: McastAckPayload): ByteArray =
            ByteBuffer.allocate(SIZE).order(ByteOrder.LITTLE_ENDIAN).putInt((p.probeSeq and 0xFFFFFFFFL).toInt()).array()

        /** 解码 MCAST_ACK 负载；长度必须精确等于 [SIZE]，否则返回 null。 */
        fun decode(data: ByteArray, size: Int = data.size): McastAckPayload? {
            if (size != SIZE || size > data.size) return null
            val buf = ByteBuffer.wrap(data, 0, size).order(ByteOrder.LITTLE_ENDIAN)
            return McastAckPayload(buf.int.toLong() and 0xFFFFFFFFL)
        }
    }
}

/** SET_TRANSPORT 负载（5 字节）：transportMode(u8) + epoch(u32)。 */
data class SetTransportPayload(
    /** 目标传输方式（[TransportMode] ordinal：0=单播，1=组播）。 */
    val transportMode: Int,
    /** 传输切换版本号，接收端据此忽略过期指令。 */
    val epoch: Long,
) {
    companion object {
        /** 负载固定字节数。 */
        const val SIZE = 5

        /** 编码 SET_TRANSPORT 负载（小端序）；transportMode 钳位到 0..1。 */
        fun encode(p: SetTransportPayload): ByteArray {
            val buf = ByteBuffer.allocate(SIZE).order(ByteOrder.LITTLE_ENDIAN)
            buf.put(p.transportMode.coerceIn(0, 1).toByte())
            buf.putInt((p.epoch and 0xFFFFFFFFL).toInt())
            return buf.array()
        }

        /** 解码 SET_TRANSPORT 负载；长度必须精确等于 [SIZE] 且 mode 合法，否则返回 null。 */
        fun decode(data: ByteArray, size: Int = data.size): SetTransportPayload? {
            if (size != SIZE || size > data.size) return null
            val buf = ByteBuffer.wrap(data, 0, size).order(ByteOrder.LITTLE_ENDIAN)
            val mode = buf.get().toInt() and 0xFF
            if (mode !in 0..1) return null
            return SetTransportPayload(mode, buf.int.toLong() and 0xFFFFFFFFL)
        }
    }
}

/** SET_DELAY 负载（6 字节）：delayMs(u16) + delayEpoch(u32)。 */
data class SetDelayPayload(
    /** 源端下发的新目标延迟（毫秒）。 */
    val delayMs: Int,
    /** 对应的延迟版本号，接收端据此忽略过期指令。 */
    val delayEpoch: Long,
) {
    companion object {
        /** 负载固定字节数。 */
        const val SIZE = 6

        /** 编码 SET_DELAY 负载（小端序）。 */
        fun encode(p: SetDelayPayload): ByteArray {
            val buf = ByteBuffer.allocate(SIZE).order(ByteOrder.LITTLE_ENDIAN)
            buf.putShort(p.delayMs.coerceIn(0, 0xFFFF).toShort())
            buf.putInt((p.delayEpoch and 0xFFFFFFFFL).toInt())
            return buf.array()
        }

        /** 解码 SET_DELAY 负载；长度必须精确等于 [SIZE]，否则返回 null。 */
        fun decode(data: ByteArray, size: Int = data.size): SetDelayPayload? {
            if (size != SIZE || size > data.size) return null
            val buf = ByteBuffer.wrap(data, 0, size).order(ByteOrder.LITTLE_ENDIAN)
            val delayMs = buf.short.toInt() and 0xFFFF
            val epoch = buf.int.toLong() and 0xFFFFFFFFL
            return SetDelayPayload(delayMs, epoch)
        }
    }
}
