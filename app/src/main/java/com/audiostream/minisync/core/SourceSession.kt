package com.audiostream.minisync.core

import com.audiostream.minisync.sync.AdaptiveDelayController
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom

/**
 * 源端会话状态机（纯逻辑，无 Android 依赖）。
 *
 * - 动态维护活跃接收端槽位，不设固定数量上限（按 deviceId 复用，peerId 在协议空间 1..65534 内分配，
 *   3.5s 超时移除）；实际可连接数量由 Wi-Fi 空口/AP 转发与源端性能决定，连接较多时可能卡顿；
 * - 校验 HELLO/PING/STATS/MCAST_ACK，回复 HELLO_ACK/PONG，生成 AUDIO 包头；
 * - 每秒依据新鲜 STATS 报告做会话级自适应延迟决策（快升慢降），变化时向所有活跃接收端逐个单播 SET_DELAY；
 * - 协议 v2 传输状态机：AUTO 初始单播并在首个接收端加入后探测组播（每 100ms 发 MCAST_PROBE，全部活跃接收端
 *   MCAST_ACK 确认则切组播并单播 SET_TRANSPORT(MULTICAST, epoch++)；800ms 未全部确认则固定单播，本会话不再探测；
 *   探测期间若全部接收端已超时移除则放弃本轮探测但不固定单播，后续新 HELLO 仍可重新探测）；
 *   组播下仅在存在活跃接收端时每 1s 周期探测（全部接收端移除后停止探测，新 HELLO 加入后恢复），
 *   新加入接收端有 1.5s 宽限期，宽限期后连续两个 STATS 窗口 multicastRxFrames==0 或连续两个窗口
 *   丢帧数达到阈值（组播高丢包会令无损 PCM 出现杂音/卡顿）则回退单播并置 transportFallback=true
 *   （本会话不再切回，AUTO 与手动组播均生效）；MANUAL_MULTICAST 初始直接组播、不探测；
 *   MANUAL_UNICAST 始终单播、不探测、不回退。
 */
class SourceSession(
    val sessionId: Long,
    val deviceName: String,
    private val clock: () -> Long = { MonotonicClock.nowUs() },
    private val send: (ByteArray, InetSocketAddress) -> Unit,
    /** 音质档位（会话级统一，写入 HELLO_ACK 与状态快照）。 */
    private val quality: AudioQuality = AudioQuality.DEFAULT,
    /** 传输策略（自动/强制组播/强制单播）；单独保存为私有字段，避免与公开方法 transportPolicy() 同名冲突。 */
    transportPolicy: TransportPolicy = TransportPolicy.DEFAULT,
    /** 组播探测包发送回调（由 UdpPort.sendMulticast 注入；默认空实现便于纯逻辑单测）。 */
    private val sendMulticast: (ByteArray) -> Unit = {},
) {
    /** 单个活跃接收端的信息快照。 */
    data class PeerInfo(
        /** 源端分配的 peerId（1..65534）。 */
        val peerId: Int,
        /** 接收端 deviceId 的十六进制字符串（用于跨重连识别同一设备）。 */
        val deviceIdHex: String,
        /** 接收端当前通信地址（IP + 音频端口）。 */
        val address: InetSocketAddress,
        /** 最近一次收到该接收端合法包的时间（源端单调时钟，us）。 */
        val lastSeenUs: Long,
        /** 接收端在 HELLO 中声明的偏好延迟（仅展示/诊断用）。 */
        val preferredDelayMs: Int,
        /** 接收端最近上报的往返时延（毫秒）。 */
        val rttMs: Int = 0,
        /** 接收端最近上报的累计丢帧数。 */
        val lossFrames: Int = 0,
        /** 接收端最近上报的累计迟到帧数。 */
        val lateFrames: Int = 0,
        /** 接收端最近上报的当前缓冲帧数。 */
        val bufferedFrames: Int = 0,
        /** 接收端最近上报的组播接收帧数。 */
        val multicastRxFrames: Int = 0,
        /** 该接收端是否已通过 MCAST_ACK/STATS 确认组播可达。 */
        val mcastConfirmed: Boolean = false,
    )

    /** 源端会话状态快照，供 UI 与状态发布读取。 */
    data class Snapshot(
        /** 当前活跃接收端数量。 */
        val receiverCount: Int,
        /** 当前会话级延迟 D（ms）。 */
        val delayMs: Int,
        /** 延迟版本号，每次 D 变更严格递增。 */
        val epoch: Long,
        /** 活跃接收端列表（按 peerId 升序）。 */
        val peers: List<PeerInfo>,
        /** 因格式/会话/地址校验失败被丢弃的包计数。 */
        val rejectedPackets: Long,
        /** 因超时被移除的接收端累计数。 */
        val expiredPeers: Long,
        /** 当前音质档位对应的音频格式（[HelloAckPayload.FORMAT_OPUS]/[FORMAT_PCM]）。 */
        val audioFormat: Int = HelloAckPayload.FORMAT_OPUS,
        /** 当前音质档位的帧时长（毫秒）。 */
        val frameDurationMs: Int = AudioQuality.DEFAULT.frameDurationMs,
        /** 当前音质档位的码率（kbps）。 */
        val bitrateKbps: Int = AudioQuality.DEFAULT.bitrateKbps,
        /** 当前传输策略（自动/组播/单播）。 */
        val transportPolicy: TransportPolicy = TransportPolicy.DEFAULT,
        /** 当前实际生效的传输方式（单播/组播）。 */
        val transportMode: TransportMode = TransportMode.UNICAST,
        /** 是否因组播异常回退为单播（同一会话保持 true）。 */
        val transportFallback: Boolean = false,
        /** 会话派生的组播组地址（IPv4 主机序 int）。 */
        val multicastGroup: Int = 0,
        /** 组播端口（固定为 [Protocol.AUDIO_PORT]）。 */
        val multicastPort: Int = 0,
        /** 传输切换版本号，随 SET_TRANSPORT 下发。 */
        val transportEpoch: Long = 0L,
    )

    /** 内部槽位：保存一个接收端的身份、地址、最近一次 STATS 报告与组播确认状态。 */
    private class Slot(
        val peerId: Int,
        val deviceIdHex: String,
        var address: InetSocketAddress,
        var lastSeenUs: Long,
        var preferredDelayMs: Int,
        var report: Report? = null,
        /** 该接收端最近一次 HELLO 加入时刻（us），组播宽限期以此计时。 */
        var joinedAtUs: Long = 0L,
        var rttMs: Int = 0,
        var lossFrames: Int = 0,
        var lateFrames: Int = 0,
        var bufferedFrames: Int = 0,
        var multicastRxFrames: Int = 0,
        /** 是否已确认组播可达（MCAST_ACK 或 STATS rx>0）。 */
        var mcastConfirmed: Boolean = false,
        /** 组播模式下连续 multicastRxFrames==0 的 STATS 窗口计数。 */
        var zeroMcastWindows: Int = 0,
        /** 组播模式下连续丢帧达到阈值的 STATS 窗口计数。 */
        var lossyMcastWindows: Int = 0,
    )

    /** 带接收时间的自适应延迟报告。 */
    private class Report(
        val receivedAtUs: Long,
        val adaptive: AdaptiveDelayController.ReceiverReport,
    )

    /** 传输策略（构造后不可变）。 */
    private val policy: TransportPolicy = transportPolicy

    /** 当前实际生效的传输方式；音频/控制线程可能跨线程读取，使用 @Volatile 保证可见性。 */
    @Volatile
    private var transportMode: TransportMode =
        if (policy == TransportPolicy.MULTICAST) TransportMode.MULTICAST else TransportMode.UNICAST

    /** 传输切换版本号：每次模式切换严格递增，随 SET_TRANSPORT 下发。 */
    @Volatile
    private var transportEpoch = 0L

    /** 是否因组播异常回退为单播（同一会话保持 true，不再切回组播）。 */
    @Volatile
    private var transportFallback = false

    /** AUTO 策略下是否已固定为单播（探测超时或回退后为 true，本会话不再探测）。 */
    private var transportResolvedUnicast = false

    /** 是否处于首次组播探测阶段（等待全部活跃接收端 MCAST_ACK 确认）。 */
    private var probing = false

    /** 当前探测阶段开始时刻（us）；新接收端加入时重置，给新设备重新计时。 */
    private var probeStartedUs = 0L

    /** 上次发送 MCAST_PROBE 的时刻（us）；取极小值保证首个 tick 立即探测。 */
    private var lastProbeSentUs = Long.MIN_VALUE / 2

    /** MCAST_PROBE 序号（同时写入包头 seq 与负载 probeSeq）。 */
    private var probeSeq = 0L

    /** 会话派生的组播组地址（IPv4 主机序 int）与固定组播端口；单播策略下仅 HELLO_ACK 填 0。 */
    private val multicastGroup = multicastGroupForSession(sessionId)
    private val multicastPort = Protocol.AUDIO_PORT

    /** 会话级自适应延迟控制器（源端统一决策）。 */
    private val controller = AdaptiveDelayController(
        initialDelayMs = AdaptiveDelayController.INITIAL_DELAY_MS,
        initialEpoch = 1L,
    )

    /** 活跃接收端槽位表：不设固定上限，数量受协议 peerId 空间（1..65534）与实际网络/设备性能约束。 */
    private val slots = ArrayList<Slot>()

    /** 下一个待分配的 peerId；到上限后回绕并跳过已占用值。 */
    private var nextPeerId = 1

    /** 上次评估自适应延迟的时间（每 EVAL_INTERVAL_US 评估一次）。 */
    private var lastEvalUs = Long.MIN_VALUE / 2

    /** 上次延迟 D 变更并逐个单播 SET_DELAY 的时间（变更后需等待新报告再评估）。 */
    private var lastDelayChangeUs = Long.MIN_VALUE / 2
    private var rejectedPackets = 0L
    private var expiredPeers = 0L

    /** 入口：解码并分发 HELLO / PING / STATS / MCAST_ACK，其他类型或非法包直接计数丢弃。 */
    @Synchronized
    fun onPacket(data: ByteArray, length: Int, from: InetSocketAddress) {
        val pkt = Packet.decode(data, 0, length)
        if (pkt == null) {
            rejectedPackets++
            return
        }
        val now = clock()
        when (pkt.type) {
            PacketType.HELLO -> handleHello(pkt, from, now)
            PacketType.PING -> handlePing(pkt, from, now)
            PacketType.STATS -> handleStats(pkt, from, now)
            PacketType.MCAST_ACK -> handleMcastAck(pkt, from, now)
            else -> rejectedPackets++
        }
    }

    /**
     * 处理 HELLO：按 deviceId 复用槽位，新设备动态分配 peerId 并回复 HELLO_ACK（协议 v2 字段）。
     * 不限制接收端数量；只有在协议 peerId 空间（1..65534）耗尽时才会拒绝新设备。
     * 活跃槽位拒绝来自其他 IP 的同 deviceId HELLO（防伪造/串台）。
     * 每次合法 HELLO 都把槽位视为一次新连接：重置组播确认/宽限期计时，并按需开始或重置探测计时。
     */
    private fun handleHello(pkt: Packet, from: InetSocketAddress, now: Long) {
        if (pkt.sessionId != 0L ||
            pkt.peerId != Protocol.INVALID_PEER_ID ||
            pkt.dstId != 0
        ) {
            rejectedPackets++
            return
        }
        val hello = HelloPayload.decode(pkt.payload, pkt.payload.size)
        if (hello == null) {
            rejectedPackets++
            return
        }
        val deviceIdHex = hex(hello.deviceId)
        val port = if (hello.localPort != 0) hello.localPort else from.port
        val addr = InetSocketAddress(from.address, port)

        var slot = slots.firstOrNull { it.deviceIdHex == deviceIdHex }
        if (slot != null) {
            val sameIp = sameAddress(slot.address, from)
            if (!sameIp && now - slot.lastSeenUs <= PEER_TIMEOUT_US) {
                // 活跃槽位不允许来自其他源 IP 的 HELLO 顶替（防伪造/串台）
                rejectedPackets++
                return
            }
            if (!sameIp) slot.report = null
            slot.address = addr
            slot.lastSeenUs = now
            slot.preferredDelayMs = hello.preferredDelayMs
            // 重新握手视为新连接：重置组播确认与宽限期计时（已有其它槽位的确认状态不受影响）
            slot.joinedAtUs = now
            slot.mcastConfirmed = false
            slot.zeroMcastWindows = 0
            slot.lossyMcastWindows = 0
        } else {
            val peerId = allocatePeerId() ?: run {
                rejectedPackets++
                return
            }
            slot = Slot(
                peerId = peerId,
                deviceIdHex = deviceIdHex,
                address = addr,
                lastSeenUs = now,
                preferredDelayMs = hello.preferredDelayMs,
                // 新槽位：记录加入时刻，组播确认与零接收窗口从零开始
                joinedAtUs = now,
            )
            slots.add(slot)
        }

        val ack = HelloAckPayload(
            assignedPeerId = slot.peerId,
            delayMs = controller.delayMs,
            delayEpoch = controller.epoch,
            audioFormat = if (quality.isPcm) HelloAckPayload.FORMAT_PCM else HelloAckPayload.FORMAT_OPUS,
            frameDurationMs = quality.frameDurationMs,
            bitrateKbps = quality.bitrateKbps,
            transportPolicy = policy.ordinal,
            transportMode = transportMode.ordinal,
            // 单播策略下 HELLO_ACK 的组播地址/端口填 0；其他策略下发会话派生值
            multicastGroup = if (policy == TransportPolicy.UNICAST) 0 else multicastGroup,
            multicastPort = if (policy == TransportPolicy.UNICAST) 0 else multicastPort,
        )
        val resp = Packet(
            type = PacketType.HELLO_ACK,
            sessionId = sessionId,
            peerId = Protocol.SOURCE_PEER_ID,
            dstId = slot.peerId,
            timestampUs = now,
            payload = HelloAckPayload.encode(ack),
        ).encode()
        send(resp, slot.address)

        // AUTO 初始单播阶段：首个接收端加入后开始组播探测；
        // 探测进行中若有新设备加入，则重置 probeStartedUs（给新设备重新计时，避免其尚未确认即被判定超时）。
        if (policy == TransportPolicy.AUTO &&
            !transportResolvedUnicast &&
            transportMode == TransportMode.UNICAST
        ) {
            if (!probing) {
                startProbing(now)
            } else {
                probeStartedUs = now
            }
        } else if (policy == TransportPolicy.AUTO &&
            !transportResolvedUnicast &&
            transportMode == TransportMode.MULTICAST
        ) {
            // 组播阶段新接收端加入：立即补发一次探测包，让新设备尽快确认组播可达（无需等满 1s 周期）
            lastProbeSentUs = Long.MIN_VALUE / 2
        }
    }

    /** 处理 PING：校验会话与槽位地址后回显 PONG，并携带当前 D/epoch 与时间戳。 */
    private fun handlePing(pkt: Packet, from: InetSocketAddress, now: Long) {
        if (pkt.sessionId != sessionId || pkt.dstId != Protocol.SOURCE_PEER_ID) {
            rejectedPackets++
            return
        }
        val slot = slots.firstOrNull { it.peerId == pkt.peerId }
        if (slot == null || !sameAddress(slot.address, from)) {
            rejectedPackets++
            return
        }
        slot.lastSeenUs = now
        val t1 = pkt.timestampUs
        val t2 = clock()
        val t3 = clock()
        val pong = PongPayload(
            echoT1 = t1,
            t2 = t2,
            t3 = t3,
            delayMs = controller.delayMs,
            delayEpoch = controller.epoch,
        )
        val resp = Packet(
            type = PacketType.PONG,
            sessionId = sessionId,
            peerId = Protocol.SOURCE_PEER_ID,
            dstId = slot.peerId,
            timestampUs = t3,
            payload = PongPayload.encode(pong),
        ).encode()
        send(resp, slot.address)
    }

    /**
     * 处理 STATS：校验后记录该接收端的自适应报告与 v2 统计字段；
     * 在 AUTO 组播模式且超过加入宽限期后，按 multicastRxFrames 刷新确认状态或累计零接收窗口，
     * 连续两个零接收窗口触发回退单播。
     */
    private fun handleStats(pkt: Packet, from: InetSocketAddress, now: Long) {
        if (pkt.sessionId != sessionId || pkt.dstId != Protocol.SOURCE_PEER_ID) {
            rejectedPackets++
            return
        }
        val slot = slots.firstOrNull { it.peerId == pkt.peerId }
        if (slot == null || !sameAddress(slot.address, from)) {
            rejectedPackets++
            return
        }
        val stats = StatsPayload.decode(pkt.payload, pkt.payload.size)
        if (stats == null) {
            rejectedPackets++
            return
        }
        slot.lastSeenUs = now
        slot.rttMs = stats.rttMs
        slot.lossFrames = stats.lossFrames
        slot.lateFrames = stats.lateFrames
        slot.bufferedFrames = stats.bufferedFrames
        slot.multicastRxFrames = stats.multicastRxFrames
        slot.report = Report(
            receivedAtUs = now,
            adaptive = AdaptiveDelayController.ReceiverReport(
                suggestedDelayMs = stats.suggestedDelayMs,
                lateFrames = stats.lateFrames,
                underruns = stats.underruns,
                lossFrames = stats.lossFrames,
            ),
        )
        if (transportMode == TransportMode.MULTICAST) {
            val pastGrace = now - slot.joinedAtUs >= MCAST_GRACE_US
            if (stats.multicastRxFrames > 0) {
                // 组播模式下有接收帧即可确认可达（手动组播也刷新“组播已确认”展示）
                slot.zeroMcastWindows = 0
                slot.mcastConfirmed = true
                // 持续明显丢包同样影响听感（尤其无损 PCM）：连续窗口达到阈值后回退单播
                if (pastGrace && stats.lossFrames >= MCAST_LOSS_FALLBACK_FRAMES) {
                    slot.lossyMcastWindows++
                    if (slot.lossyMcastWindows >= MCAST_FALLBACK_WINDOWS) fallbackToUnicast(now)
                } else {
                    slot.lossyMcastWindows = 0
                }
            } else if (pastGrace) {
                // 宽限期后连续零接收窗口触发回退单播（AUTO 与手动组播均适用）
                slot.lossyMcastWindows = 0
                slot.zeroMcastWindows++
                if (slot.zeroMcastWindows >= MCAST_FALLBACK_WINDOWS) fallbackToUnicast(now)
            }
        }
    }

    /**
     * 处理 MCAST_ACK：校验会话/目标/负载/槽位地址后刷新 lastSeenUs 并标记该接收端组播可达；
     * 若处于首次探测阶段且全部槽位都已确认，则切入组播并广播 SET_TRANSPORT。
     * 强制单播策略下仅刷新 lastSeenUs，不改变任何传输状态。
     */
    private fun handleMcastAck(pkt: Packet, from: InetSocketAddress, now: Long) {
        if (pkt.sessionId != sessionId || pkt.dstId != Protocol.SOURCE_PEER_ID) {
            rejectedPackets++
            return
        }
        // probeSeq 仅用于诊断，不要求与当前 probeSeq 严格相等
        if (McastAckPayload.decode(pkt.payload, pkt.payload.size) == null) {
            rejectedPackets++
            return
        }
        val slot = slots.firstOrNull { it.peerId == pkt.peerId }
        if (slot == null || !sameAddress(slot.address, from)) {
            rejectedPackets++
            return
        }
        slot.lastSeenUs = now
        if (policy == TransportPolicy.UNICAST) return
        slot.mcastConfirmed = true
        slot.zeroMcastWindows = 0
        if (probing &&
            slots.isNotEmpty() &&
            slots.all { it.mcastConfirmed } &&
            transportMode == TransportMode.UNICAST
        ) {
            enterMulticast(now)
        }
    }

    /** 进入首次组播探测：重置所有槽位的确认/零窗口状态，并设置探测起始时刻。 */
    private fun startProbing(nowUs: Long) {
        probing = true
        probeStartedUs = nowUs
        lastProbeSentUs = Long.MIN_VALUE / 2
        slots.forEach {
            it.mcastConfirmed = false
            it.zeroMcastWindows = 0
            it.lossyMcastWindows = 0
        }
    }

    /** 发送一个组播探测包（包头与负载携带同一递增序号）；只走 sendMulticast，不占控制面单播通道。 */
    private fun sendProbe(nowUs: Long) {
        probeSeq++
        val pkt = Packet(
            type = PacketType.MCAST_PROBE,
            sessionId = sessionId,
            peerId = Protocol.SOURCE_PEER_ID,
            dstId = Protocol.BROADCAST_ID,
            seq = probeSeq,
            timestampUs = nowUs,
            payload = McastProbePayload.encode(McastProbePayload(probeSeq)),
        ).encode()
        lastProbeSentUs = nowUs
        sendMulticast(pkt)
    }

    /** 逐个单播 SET_TRANSPORT（控制面始终单播），携带当前模式与传输版本号。 */
    private fun broadcastSetTransport(nowUs: Long) {
        val payload = SetTransportPayload.encode(SetTransportPayload(transportMode.ordinal, transportEpoch))
        for (s in slots) {
            val msg = Packet(
                type = PacketType.SET_TRANSPORT,
                sessionId = sessionId,
                peerId = Protocol.SOURCE_PEER_ID,
                dstId = s.peerId,
                timestampUs = nowUs,
                payload = payload,
            ).encode()
            send(msg, s.address)
        }
    }

    /** 切入组播：探测成功，版本号递增并逐个单播 SET_TRANSPORT(MULTICAST)，1s 周期探测从下一个 tick 重新计时。 */
    private fun enterMulticast(nowUs: Long) {
        transportMode = TransportMode.MULTICAST
        probing = false
        transportEpoch++
        broadcastSetTransport(nowUs)
        lastProbeSentUs = Long.MIN_VALUE / 2
    }

    /** 探测超时：固定单播（本会话不再探测），版本号递增并逐个单播 SET_TRANSPORT(UNICAST)。 */
    private fun resolveUnicast(nowUs: Long) {
        probing = false
        transportResolvedUnicast = true
        transportEpoch++
        transportMode = TransportMode.UNICAST
        broadcastSetTransport(nowUs)
    }

    /** 组播异常回退单播：置 transportFallback，版本号递增并逐个单播 SET_TRANSPORT(UNICAST)，同一会话不再切回。 */
    private fun fallbackToUnicast(nowUs: Long) {
        if (transportMode != TransportMode.MULTICAST) return
        transportMode = TransportMode.UNICAST
        transportResolvedUnicast = true
        transportFallback = true
        probing = false
        transportEpoch++
        broadcastSetTransport(nowUs)
    }

    /**
     * 周期任务：移除超时接收端，并按活跃接收端的新鲜报告做会话级延迟决策（D 变化时逐个单播 SET_DELAY）；
     * 随后推进传输状态机（AUTO 探测/切换/回退与组播周期探测；强制模式不动作）。
     */
    @Synchronized
    fun onTick(nowUs: Long) {
        // 移除超时槽位（超过 PEER_TIMEOUT_US 未收到 PING/STATS）
        val it = slots.iterator()
        while (it.hasNext()) {
            val s = it.next()
            if (nowUs - s.lastSeenUs > PEER_TIMEOUT_US) {
                it.remove()
                expiredPeers++
            }
        }

        // 自适应延迟评估（每 EVAL_INTERVAL_US 一次）
        if (nowUs - lastEvalUs >= EVAL_INTERVAL_US) {
            lastEvalUs = nowUs
            val active = slots.toList()
            if (active.isEmpty()) {
                controller.update(nowUs, emptyList())
            } else {
                val currentDelay = controller.delayMs
                val fresh = active.filter { s ->
                    val r = s.report
                    r != null && r.receivedAtUs > lastDelayChangeUs
                }
                val freshReports = fresh.mapNotNull { it.report?.adaptive }
                val urgent = freshReports.any { r ->
                    r.lateFrames > 0 || r.underruns > 0 ||
                        r.lossFrames >= AdaptiveDelayController.LOSS_RISE_THRESHOLD_FRAMES ||
                        r.suggestedDelayMs > currentDelay
                }
                val toUse = when {
                    urgent -> freshReports
                    fresh.size == active.size && active.isNotEmpty() -> freshReports
                    else -> emptyList()
                }
                val decision = controller.update(nowUs, toUse)
                if (decision.changed) {
                    val payload = SetDelayPayload.encode(SetDelayPayload(decision.delayMs, decision.epoch))
                    for (s in active) {
                        val msg = Packet(
                            type = PacketType.SET_DELAY,
                            sessionId = sessionId,
                            peerId = Protocol.SOURCE_PEER_ID,
                            dstId = s.peerId,
                            timestampUs = nowUs,
                            payload = payload,
                        ).encode()
                        send(msg, s.address)
                    }
                    lastDelayChangeUs = nowUs
                    for (s in slots) s.report = null
                }
            }
        }

        // 传输模式状态机：仅 AUTO 在 onTick 中探测/切入组播；组播异常回退在 handleStats 中触发（AUTO 与手动组播均适用）
        if (policy == TransportPolicy.AUTO) {
            val active = slots.filter { nowUs - it.lastSeenUs <= PEER_TIMEOUT_US }
            if (probing) {
                if (active.isEmpty()) {
                    // 全部接收端已超时移除：放弃本轮探测但不固定单播（不置 transportResolvedUnicast、不递增 epoch、
                    // 不发 SET_TRANSPORT），保持 AUTO 以便后续新 HELLO 重新探测
                    probing = false
                    probeStartedUs = 0L
                    lastProbeSentUs = Long.MIN_VALUE / 2
                } else {
                    // 探测阶段：每 100ms 发一次 MCAST_PROBE；全部确认切组播，超时固定单播
                    if (nowUs - lastProbeSentUs >= PROBE_INTERVAL_US) sendProbe(nowUs)
                    if (active.all { it.mcastConfirmed }) {
                        enterMulticast(nowUs)
                    } else if (nowUs - probeStartedUs >= PROBE_TIMEOUT_US) {
                        resolveUnicast(nowUs)
                    }
                }
            } else if (transportMode == TransportMode.MULTICAST) {
                // 组播阶段：仅在存在活跃接收端时每 1s 周期探测；全部接收端移除后停止探测，新 HELLO 加入后恢复
                if (active.isNotEmpty() && nowUs - lastProbeSentUs >= MULTICAST_PROBE_INTERVAL_US) {
                    sendProbe(nowUs)
                }
            } else if (!transportResolvedUnicast && active.isNotEmpty()) {
                // 兜底：若因某种原因未在 HELLO 时启动探测，出现活跃接收端后开始探测并立即发首个探测包
                startProbing(nowUs)
                sendProbe(nowUs)
            }
        }
    }

    /** 返回当前活跃接收端地址列表，供源端 UDP 扇出逐个单播。 */
    @Synchronized
    fun activeTargets(): List<InetSocketAddress> {
        val now = clock()
        return slots.filter { now - it.lastSeenUs <= PEER_TIMEOUT_US }.map { it.address }
    }

    /** 构造音频包（dstId 为广播标记，由 UdpPort 按 activeTargets 逐目标单播扇出）。 */
    fun buildAudioPacket(seq: Long, captureTsUs: Long, flags: Int, payload: ByteArray): ByteArray =
        Packet(
            type = PacketType.AUDIO,
            flags = flags,
            sessionId = sessionId,
            peerId = Protocol.SOURCE_PEER_ID,
            dstId = Protocol.BROADCAST_ID,
            seq = seq,
            timestampUs = captureTsUs,
            payload = payload,
        ).encode()

    /** 当前会话级延迟 D（ms）。 */
    @Synchronized
    fun currentDelayMs(): Int = controller.delayMs

    /** 当前会话级延迟 D（us），供本机接管播放调度使用。 */
    @Synchronized
    fun currentDelayUs(): Long = controller.delayMs * 1000L

    /** 当前延迟版本号 epoch。 */
    @Synchronized
    fun currentEpoch(): Long = controller.epoch

    /** 当前实际生效的音频传输方式（跨线程可读，字段为 @Volatile）。 */
    fun transportMode(): TransportMode = transportMode

    /** 当前传输策略（构造后不可变）。 */
    fun transportPolicy(): TransportPolicy = policy

    /** 是否因组播异常回退为单播（AUTO 与手动组播下连续零接收或持续丢包时置 true）。 */
    fun transportFallback(): Boolean = transportFallback

    /** 会话派生的组播组地址（IPv4 主机序 int，如 239.255.1.100 = 0xEFFF0164）。 */
    fun multicastGroupId(): Int = multicastGroup

    /** 组播端口（固定为 [Protocol.AUDIO_PORT] = 57421）。 */
    fun multicastPort(): Int = multicastPort

    /** 会话组播目标套接字地址（由会话 ID 派生的 239.255.X.Y + 固定端口，直接按字节构造，避免 DNS 解析）。 */
    fun multicastSocketAddress(): InetSocketAddress {
        val g = multicastGroup
        val bytes = byteArrayOf(
            ((g ushr 24) and 0xFF).toByte(),
            ((g ushr 16) and 0xFF).toByte(),
            ((g ushr 8) and 0xFF).toByte(),
            (g and 0xFF).toByte(),
        )
        return InetSocketAddress(InetAddress.getByAddress(bytes), multicastPort)
    }

    /** 生成当前状态快照（只包含未超时的活跃接收端）。 */
    @Synchronized
    fun snapshot(): Snapshot {
        val now = clock()
        val active = slots.filter { now - it.lastSeenUs <= PEER_TIMEOUT_US }
        return Snapshot(
            receiverCount = active.size,
            delayMs = controller.delayMs,
            epoch = controller.epoch,
            peers = active.sortedBy { it.peerId }.map {
                PeerInfo(
                    peerId = it.peerId,
                    deviceIdHex = it.deviceIdHex,
                    address = it.address,
                    lastSeenUs = it.lastSeenUs,
                    preferredDelayMs = it.preferredDelayMs,
                    rttMs = it.rttMs,
                    lossFrames = it.lossFrames,
                    lateFrames = it.lateFrames,
                    bufferedFrames = it.bufferedFrames,
                    multicastRxFrames = it.multicastRxFrames,
                    mcastConfirmed = it.mcastConfirmed,
                )
            },
            rejectedPackets = rejectedPackets,
            expiredPeers = expiredPeers,
            audioFormat = if (quality.isPcm) HelloAckPayload.FORMAT_PCM else HelloAckPayload.FORMAT_OPUS,
            frameDurationMs = quality.frameDurationMs,
            bitrateKbps = quality.bitrateKbps,
            transportPolicy = policy,
            transportMode = transportMode,
            transportFallback = transportFallback,
            multicastGroup = multicastGroup,
            multicastPort = multicastPort,
            transportEpoch = transportEpoch,
        )
    }

    /** 仅比较 IP 地址（忽略端口），兼容中继/多网卡场景。 */
    private fun sameAddress(slotAddr: InetSocketAddress, from: InetSocketAddress): Boolean {
        val a = slotAddr.address ?: return false
        val b = from.address ?: return false
        return a.address.contentEquals(b.address)
    }

    /** 在 1..65534 协议空间内分配空闲 peerId；全部占用时返回 null（新 HELLO 被拒）。 */
    private fun allocatePeerId(): Int? {
        var tries = 0
        while (tries < Protocol.MAX_PEER_ID) {
            val candidate = nextPeerId
            nextPeerId = if (candidate >= Protocol.MAX_PEER_ID) 1 else candidate + 1
            tries++
            if (slots.none { it.peerId == candidate }) return candidate
        }
        return null
    }

    companion object {
        /** 超过该时间未收到 PING/STATS 即判定接收端离线并移除。 */
        const val PEER_TIMEOUT_US = 3_500_000L

        /** 自适应延迟评估周期。 */
        const val EVAL_INTERVAL_US = 1_000_000L

        /** 组播组基址 239.255.0.0（0xEFFF0000；按 Int 有符号表示即 -0x10010000）。 */
        const val MCAST_GROUP_BASE: Int = -0x10010000

        /** AUTO 首次组播探测间隔（100ms）。 */
        const val PROBE_INTERVAL_US = 100_000L

        /** AUTO 首次组播探测总超时（800ms）；超时后固定单播，本会话不再探测。 */
        const val PROBE_TIMEOUT_US = 800_000L

        /** 组播模式下的周期探测间隔（1s）。 */
        const val MULTICAST_PROBE_INTERVAL_US = 1_000_000L

        /** 组播模式下新加入接收端的宽限期（1.5s）；宽限期内 multicastRxFrames==0 不计入失败窗口。 */
        const val MCAST_GRACE_US = 1_500_000L

        /** 组播持续丢包回退阈值：单 STATS 窗口丢帧达到 3 帧视为明显丢包（与延迟抬升阈值一致）。 */
        const val MCAST_LOSS_FALLBACK_FRAMES = 3

        /** 组播异常回退所需的连续窗口数（零接收与持续丢包均按此计数）。 */
        const val MCAST_FALLBACK_WINDOWS = 2

        private val rng = SecureRandom()

        /**
         * 按会话 ID 派生组播组地址 239.255.X.Y（IPv4 主机序 int）：
         * X = 1 + (((sessionId ushr 8) and 0xFF) % 254)，Y = 1 + ((sessionId and 0xFF) % 254)；
         * 主机位始终落在 1..254，避开 0/255 保留值，且不同会话高概率分散到不同组。
         */
        fun multicastGroupForSession(sessionId: Long): Int {
            val x = 1 + (((sessionId ushr 8) and 0xFFL).toInt() % 254)
            val y = 1 + ((sessionId and 0xFFL).toInt() % 254)
            return MCAST_GROUP_BASE or (x shl 8) or y
        }

        /** 生成非 0 的随机会话 ID。 */
        fun newSessionId(): Long {
            while (true) {
                val v = rng.nextLong()
                if (v != 0L) return v
            }
        }

        private fun hex(bytes: ByteArray): String {
            val sb = StringBuilder(bytes.size * 2)
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                sb.append(HEX_CHARS[v ushr 4])
                sb.append(HEX_CHARS[v and 0x0F])
            }
            return sb.toString()
        }

        private const val HEX_CHARS = "0123456789abcdef"
    }
}
