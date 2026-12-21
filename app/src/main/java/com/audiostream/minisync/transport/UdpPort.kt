package com.audiostream.minisync.transport

import com.audiostream.minisync.core.AppLog
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketException
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.atomic.AtomicLong

/**
 * 音频/控制 UDP 端口。
 * - 单接收线程：收包拷贝后回调 onPacket；
 * - 单发送线程：消费 fanout 队列，向 fanoutTargets 快照逐目标单播；
 * - sendTo 同步发送（控制包/单播回复），与 fanout 发送线程用锁互斥；
 * - fanout 队列容量 32 帧，满丢最旧并计 droppedFrames。
 */
class UdpPort(private val bindPort: Int) {
    private val lock = Any()
    private val sendLock = Any()
    private val audioQueue = LinkedBlockingDeque<ByteArray>(FANOUT_QUEUE_CAPACITY)

    @Volatile private var socket: DatagramSocket? = null
    @Volatile private var running = false
    private var recvThread: Thread? = null
    private var sendThread: Thread? = null

    @Volatile var localPort: Int = -1
        private set

    @Volatile var onPacket: ((ByteArray, Int, InetSocketAddress) -> Unit)? = null
    @Volatile var fanoutTargets: (() -> List<InetSocketAddress>)? = null

    private val _droppedFrames = AtomicLong(0)
    private val _fanoutFramesSent = AtomicLong(0)
    private val _receivedPackets = AtomicLong(0)
    private val _sendErrors = AtomicLong(0)

    val droppedFrames: Long get() = _droppedFrames.get()
    val fanoutFramesSent: Long get() = _fanoutFramesSent.get()
    val receivedPackets: Long get() = _receivedPackets.get()
    val sendErrors: Long get() = _sendErrors.get()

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
                recvThread = Thread({ receiveLoop(s) }, "minisync-udp-recv-$localPort").also {
                    it.isDaemon = true
                    it.start()
                }
                sendThread = Thread({ sendLoop(s) }, "minisync-udp-send-$localPort").also {
                    it.isDaemon = true
                    it.start()
                }
                true
            } catch (t: Throwable) {
                AppLog.e(TAG, "UdpPort bind:$bindPort 失败: ${t.message}")
                closeQuietly()
                false
            }
        }
    }

    fun stop() {
        val recv: Thread?
        val send: Thread?
        synchronized(lock) {
            if (!running && socket == null) return
            running = false
            recv = recvThread
            send = sendThread
            recvThread = null
            sendThread = null
            closeSocket()
        }
        recv?.interrupt()
        send?.interrupt()
        joinQuietly(recv, 500)
        joinQuietly(send, 500)
        audioQueue.clear()
    }

    private fun closeSocket() {
        try {
            socket?.close()
        } catch (_: Throwable) {
        }
        socket = null
    }

    private fun closeQuietly() {
        running = false
        closeSocket()
    }

    /** 同步发送（控制包/单播回复），线程安全。 */
    fun sendTo(data: ByteArray, length: Int, target: InetSocketAddress): Boolean {
        val s = socket ?: return false
        if (length <= 0 || length > data.size) return false
        val len = length.coerceAtMost(MAX_DATAGRAM)
        return try {
            synchronized(sendLock) {
                s.send(DatagramPacket(data, 0, len, target))
            }
            true
        } catch (t: Throwable) {
            _sendErrors.incrementAndGet()
            if (running) AppLog.w(TAG, "sendTo ${target} 失败: ${t.message}")
            false
        }
    }

    /** 入队广播帧；队列满丢最旧并计 droppedFrames。 */
    fun enqueueFanout(data: ByteArray, length: Int): Boolean {
        if (length <= 0 || length > data.size || !running) return false
        val copy = data.copyOf(length.coerceAtMost(MAX_DATAGRAM))
        return try {
            var dropped = false
            while (!audioQueue.offerLast(copy)) {
                if (audioQueue.pollFirst() != null) {
                    dropped = true
                } else {
                    break
                }
            }
            if (dropped) _droppedFrames.incrementAndGet()
            true
        } catch (t: Throwable) {
            false
        }
    }

    private fun receiveLoop(s: DatagramSocket) {
        val buf = ByteArray(MAX_DATAGRAM)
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

    private fun sendLoop(s: DatagramSocket) {
        while (running) {
            try {
                val packet = audioQueue.pollFirst(20, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                val targets = fanoutTargets?.invoke() ?: emptyList()
                if (targets.isEmpty()) continue
                var sentAny = false
                for (target in targets) {
                    try {
                        synchronized(sendLock) {
                            s.send(DatagramPacket(packet, 0, packet.size, target))
                        }
                        sentAny = true
                    } catch (t: Throwable) {
                        _sendErrors.incrementAndGet()
                        if (!running) break
                    }
                }
                if (sentAny) _fanoutFramesSent.incrementAndGet()
            } catch (ie: InterruptedException) {
                if (!running) break
            } catch (t: Throwable) {
                if (!running) break
                AppLog.w(TAG, "sendLoop 异常: ${t.message}")
            }
        }
    }

    companion object {
        private const val TAG = "UdpPort"
        const val AUDIO_PORT = 57421
        const val DISCOVERY_PORT = 57430
        const val MAX_DATAGRAM = 2048
        private const val BUFFER_SIZE = 64 * 1024
        private const val FANOUT_QUEUE_CAPACITY = 32

        private fun joinQuietly(t: Thread?, ms: Long) {
            if (t == null) return
            try {
                t.join(ms)
            } catch (_: Throwable) {
            }
        }
    }
}
