/**
 * 接收端自动发现管理：维护广播探测节奏、续期发现到的源列表并在列表变化时通知上层。
 */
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
    /** 发现端口绑定的本地端口；默认使用协议发现端口。 */
    private val bindPort: Int = UdpConstants.DISCOVERY_PORT,
    /** 单调时钟源（us）；默认系统单调时钟，测试可注入。 */
    private val clock: () -> Long = { MonotonicClock.nowUs() },
    /** 源列表变化回调；在 lock 内同步执行，实现方不应长时间阻塞或反向调用 stop。 */
    private val onSourcesChanged: (List<DiscoveredSource>) -> Unit = {},
    /** 端口绑定失败等错误通知回调。 */
    private val onError: (String) -> Unit = {},
) {
    /** 保护发现列表、探测状态与 lastKey 的互斥锁；ticker 线程与收包线程共用。 */
    private val lock = Any()
    /** 当前活跃源列表（含过期淘汰）；仅在 lock 内访问。 */
    private val list = DiscoveredSourceList()
    /** 底层发现端口；start 成功后赋值，stop 时置空。 */
    private var port: DiscoveryPort? = null
    /** @Volatile 运行标志，控制 ticker 循环与收包回调是否生效。 */
    @Volatile private var running = false
    /** ticker 后台线程（daemon）；仅在 start/stop 中访问。 */
    private var thread: Thread? = null
    /** 上次广播 PROBE 的单调时钟时间（us），初值极小促使启动后立即探测；仅在 lock 内访问。 */
    private var lastProbeUs = Long.MIN_VALUE / 2
    /** PROBE 包递增序号；仅在 lock 内访问。 */
    private var probeSeq = 0L
    /** 最近一次已通知的源列表摘要键，用于去重回调；仅在 lock 内访问。 */
    private var lastKey: String = ""

    /** 绑定发现端口、清空状态并启动 ticker 线程；重复调用幂等，端口绑定失败回调 onError 并返回 false。 */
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

    /** 后台循环：按需广播 PROBE、淘汰过期源，并在列表摘要变化时于锁内回调 onSourcesChanged。 */
    private fun tickerLoop() {
        while (running) {
            try {
                val now = clock()
                synchronized(lock) {
                    // 仅在列表为空且到达探测间隔时广播 PROBE；列表非空后停止主动探测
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
            // 固定节拍休眠，驱动探测与过期清理
            try {
                Thread.sleep(TICK_MS)
            } catch (ie: InterruptedException) {
                break
            }
        }
    }

    /** 构造并广播 PROBE 包；调用方必须持有 lock（Locked 后缀约定），发送异常仅记日志。 */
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

    /** 收包回调：解析并校验 BEACON 后更新源列表，摘要变化时在锁内回调 onSourcesChanged；其余包直接忽略。 */
    private fun handlePacket(data: ByteArray, length: Int, from: java.net.InetSocketAddress) {
        if (!running) return
        val pkt = Packet.decode(data, 0, length) ?: return
        if (pkt.type != PacketType.BEACON) return
        val payload = DiscoveryCodec.decodeBeaconPayload(pkt.payload, pkt.payload.size) ?: return
        // 以数据报来源 IP 作为源地址，不采用负载内地址
        val host = from.address?.hostAddress ?: return
        val source = DiscoveredSource(
            name = payload.name.ifBlank { "源设备" },
            host = host,
            audioPort = payload.audioPort,
            sessionId = pkt.sessionId,
            lastSeenUs = clock(),
        )
        synchronized(lock) {
            // 持锁后再次检查 running，避免与 stop 清理竞争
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

    /** 生成源列表摘要键（按关键字段排序拼接），用于过滤无实质变化的回调。 */
    private fun keyOf(items: List<DiscoveredSource>): String =
        items.map { "${it.host}|${it.audioPort}|${it.sessionId}|${it.name}" }
            .sorted()
            .joinToString(";")

    /** 发现管理的时间参数与日志标签。 */
    companion object {
        /** 日志标签。 */
        private const val TAG = "DiscoveryManager"
        /** 列表为空时两次 PROBE 广播之间的最小间隔（us）。 */
        private const val PROBE_INTERVAL_US = 2_000_000L
        /** ticker 轮询周期（ms），决定探测与过期清理触发粒度。 */
        private const val TICK_MS = 200L
    }
}
