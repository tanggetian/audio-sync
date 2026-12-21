package com.audiostream.minisync.core

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** BEACON 负载（2 字节 audioPort + 1 字节名称长度 + UTF-8 名称 ≤32 字节）。 */
data class BeaconPayload(
    val audioPort: Int,
    val name: String,
)

data class HostPort(
    val host: String,
    val port: Int,
)

object DiscoveryCodec {
    const val MAX_NAME_BYTES = 32

    /** 按完整 UTF-8 字符截断，不超过 [maxBytes]，绝不截断多字节字符。 */
    fun truncateUtf8(s: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        val limit = maxBytes.coerceAtMost(MAX_NAME_BYTES_COERCE)
        var bytes = 0
        var i = 0
        val sb = StringBuilder()
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val charCount = Character.charCount(cp)
            val chunk = s.substring(i, i + charCount)
            val len = chunk.toByteArray(Charsets.UTF_8).size
            if (bytes + len > limit) break
            sb.append(chunk)
            bytes += len
            i += charCount
        }
        return sb.toString()
    }

    private const val MAX_NAME_BYTES_COERCE = 1024

    fun encodeBeaconPayload(audioPort: Int, name: String): ByteArray {
        val nameBytes = truncateUtf8(name, MAX_NAME_BYTES).toByteArray(Charsets.UTF_8)
        val buf = ByteBuffer.allocate(3 + nameBytes.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(audioPort.coerceIn(0, 0xFFFF).toShort())
        buf.put(nameBytes.size.toByte())
        buf.put(nameBytes)
        return buf.array()
    }

    fun decodeBeaconPayload(data: ByteArray, size: Int = data.size): BeaconPayload? {
        if (size < 3 || size > data.size) return null
        return try {
            val buf = ByteBuffer.wrap(data, 0, size).order(ByteOrder.LITTLE_ENDIAN)
            val audioPort = buf.short.toInt() and 0xFFFF
            val nameLen = buf.get().toInt() and 0xFF
            if (nameLen > MAX_NAME_BYTES) return null
            if (size != 3 + nameLen) return null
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
            if (defaultPort !in 1..65535) return null
            defaultPort
        } else {
            if (portPart.isEmpty() || !portPart.all { it.isDigit() }) return null
            val p = portPart.toIntOrNull() ?: return null
            if (p !in 1..65535) return null
            p
        }
        return HostPort(hostPart, port)
    }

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

/** 已发现的源端。 */
data class DiscoveredSource(
    val name: String,
    val host: String,
    val audioPort: Int,
    val sessionId: Long,
    val lastSeenUs: Long,
) {
    val endpoint: String get() = "$host:$audioPort"
}

/**
 * 接收端发现列表（纯逻辑）：按 IP+sessionId 去重，最多 [maxEntries] 项，
 * [expire] 移除超过 [ttlUs] 未收到信标的项。
 */
class DiscoveredSourceList(
    private val maxEntries: Int = 16,
    private val ttlUs: Long = 3_000_000L,
) {
    private val entries = ArrayList<DiscoveredSource>()

    fun upsert(source: DiscoveredSource): List<DiscoveredSource> {
        val idx = entries.indexOfFirst {
            it.host == source.host && it.sessionId == source.sessionId
        }
        if (idx >= 0) {
            entries[idx] = source
        } else {
            entries.add(source)
        }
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

    fun expire(nowUs: Long): List<DiscoveredSource> {
        entries.removeAll { nowUs - it.lastSeenUs > ttlUs }
        return snapshot()
    }

    fun snapshot(): List<DiscoveredSource> =
        entries.sortedByDescending { it.lastSeenUs }.toList()

    fun clear() {
        entries.clear()
    }
}
