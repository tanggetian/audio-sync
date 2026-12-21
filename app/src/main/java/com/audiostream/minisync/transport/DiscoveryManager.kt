package com.audiostream.minisync.transport

import com.audiostream.minisync.core.AppLog
import com.audiostream.minisync.core.DiscoveredSource
import com.audiostream.minisync.core.DiscoveredSourceList
import com.audiostream.minisync.core.DiscoveryCodec
import com.audiostream.minisync.core.MonotonicClock
import com.audiostream.minisync.core.Packet
import com.audiostream.minisync.core.PacketType
import com.audiostream.minisync.core.Protocol

/**
 * 接收端自动发现：监听 57430 的 BEACON，启动后立即并每 2s（直到列表非空）广播 PROBE。
 * 列表 3s 过期、最多 16 项；有变化（新增/删除/字段变化）时回调 onSourcesChanged。
 */
class DiscoveryManager(
    private val bindPort: Int = UdpPort.DISCOVERY_PORT,
    private val clock: () -> Long = { MonotonicClock.nowUs() },
    private val onSourcesChanged: (List<DiscoveredSource>) -> Unit = {},
    private val onError: (String) -> Unit = {},
) {
    private val lock = Any()
    private val list = DiscoveredSourceList()
    private var port: DiscoveryPort? = null
    @Volatile private var running = false
    private var thread: Thread? = null
    private var lastProbeUs = Long.MIN_VALUE / 2
    private var probeSeq = 0L
    private var lastKey: String = ""

    fun start(): Boolean {
        if (running) return true
        val p = DiscoveryPort(bindPort)
        if (!p.start()) {
            onError("发现端口 $bindPort 绑定失败，可手动输入源地址连接")
            return false
        }
        synchronized(lock) {
            list.clear()
            lastKey = ""
            lastProbeUs = Long.MIN_VALUE / 2
            probeSeq = 0L
        }
        port = p
        p.onPacket = { data, len, from -> handlePacket(data, len, from) }
        running = true
        thread = Thread({ tickerLoop() }, "DiscoveryManager").apply {
            isDaemon = true
            start()
        }
        return true
    }

    /** join=false 用于主线程调用：不等待线程退出，仅同步关闭发现端口并清空状态。 */
    fun stop(join: Boolean = true) {
        running = false
        val t = thread
        thread = null
        try {
            t?.interrupt()
            if (join && t != null) t.join(500)
        } catch (_: InterruptedException) {
        } catch (_: Throwable) {
        }
        val p = port
        port = null
        p?.onPacket = null
        try { p?.stop(join) } catch (_: Throwable) {}
        synchronized(lock) {
            list.clear()
            lastKey = ""
        }
    }

    private fun tickerLoop() {
        while (running) {
            try {
                val now = clock()
                synchronized(lock) {
                    if (list.snapshot().isEmpty() && now - lastProbeUs >= PROBE_INTERVAL_US) {
                        lastProbeUs = now
                        sendProbeLocked(now)
                    }
                    val expired = list.expire(now)
                    val key = keyOf(expired)
                    if (key != lastKey) {
                        lastKey = key
                        // 回调在锁内执行，保证与包处理线程的通知严格同序
                        try {
                            onSourcesChanged(expired)
                        } catch (t: Throwable) {
                            AppLog.w(TAG, "onSourcesChanged 异常：${t.message}")
                        }
                    }
                }
            } catch (t: Throwable) {
                AppLog.w(TAG, "ticker 异常：${t.message}")
            }
            try {
                Thread.sleep(TICK_MS)
            } catch (ie: InterruptedException) {
                break
            }
        }
    }

    private fun sendProbeLocked(now: Long) {
        val p = port ?: return
        val bytes = Packet(
            type = PacketType.PROBE,
            sessionId = 0L,
            peerId = Protocol.INVALID_PEER_ID,
            dstId = Protocol.BROADCAST_ID,
            seq = probeSeq++,
            timestampUs = now,
        ).encode()
        try {
            p.sendBroadcast(bytes, bytes.size)
        } catch (t: Throwable) {
            AppLog.w(TAG, "发送 PROBE 失败：${t.message}")
        }
    }

    private fun handlePacket(data: ByteArray, length: Int, from: java.net.InetSocketAddress) {
        if (!running) return
        val pkt = Packet.decode(data, 0, length) ?: return
        if (pkt.type != PacketType.BEACON) return
        val payload = DiscoveryCodec.decodeBeaconPayload(pkt.payload, pkt.payload.size) ?: return
        val host = from.address?.hostAddress ?: return
        val source = DiscoveredSource(
            name = payload.name.ifBlank { "源设备" },
            host = host,
            audioPort = payload.audioPort,
            sessionId = pkt.sessionId,
            lastSeenUs = clock(),
        )
        synchronized(lock) {
            if (!running) return
            val updated = list.upsert(source)
            val key = keyOf(updated)
            if (key != lastKey) {
                lastKey = key
                try {
                    onSourcesChanged(updated)
                } catch (t: Throwable) {
                    AppLog.w(TAG, "onSourcesChanged 异常：${t.message}")
                }
            }
        }
    }

    private fun keyOf(items: List<DiscoveredSource>): String =
        items.map { "${it.host}|${it.audioPort}|${it.sessionId}|${it.name}" }
            .sorted()
            .joinToString(";")

    companion object {
        private const val TAG = "DiscoveryManager"
        private const val PROBE_INTERVAL_US = 2_000_000L
        private const val TICK_MS = 200L
    }
}
