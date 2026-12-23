/**
 * 发现端口实现：封装发现用 UDP socket 的绑定、收发与广播地址枚举。
 */
package com.audiostream.minisync.transport

import com.audiostream.minisync.core.AppLog
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.util.concurrent.atomic.AtomicLong

/**
 * 发现端口（默认 57430）：接收/发送 BEACON 与 PROBE 广播。
 */
class DiscoveryPort(private val bindPort: Int = UdpConstants.DISCOVERY_PORT) {
    /** 保护 socket 生命周期与接收线程字段（start/stop）的互斥锁。 */
    private val lock = Any()
    /** 串行化底层 DatagramSocket.send，保证多线程发送互斥。 */
    private val sendLock = Any()

    /** @Volatile 当前 socket；stop 时置 null，关闭 socket 可唤醒阻塞的 receive。 */
    @Volatile private var socket: DatagramSocket? = null
    /** @Volatile 运行标志，控制接收循环退出。 */
    @Volatile private var running = false
    /** 接收线程（daemon）；仅在 lock 内读写。 */
    private var recvThread: Thread? = null

    /** 实际绑定端口；-1 表示未绑定（bindPort 为 0 时由系统分配临时端口）。 */
    @Volatile var localPort: Int = -1
        private set

    /** 收包回调（数据拷贝、有效长度、来源地址）；在接收线程执行，@Volatile 支持替换或置空。 */
    @Volatile var onPacket: ((ByteArray, Int, InetSocketAddress) -> Unit)? = null

    /** 已接收数据报计数（原子累加，供统计无锁读取）。 */
    private val _receivedPackets = AtomicLong(0)
    /** 已接收数据报累计数。 */
    val receivedPackets: Long get() = _receivedPackets.get()

    /** 绑定发现端口并启动接收线程；重复调用幂等，失败记录日志并清理后返回 false。 */
    fun start(): Boolean {
        synchronized(lock) {
            if (running) return true
            return try {
                val s = DatagramSocket(null)
                // 允许地址复用与广播发送，便于同机多实例及局域网发现
                s.reuseAddress = true
                s.broadcast = true
                // 调大收发缓冲区；设置失败不影响绑定流程
                try {
                    s.sendBufferSize = BUFFER_SIZE
                    s.receiveBufferSize = BUFFER_SIZE
                } catch (_: Throwable) {
                }
                s.bind(InetSocketAddress(bindPort))
                socket = s
                localPort = s.localPort
                running = true
                recvThread = Thread({ receiveLoop(s) }, "minisync-discovery-$localPort").also {
                    it.isDaemon = true
                    it.start()
                }
                true
            } catch (t: Throwable) {
                AppLog.e(TAG, "DiscoveryPort bind:$bindPort 失败: ${t.message}")
                running = false
                try {
                    socket?.close()
                } catch (_: Throwable) {
                }
                socket = null
                false
            }
        }
    }

    /** join=false 用于主线程调用：只同步关闭 socket 释放端口，接收线程异步退出。 */
    fun stop(join: Boolean = true) {
        val t: Thread?
        synchronized(lock) {
            if (!running && socket == null) return
            running = false
            t = recvThread
            recvThread = null
            try {
                socket?.close()
            } catch (_: Throwable) {
            }
            socket = null
        }
        t?.interrupt()
        if (join && t != null) {
            try {
                t.join(500)
            } catch (_: Throwable) {
            }
        }
    }

    /** 同步向单个目标发送数据报；长度非法返回 false，异常记日志并返回 false；用 sendLock 与其它发送互斥。 */
    fun sendTo(data: ByteArray, length: Int, target: InetSocketAddress): Boolean {
        val s = socket ?: return false
        if (length <= 0 || length > data.size) return false
        // 截断到协议单数据报上限，避免发送越界数据
        val len = length.coerceAtMost(UdpConstants.MAX_DATAGRAM)
        return try {
            synchronized(sendLock) {
                s.send(DatagramPacket(data, 0, len, target))
            }
            true
        } catch (t: Throwable) {
            if (running) AppLog.w(TAG, "sendTo ${target} 失败: ${t.message}")
            false
        }
    }

    /** 发送到所有非回环 IPv4 广播地址 + 255.255.255.255，返回成功目标数。 */
    fun sendBroadcast(data: ByteArray, length: Int): Int {
        if (length <= 0 || length > data.size) return 0
        val port = if (localPort > 0) localPort else bindPort
        var ok = 0
        for (addr in broadcastAddresses()) {
            if (sendTo(data, length, InetSocketAddress(addr, port))) ok++
        }
        return ok
    }

    /** 接收循环：阻塞收包并拷贝有效数据后回调 onPacket；停止或关闭 socket 时退出，单包回调异常不中断循环。 */
    private fun receiveLoop(s: DatagramSocket) {
        // 复用同一接收缓冲区，拷贝后再交给回调，避免下一轮收包覆盖数据
        val buf = ByteArray(UdpConstants.MAX_DATAGRAM)
        while (running) {
            try {
                val dp = DatagramPacket(buf, buf.size)
                s.receive(dp)
                val len = dp.length
                val copy = buf.copyOf(len)
                val from = dp.socketAddress as? InetSocketAddress ?: continue
                _receivedPackets.incrementAndGet()
                try {
                    onPacket?.invoke(copy, len, from)
                } catch (t: Throwable) {
                    AppLog.e(TAG, "onPacket 异常: ${t.message}")
                }
            } catch (se: SocketException) {
                if (!running) break
            } catch (t: Throwable) {
                if (!running) break
                AppLog.w(TAG, "receiveLoop 异常: ${t.message}")
            }
        }
    }

    /** 发现端口常量与广播地址工具。 */
    companion object {
        /** 日志标签。 */
        private const val TAG = "DiscoveryPort"
        /** socket 收发缓冲区大小（字节），为单数据报上限留足余量。 */
        private const val BUFFER_SIZE = 64 * 1024

        /** 枚举所有 up 且非回环 IPv4 接口的广播地址，追加受限广播并去重返回。 */
        fun broadcastAddresses(): List<InetAddress> {
            val out = LinkedHashSet<InetAddress>()
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return listOf(limitedBroadcast())
                for (nif in interfaces) {
                    try {
                        // 跳过未启用/回环接口；单个网卡异常不影响其余接口枚举
                        if (!nif.isUp || nif.isLoopback) continue
                        for (ia in nif.interfaceAddresses) {
                            val addr = ia.address
                            if (addr is Inet4Address) {
                                val b = ia.broadcast
                                if (b != null) out.add(b)
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
            } catch (_: Throwable) {
            }
            out.add(limitedBroadcast())
            return out.toList()
        }

        /** 构造受限广播地址 255.255.255.255；构造失败时退回回环地址作兜底。 */
        private fun limitedBroadcast(): InetAddress =
            try {
                InetAddress.getByAddress(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()))
            } catch (_: Throwable) {
                InetAddress.getLoopbackAddress()
            }
    }
}
