package com.audiostream.minisync.core

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** BEACON 负载（2 字节 audioPort + 1 字节名称长度 + UTF-8 名称 ≤32 字节）。 */
data class BeaconPayload(
    /** 源端音频 UDP 端口。 */
    val audioPort: Int,
    /** 源端设备展示名（UTF-8 编码，编码时按 MAX_NAME_BYTES 截断）。 */
    val name: String,
)

/** 源端地址：手动输入解析或发现后用于建立连接的目标。 */
data class HostPort(
    /** IPv4 地址字符串。 */
    val host: String,
    /** 音频端口，合法范围 1..65535。 */
    val port: Int,
)

/** 发现与地址相关的编解码工具（BEACON 负载、设备名截断、手动地址解析），均为纯函数便于单测。 */
object DiscoveryCodec {
    /** BEACON 名称字段允许的最大 UTF-8 字节数（协议约定）。 */
    const val MAX_NAME_BYTES = 32

    /** 按完整 UTF-8 字符截断，不超过 [maxBytes]，绝不截断多字节字符。 */
    fun truncateUtf8(s: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        // 对异常大的上限做防御性收敛，避免无意义地扫描整个输入
        val limit = maxBytes.coerceAtMost(MAX_NAME_BYTES_COERCE)
        // 已累计写入的 UTF-8 字节数
        var bytes = 0
        // 当前在 String 中的 char 下标
        var i = 0
        val sb = StringBuilder()
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val charCount = Character.charCount(cp)
            val chunk = s.substring(i, i + charCount)
            val len = chunk.toByteArray(Charsets.UTF_8).size
            // 放不下当前完整码点即停止，保证不产生残缺的多字节字符
            if (bytes + len > limit) break
            sb.append(chunk)
            bytes += len
            i += charCount
        }
        return sb.toString()
    }

    /** 名称截断上限的内部保护值，防止 maxBytes 被传入过大数值。 */
    private const val MAX_NAME_BYTES_COERCE = 1024

    /** 编码 BEACON 负载：小端序写入 u16 端口、u8 名称长度与 UTF-8 名称字节（名称先按 MAX_NAME_BYTES 截断）。 */
    fun encodeBeaconPayload(audioPort: Int, name: String): ByteArray {
        val nameBytes = truncateUtf8(name, MAX_NAME_BYTES).toByteArray(Charsets.UTF_8)
        // 固定 3 字节头（端口 2 字节 + 名称长度 1 字节）后接名称字节
        val buf = ByteBuffer.allocate(3 + nameBytes.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(audioPort.coerceIn(0, 0xFFFF).toShort())
        buf.put(nameBytes.size.toByte())
        buf.put(nameBytes)
        return buf.array()
    }

    /** 解码 BEACON 负载；长度不足/越界、名称超限、端口为 0、长度不匹配或异常时均返回 null（调用方应丢弃该信标）。 */
    fun decodeBeaconPayload(data: ByteArray, size: Int = data.size): BeaconPayload? {
        // 至少需要 3 字节固定头，且声明长度不能超过缓冲区
        if (size < 3 || size > data.size) return null
        return try {
            val buf = ByteBuffer.wrap(data, 0, size).order(ByteOrder.LITTLE_ENDIAN)
            val audioPort = buf.short.toInt() and 0xFFFF
            val nameLen = buf.get().toInt() and 0xFF
            // 名称长度超出协议上限，或与包实际长度不一致，视为非法信标
            if (nameLen > MAX_NAME_BYTES) return null
            if (size != 3 + nameLen) return null
            // 端口 0 无意义，直接拒绝
            if (audioPort == 0) return null
            val nameBytes = ByteArray(nameLen)
            buf.get(nameBytes)
            val name = String(nameBytes, Charsets.UTF_8)
            BeaconPayload(audioPort, name)
        } catch (t: Throwable) {
            null
        }
    }

    /** 解析手动输入地址："IP" 或 "IP:端口"（默认 57421）。仅接受合法 IPv4。 */
    fun parseManualAddress(input: String, defaultPort: Int = Protocol.AUDIO_PORT): HostPort? {
        val s = input.trim()
        if (s.isEmpty()) return null
        // 只允许 "IPv4" 或 "IPv4:端口" 两种形式；出现多个冒号（如 IPv6）一律拒绝
        val colonCount = s.count { it == ':' }
        if (colonCount > 1) return null
        val hostPart: String
        val portPart: String?
        if (colonCount == 1) {
            val idx = s.indexOf(':')
            hostPart = s.substring(0, idx).trim()
            portPart = s.substring(idx + 1).trim()
        } else {
            hostPart = s
            portPart = null
        }
        if (!isValidIpv4(hostPart)) return null
        val port = if (portPart == null) {
            // 未显式指定端口：使用并校验默认端口
            if (defaultPort !in 1..65535) return null
            defaultPort
        } else {
            // 显式端口必须是纯十进制数字，且落在合法端口范围内
            if (portPart.isEmpty() || !portPart.all { it.isDigit() }) return null
            val p = portPart.toIntOrNull() ?: return null
            if (p !in 1..65535) return null
            p
        }
        return HostPort(hostPart, port)
    }

    /** 校验点分十进制 IPv4：必须恰好 4 段、每段为 1..3 位纯数字且数值在 0..255 内。 */
    private fun isValidIpv4(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        for (part in parts) {
            if (part.isEmpty() || part.length > 3) return false
            if (!part.all { it in '0'..'9' }) return false
            val v = part.toIntOrNull() ?: return false
            if (v !in 0..255) return false
        }
        return true
    }
}

/** 已发现的源端快照（由接收到的 BEACON 解析而来）。 */
data class DiscoveredSource(
    /** 源端设备展示名。 */
    val name: String,
    /** 源端 IPv4 地址（取自信标来源地址）。 */
    val host: String,
    /** 源端音频 UDP 端口。 */
    val audioPort: Int,
    /** 源端会话 ID，用于区分同一设备重启后的新会话。 */
    val sessionId: Long,
    /** 最后一次收到该源端信标的单调时间戳（微秒），用于过期与排序。 */
    val lastSeenUs: Long,
) {
    /** 拼接为 "host:audioPort" 形式的连接/展示地址。 */
    val endpoint: String get() = "$host:$audioPort"
}

/**
 * 接收端发现列表（纯逻辑）：按 IP+sessionId 去重，最多 [maxEntries] 项，
 * [expire] 移除超过 [ttlUs] 未收到信标的项。
 * [maxEntries] 为容量上限（超出时淘汰最久未见的项）；[ttlUs] 为过期阈值（微秒）。
 * 内部存储非线程安全，调用方需保证串行访问或自行加锁。
 */
class DiscoveredSourceList(
    private val maxEntries: Int = 16,
    private val ttlUs: Long = 3_000_000L,
) {
    /** 内部存储，非线程安全。 */
    private val entries = ArrayList<DiscoveredSource>()

    /** 插入或更新一项：同 host + sessionId 视为同一源并覆盖旧值；超出容量时淘汰最久未见的项；返回最新快照。 */
    fun upsert(source: DiscoveredSource): List<DiscoveredSource> {
        val idx = entries.indexOfFirst {
            it.host == source.host && it.sessionId == source.sessionId
        }
        if (idx >= 0) {
            entries[idx] = source
        } else {
            entries.add(source)
        }
        // 容量超限：线性扫描找出 lastSeenUs 最小（最久未见）的条目并移除
        while (entries.size > maxEntries) {
            var oldestIdx = 0
            var oldestSeen = Long.MAX_VALUE
            for (i in entries.indices) {
                if (entries[i].lastSeenUs < oldestSeen) {
                    oldestSeen = entries[i].lastSeenUs
                    oldestIdx = i
                }
            }
            entries.removeAt(oldestIdx)
        }
        return snapshot()
    }

    /** 移除超过 [ttlUs] 未收到信标的条目，并返回剩余条目的快照。 */
    fun expire(nowUs: Long): List<DiscoveredSource> {
        entries.removeAll { nowUs - it.lastSeenUs > ttlUs }
        return snapshot()
    }

    /** 返回按 lastSeenUs 降序排列的不可变副本（最近出现的源排在前面）。 */
    fun snapshot(): List<DiscoveredSource> =
        entries.sortedByDescending { it.lastSeenUs }.toList()

    /** 清空列表（停止发现或切换角色时调用）。 */
    fun clear() {
        entries.clear()
    }
}
