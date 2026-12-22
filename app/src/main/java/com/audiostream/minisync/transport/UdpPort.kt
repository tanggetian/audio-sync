/**
 * 音频/控制 UDP 端口：提供单收包线程、fanout 单播发送线程与同步控制包发送能力。
 */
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
    /** 保护 socket 与收发线程生命周期（start/stop）的互斥锁。 */
    private val lock = Any()
    /** 串行化底层 DatagramSocket.send；sendTo 与 fanout 发送线程共用。 */
    private val sendLock = Any()
    /** fanout 待发送帧队列（有界阻塞队列）；发送线程消费，满时入队方负责丢弃最旧帧。 */
    private val audioQueue = LinkedBlockingDeque<ByteArray>(FANOUT_QUEUE_CAPACITY)

    /** @Volatile 当前 socket；stop 时置 null，关闭 socket 可唤醒阻塞中的 receive。 */
    @Volatile private var socket: DatagramSocket? = null
    /** @Volatile 运行标志，控制收发线程退出。 */
    @Volatile private var running = false
    /** 接收线程（daemon）；仅在 lock 内读写。 */
    private var recvThread: Thread? = null
    /** fanout 发送线程（daemon）；仅在 lock 内读写。 */
    private var sendThread: Thread? = null

    /** 实际绑定端口；-1 表示未绑定（bindPort 为 0 时由系统分配临时端口）。 */
    @Volatile var localPort: Int = -1
        private set

    /** 收包回调（拷贝后的数据、有效长度、来源地址）；在接收线程执行，@Volatile 支持热替换。 */
    @Volatile var onPacket: ((ByteArray, Int, InetSocketAddress) -> Unit)? = null
    /** 返回当前 fanout 目标地址快照的回调；发送线程在发送每帧前调用。 */
    @Volatile var fanoutTargets: (() -> List<InetSocketAddress>)? = null

    /** fanout 队列满时丢弃的最旧帧累计数（原子累加，可无锁读取）。 */
    private val _droppedFrames = AtomicLong(0)
    /** 成功向至少一个目标发送的 fanout 帧累计数（原子累加）。 */
    private val _fanoutFramesSent = AtomicLong(0)
    /** 已接收数据报累计数（原子累加）。 */
    private val _receivedPackets = AtomicLong(0)
    /** 发送失败累计次数（含 sendTo 与 fanout，原子累加）。 */
    private val _sendErrors = AtomicLong(0)

    /** 因队列满被丢弃的 fanout 帧累计数。 */
    val droppedFrames: Long get() = _droppedFrames.get()
    /** 成功发送的 fanout 帧累计数。 */
    val fanoutFramesSent: Long get() = _fanoutFramesSent.get()
    /** 已接收数据报累计数。 */
    val receivedPackets: Long get() = _receivedPackets.get()
    /** 发送失败累计次数。 */
    val sendErrors: Long get() = _sendErrors.get()

    /** 绑定端口并启动接收/发送线程；重复调用幂等，失败清理并返回 false。 */
    fun start(): Boolean {
        synchronized(lock) {
            if (running) return true
            return try {
                val s = DatagramSocket(null)
                // 允许地址复用与广播发送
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
                // 收包与 fanout 发送各使用独立 daemon 线程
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

    /** 停止收发线程、关闭 socket 并清空 fanout 队列；join 线程限时等待，可重复调用。 */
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
            // 持锁关闭 socket，唤醒阻塞中的 receive
            closeSocket()
        }
        recv?.interrupt()
        send?.interrupt()
        joinQuietly(recv, 500)
        joinQuietly(send, 500)
        // 清空尚未发送的 fanout 帧，避免停止后残留
        audioQueue.clear()
    }

    /** 关闭当前 socket 并置空引用；调用方需持有 lock。 */
    private fun closeSocket() {
        try {
            socket?.close()
        } catch (_: Throwable) {
        }
        socket = null
    }

    /** 启动失败回滚：清除运行标志并关闭 socket。 */
    private fun closeQuietly() {
        running = false
        closeSocket()
    }

    /** 同步发送（控制包/单播回复），线程安全。 */
    fun sendTo(data: ByteArray, length: Int, target: InetSocketAddress): Boolean {
        val s = socket ?: return false
        if (length <= 0 || length > data.size) return false
        // 截断到协议单数据报上限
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
            // 队列满时循环丢弃最旧帧直到能放入新帧，并记录本次发生丢弃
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

    /** 接收循环：阻塞收包、拷贝有效数据后回调 onPacket；停止或 socket 关闭时退出，单包回调异常不终止循环。 */
    private fun receiveLoop(s: DatagramSocket) {
        // 复用同一接收缓冲，拷贝后再交给回调，避免下一轮收包覆盖数据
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

    /** 发送循环：限时轮询 fanout 队列，取目标快照逐目标单播；队列空闲或目标为空直接跳过，停止时中断退出。 */
    private fun sendLoop(s: DatagramSocket) {
        while (running) {
            try {
                // 限时等待下一帧，超时后回到循环检查 running
                val packet = audioQueue.pollFirst(20, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                // 每帧发送前取目标快照；无目标时该帧直接丢弃
                val targets = fanoutTargets?.invoke() ?: emptyList()
                if (targets.isEmpty()) continue
                var sentAny = false
                for (target in targets) {
                    try {
                        // 与 sendTo 共用 sendLock，避免多线程并发操作同一 DatagramSocket
                        synchronized(sendLock) {
                            s.send(DatagramPacket(packet, 0, packet.size, target))
                        }
                        // 只要有一个目标发送成功，该帧即计为已 fanout 发送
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

    /** 端口号、数据报上限、缓冲/队列容量与线程 join 工具。 */
    companion object {
        /** 日志标签。 */
        private const val TAG = "UdpPort"
        /** 音频/控制流默认 UDP 端口。 */
        const val AUDIO_PORT = 57421
        /** 发现协议默认 UDP 端口。 */
        const val DISCOVERY_PORT = 57430
        /** 单个 UDP 数据报的最大字节数（收发缓冲按此尺寸分配）。 */
        const val MAX_DATAGRAM = 2048
        /** socket 收发缓冲区大小（字节），为单数据报上限留足余量。 */
        private const val BUFFER_SIZE = 64 * 1024
        /** fanout 队列容量（帧）；满时丢最旧帧并计入 droppedFrames。 */
        private const val FANOUT_QUEUE_CAPACITY = 32

        /** 限时 join 线程并吞掉异常；t 为 null 时直接返回。 */
        private fun joinQuietly(t: Thread?, ms: Long) {
            if (t == null) return
            try {
                t.join(ms)
            } catch (_: Throwable) {
            }
        }
    }
}
