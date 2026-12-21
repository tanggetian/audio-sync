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
class DiscoveryPort(private val bindPort: Int = UdpPort.DISCOVERY_PORT) {
    private val lock = Any()
    private val sendLock = Any()

    @Volatile private var socket: DatagramSocket? = null
    @Volatile private var running = false
    private var recvThread: Thread? = null

    @Volatile var localPort: Int = -1
        private set

    @Volatile var onPacket: ((ByteArray, Int, InetSocketAddress) -> Unit)? = null

    private val _receivedPackets = AtomicLong(0)
    val receivedPackets: Long get() = _receivedPackets.get()

    fun start(): Boolean {
        synchronized(lock) {
            if (running) return true
            return try {
                val s = DatagramSocket(null)
                s.reuseAddress = true
                s.broadcast = true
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

    fun sendTo(data: ByteArray, length: Int, target: InetSocketAddress): Boolean {
        val s = socket ?: return false
        if (length <= 0 || length > data.size) return false
        val len = length.coerceAtMost(UdpPort.MAX_DATAGRAM)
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

    private fun receiveLoop(s: DatagramSocket) {
        val buf = ByteArray(UdpPort.MAX_DATAGRAM)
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

    companion object {
        private const val TAG = "DiscoveryPort"
        private const val BUFFER_SIZE = 64 * 1024

        fun broadcastAddresses(): List<InetAddress> {
            val out = LinkedHashSet<InetAddress>()
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return listOf(limitedBroadcast())
                for (nif in interfaces) {
                    try {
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

        private fun limitedBroadcast(): InetAddress =
            try {
                InetAddress.getByAddress(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()))
            } catch (_: Throwable) {
                InetAddress.getLoopbackAddress()
            }
    }
}
