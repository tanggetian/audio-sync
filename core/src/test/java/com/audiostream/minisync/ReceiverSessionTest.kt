package com.audiostream.minisync

import com.audiostream.minisync.core.HelloAckPayload
import com.audiostream.minisync.core.McastAckPayload
import com.audiostream.minisync.core.McastProbePayload
import com.audiostream.minisync.core.Packet
import com.audiostream.minisync.core.PacketType
import com.audiostream.minisync.core.Protocol
import com.audiostream.minisync.core.PongPayload
import com.audiostream.minisync.core.ReceiverSession
import com.audiostream.minisync.core.SetDelayPayload
import com.audiostream.minisync.core.SetTransportPayload
import com.audiostream.minisync.core.StatsPayload
import com.audiostream.minisync.core.TransportMode
import com.audiostream.minisync.core.TransportPolicy
import com.audiostream.minisync.sync.JitterBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress

/** 接收端会话测试：握手、时钟超时重连、3000ms 延迟钳位、播放计数、协议 v2 帧时长/组播控制与 STATS v2。 */
class ReceiverSessionTest {

    private class Rig(
        /**
         * 是否把本机实测输出延迟计入 STATS 建议延迟下限。
         * 默认关闭（与主端既有行为一致）；旧机兼容场景（Android 5.1）需要开启。
         */
        private val reportSinkLatencyInStats: Boolean = false,
    ) {
        companion object {
            /** 测试用组播组地址（239.255.1.100，IPv4 主机序 int）。 */
            val GROUP = 0xEFFF0164.toInt()
        }

        var now = 1_000_000_000L
        val sent = ArrayList<Packet>()

        /** 组播控制回调记录：(join, group to port)。 */
        val joinCalls = ArrayList<Pair<Boolean, Pair<Int, Int>>>()

        /** 注入抖动缓冲以校验按帧时长下发的容量/跳变上限。 */
        val jitter = JitterBuffer()

        val session = ReceiverSession(
            deviceId = ByteArray(16) { it.toByte() },
            sourceAddr = InetSocketAddress("127.0.0.1", 57421),
            localPort = 57421,
            send = { data, _ -> Packet.decode(data, 0, data.size)?.let { sent.add(it) } },
            clock = { now },
            jitter = jitter,
            onMulticastControl = { join, g, p -> joinCalls.add(join to (g to p)) },
            reportSinkLatencyInStats = reportSinkLatencyInStats,
        )

        private fun sourceAddr() = InetSocketAddress("127.0.0.1", 57421)

        /** 投递原始包字节（模拟 UDP 收到来自源端 IP 的包）。 */
        fun deliver(bytes: ByteArray) {
            session.onPacket(bytes, bytes.size, sourceAddr())
        }

        /** 投递一个构造好的包。 */
        fun deliver(pkt: Packet) = deliver(pkt.encode())

        fun connect(
            sessionId: Long = 42L,
            peerId: Int = 1,
            audioFormat: Int = HelloAckPayload.FORMAT_OPUS,
            frameMs: Int = 20,
            bitrateKbps: Int = 256,
            policy: TransportPolicy = TransportPolicy.AUTO,
            mode: TransportMode = TransportMode.UNICAST,
            group: Int = GROUP,
            port: Int = Protocol.AUDIO_PORT,
        ) {
            session.start(now)
            val ack = Packet(
                type = PacketType.HELLO_ACK,
                sessionId = sessionId,
                peerId = Protocol.SOURCE_PEER_ID,
                dstId = peerId,
                timestampUs = now,
                payload = HelloAckPayload.encode(
                    HelloAckPayload(
                        peerId, 160, 1L,
                        audioFormat, frameMs, bitrateKbps,
                        policy.ordinal, mode.ordinal, group, port,
                    ),
                ),
            ).encode()
            deliver(ack)
        }

        /** 建立 PCM 5ms 无损会话（AUTO 策略、初始单播）。 */
        fun connectPcmLossless() {
            connect(
                audioFormat = HelloAckPayload.FORMAT_PCM,
                frameMs = 5,
                bitrateKbps = 1536,
                policy = TransportPolicy.AUTO,
                mode = TransportMode.UNICAST,
                group = GROUP,
                port = Protocol.AUDIO_PORT,
            )
        }

        fun pingCount(): Int = sent.count { it.type == PacketType.PING }

        /** 回显最近一个 PING 的 PONG（对称 RTT=8ms，offset=0），并推进本地时钟到 t4。 */
        fun sendPong() {
            val ping = sent.last { it.type == PacketType.PING }
            val t1 = ping.timestampUs
            val t2 = t1 + 4_000L
            val t3 = t2 + 1_000L
            val t4 = t3 + 4_000L
            now = t4
            val pong = Packet(
                type = PacketType.PONG,
                sessionId = 42L,
                peerId = Protocol.SOURCE_PEER_ID,
                dstId = 1,
                timestampUs = t3,
                payload = PongPayload.encode(PongPayload(t1, t2, t3, 160, 1L)),
            ).encode()
            deliver(pong)
        }

        /** 用当前最新 PING 立即回显 PONG（保持控制面存活并推进时钟同步），不修改 now。 */
        fun replyLatestPingAtNow() {
            val ping = sent.last { it.type == PacketType.PING }
            val t1 = ping.timestampUs
            val pong = Packet(
                type = PacketType.PONG,
                sessionId = 42L,
                peerId = Protocol.SOURCE_PEER_ID,
                dstId = 1,
                timestampUs = now,
                payload = PongPayload.encode(PongPayload(t1, t1, now, 160, 1L)),
            ).encode()
            deliver(pong)
        }

        fun sendSetDelay(delayMs: Int, epoch: Long, dstId: Int = 1) {
            val pkt = Packet(
                type = PacketType.SET_DELAY,
                sessionId = 42L,
                peerId = Protocol.SOURCE_PEER_ID,
                dstId = dstId,
                timestampUs = now,
                payload = SetDelayPayload.encode(SetDelayPayload(delayMs, epoch)),
            ).encode()
            deliver(pkt)
        }

        fun sendAudio(
            seq: Long,
            captureTsUs: Long,
            flags: Int = 0,
            dstId: Int = Protocol.BROADCAST_ID,
        ) {
            val pkt = Packet(
                type = PacketType.AUDIO,
                flags = flags,
                sessionId = 42L,
                peerId = Protocol.SOURCE_PEER_ID,
                dstId = dstId,
                seq = seq,
                timestampUs = captureTsUs,
                payload = ByteArray(8) { 1 },
            ).encode()
            deliver(pkt)
        }

        fun sendSetTransport(
            mode: TransportMode,
            epoch: Long,
            dstId: Int = 1,
            sessionId: Long = 42L,
        ) {
            deliver(
                Packet(
                    type = PacketType.SET_TRANSPORT,
                    sessionId = sessionId,
                    peerId = Protocol.SOURCE_PEER_ID,
                    dstId = dstId,
                    timestampUs = now,
                    payload = SetTransportPayload.encode(SetTransportPayload(mode.ordinal, epoch)),
                ),
            )
        }

        fun sendProbe(probeSeq: Long, sessionId: Long = 42L) {
            deliver(
                Packet(
                    type = PacketType.MCAST_PROBE,
                    sessionId = sessionId,
                    peerId = Protocol.SOURCE_PEER_ID,
                    dstId = Protocol.BROADCAST_ID,
                    seq = probeSeq,
                    timestampUs = now,
                    payload = McastProbePayload.encode(McastProbePayload(probeSeq)),
                ),
            )
        }

        /** 推进 1 秒触发一次 STATS 上报，解码并返回最近一条 STATS 负载。 */
        fun tickAndGetStats(): StatsPayload {
            now += 1_000_000L
            session.onTick(now)
            val statsPkt = sent.last { it.type == PacketType.STATS }
            return requireNotNull(StatsPayload.decode(statsPkt.payload, statsPkt.payload.size))
        }
    }

    @Test
    fun helloAckSendsImmediatePing_andSecondPingQuicklyWhileClockNotReady() {
        val rig = Rig()
        rig.connect()
        assertEquals(1, rig.pingCount())
        rig.now += 60_000L
        rig.session.onTick(rig.now)
        assertEquals("时钟未就绪应在 50ms 内补发 PING 以缩短启动窗口", 2, rig.pingCount())
    }

    @Test
    fun connectedButClockNeverReady_entersReconnectAfterTimeout() {
        val rig = Rig()
        rig.connect()
        var seq = 0L
        // 每 500ms 送入一帧 AUDIO 保持源端存活，但不回 PONG，时钟始终未就绪
        repeat(11) {
            rig.now += 500_000L
            rig.sendAudio(seq++, rig.now)
            rig.session.onTick(rig.now)
        }
        val snap = rig.session.snapshot()
        assertFalse(snap.clockReady)
        assertEquals(ReceiverSession.State.RECONNECTING, snap.state)
        assertEquals(1, snap.reconnectCount)
    }

    @Test
    fun multicast_noAudio_doesNotReconnectOnAudioTimeout() {
        // AUTO 与手动组播都应由源端按 STATS multicastRxFrames/丢包判定并回退单播；
        // 接收端若按 2.5s 音频超时重连，会反复重置源端宽限期/零窗口计数，导致回退永远无法触发。
        for (policy in listOf(TransportPolicy.AUTO, TransportPolicy.MULTICAST)) {
            val rig = Rig()
            rig.connect(policy = policy, mode = TransportMode.MULTICAST)
            // 4 秒内仅维持控制面（每秒回一次 PONG），不投递任何 AUDIO 帧。
            repeat(40) { i ->
                rig.now += 100_000L
                rig.session.onTick(rig.now)
                if (i % 10 == 9) rig.replyLatestPingAtNow()
            }
            val snap = rig.session.snapshot()
            assertEquals("policy=$policy 应保持已连接", ReceiverSession.State.CONNECTED, snap.state)
            assertEquals("policy=$policy 不应因缺音频重连", 0, snap.reconnectCount)
            assertEquals(TransportMode.MULTICAST, snap.transportMode)
        }
    }

    @Test
    fun unicast_noAudio_stillReconnectsAfterAudioTimeout() {
        val rig = Rig()
        rig.connect(policy = TransportPolicy.AUTO, mode = TransportMode.UNICAST)
        repeat(30) { i ->
            rig.now += 100_000L
            rig.session.onTick(rig.now)
            if (i % 10 == 9) rig.replyLatestPingAtNow()
        }
        val snap = rig.session.snapshot()
        assertEquals(ReceiverSession.State.RECONNECTING, snap.state)
        assertTrue(snap.reconnectCount >= 1)
    }

    @Test
    fun playbackCounters_updatePlayedLateOverflow() {
        val rig = Rig()
        rig.connect()
        assertEquals(0L, rig.session.snapshot().playedFrames)
        rig.session.noteFramePlayed()
        rig.session.noteFramePlayed(3)
        assertEquals(4L, rig.session.snapshot().playedFrames)
        rig.session.notePlaybackLateDrop()
        rig.session.notePlaybackOverflowDrop(2)
        val snap = rig.session.snapshot()
        assertEquals(3L, snap.lateFrames)
        assertEquals(0L, snap.lossFrames)
    }

    @Test
    fun setDelay_acceptsUpTo3000msAndClampsBeyond() {
        val rig = Rig()
        rig.connect()
        rig.sendSetDelay(3000, 2L)
        assertEquals(3000, rig.session.snapshot().delayMs)
        assertEquals(3_000_000L, rig.session.delayUs())
        // 超过 3000ms 的协议值被钳位到 3000；旧 epoch 被忽略
        rig.sendSetDelay(5000, 3L)
        assertEquals(3000, rig.session.snapshot().delayMs)
        assertEquals(3L, rig.session.snapshot().delayEpoch)
        rig.sendSetDelay(200, 2L)
        assertEquals(3000, rig.session.snapshot().delayMs)
    }

    @Test
    fun consumeFastAlign_waitsUntilClockReady() {
        val rig = Rig()
        rig.connect()
        assertFalse("时钟未就绪时不应消费 fastAlign", rig.session.consumeFastAlign())
        rig.sendPong()
        rig.now += 60_000L
        rig.session.onTick(rig.now)
        rig.sendPong()
        assertTrue(rig.session.snapshot().clockReady)
        assertTrue("时钟就绪后应消费一次 fastAlign", rig.session.consumeFastAlign())
        assertFalse(rig.session.consumeFastAlign())
    }

    @Test
    fun fastAlignDiscardExpired_doesNotCountAsLateFrames() {
        val rig = Rig()
        rig.connect()
        rig.sendPong()
        rig.now += 60_000L
        rig.session.onTick(rig.now)
        rig.sendPong()
        assertTrue(rig.session.snapshot().clockReady)
        // 送入一帧相对当前延迟 D 已过期的帧，再快速对齐丢弃
        rig.sendAudio(0L, rig.now - 1_000_000L)
        val dropped = rig.session.discardExpired(rig.now)
        assertEquals(1, dropped)
        val snap = rig.session.snapshot()
        assertEquals(0L, snap.lateFrames)
        assertEquals(0, snap.bufferedFrames)
    }

    @Test
    fun helloAckV2_pcm5ms_setsFrameDurationAndJitterCapacity() {
        val rig = Rig()
        rig.connectPcmLossless()
        assertEquals(5, rig.session.frameDurationMs())
        assertEquals(5_000L, rig.session.frameDurationUs())
        val snap = rig.session.snapshot()
        assertEquals(5, snap.frameDurationMs)
        assertEquals(1536, snap.bitrateKbps)
        assertTrue(snap.isPcm)
        assertEquals(TransportPolicy.AUTO, snap.transportPolicy)
        assertEquals(TransportMode.UNICAST, snap.transportMode)
        assertEquals(Rig.GROUP, snap.multicastGroup)
        assertEquals(Protocol.AUDIO_PORT, snap.multicastPort)
        assertEquals(0L, snap.transportEpoch)
        assertEquals("PCM", rig.session.codecName())
        // 5ms 档：容量 800 帧（4000ms / 5ms），序号跳变上限 2000（10s / 5ms）
        assertEquals(800, rig.jitter.maxFrames)
        assertEquals(2000L, rig.jitter.maxSeqJump)
        // ACK policy=AUTO -> 加入组播组
        assertEquals(1, rig.joinCalls.size)
        assertEquals(true, rig.joinCalls[0].first)
        assertEquals(Rig.GROUP to Protocol.AUDIO_PORT, rig.joinCalls[0].second)
    }

    @Test
    fun helloAckV2_20msOpus_configuresDefaultJitterCapacity() {
        val rig = Rig()
        rig.connect()
        assertEquals(20, rig.session.frameDurationMs())
        assertEquals(20_000L, rig.session.frameDurationUs())
        val snap = rig.session.snapshot()
        assertEquals(20, snap.frameDurationMs)
        assertEquals(256, snap.bitrateKbps)
        assertFalse(snap.isPcm)
        assertEquals("Opus", rig.session.codecName())
        // 20ms 档：容量取 220 帧下限，序号跳变上限 500
        assertEquals(220, rig.jitter.maxFrames)
        assertEquals(500L, rig.jitter.maxSeqJump)
    }

    @Test
    fun multicastProbe_repliesAckOncePerProbeSeq_andSetTransportUpdatesMode() {
        val rig = Rig()
        rig.connectPcmLossless()
        // 加入组播回调：ACK policy=AUTO -> join=true
        assertEquals(1, rig.joinCalls.size)
        assertEquals(true, rig.joinCalls[0].first)
        rig.sent.clear()
        val probe = Packet(
            type = PacketType.MCAST_PROBE, sessionId = 42L, peerId = Protocol.SOURCE_PEER_ID,
            dstId = Protocol.BROADCAST_ID, seq = 7L, timestampUs = rig.now,
            payload = McastProbePayload.encode(McastProbePayload(7L)),
        ).encode()
        rig.deliver(probe)
        rig.deliver(probe) // 同 probeSeq 不重复
        val acks = rig.sent.count { it.type == PacketType.MCAST_ACK }
        assertEquals(1, acks)
        // 应答必须单播回源端并回显同一 probeSeq，peerId 为本机
        val ackPkt = rig.sent.single { it.type == PacketType.MCAST_ACK }
        assertEquals(1, ackPkt.peerId)
        assertEquals(Protocol.SOURCE_PEER_ID, ackPkt.dstId)
        assertEquals(7L, ackPkt.seq)
        assertEquals(7L, McastAckPayload.decode(ackPkt.payload, ackPkt.payload.size)?.probeSeq)
        rig.sent.clear()
        val setMc = Packet(
            type = PacketType.SET_TRANSPORT, sessionId = 42L, peerId = Protocol.SOURCE_PEER_ID,
            dstId = 1, timestampUs = rig.now,
            payload = SetTransportPayload.encode(SetTransportPayload(TransportMode.MULTICAST.ordinal, 1L)),
        ).encode()
        rig.deliver(setMc)
        assertEquals(TransportMode.MULTICAST, rig.session.transportMode())
        assertEquals(TransportMode.MULTICAST, rig.session.snapshot().transportMode)
        assertEquals(1L, rig.session.snapshot().transportEpoch)
        // 切入组播后 join=true 且携带协商的组播地址
        assertEquals(true to (Rig.GROUP to Protocol.AUDIO_PORT), rig.joinCalls.last())
        // 旧 epoch 忽略
        val old = Packet(
            type = PacketType.SET_TRANSPORT, sessionId = 42L, peerId = Protocol.SOURCE_PEER_ID,
            dstId = 1, timestampUs = rig.now,
            payload = SetTransportPayload.encode(SetTransportPayload(TransportMode.UNICAST.ordinal, 0L)),
        ).encode()
        rig.deliver(old)
        assertEquals(TransportMode.MULTICAST, rig.session.transportMode())
        assertEquals(1L, rig.session.snapshot().transportEpoch)
        // 新 epoch 回退单播 -> join=false
        val back = Packet(
            type = PacketType.SET_TRANSPORT, sessionId = 42L, peerId = Protocol.SOURCE_PEER_ID,
            dstId = 1, timestampUs = rig.now,
            payload = SetTransportPayload.encode(SetTransportPayload(TransportMode.UNICAST.ordinal, 2L)),
        ).encode()
        rig.deliver(back)
        assertEquals(TransportMode.UNICAST, rig.session.transportMode())
        assertEquals(false, rig.joinCalls.last().first)
        assertEquals(2L, rig.session.snapshot().transportEpoch)
    }

    @Test
    fun helloAckV2_clampsUnknownFormatAndFrameDuration() {
        // 非 5ms 的帧时长一律归一为 20ms；未知 audioFormat 按 Opus 处理
        val rig = Rig()
        rig.connect(
            audioFormat = 99,
            frameMs = 7,
            bitrateKbps = 0,
            policy = TransportPolicy.UNICAST,
            mode = TransportMode.UNICAST,
            group = 0,
            port = 0,
        )
        assertEquals(20, rig.session.frameDurationMs())
        assertEquals(20_000L, rig.session.frameDurationUs())
        val snap = rig.session.snapshot()
        assertEquals(20, snap.frameDurationMs)
        assertEquals(0, snap.bitrateKbps)
        assertFalse(snap.isPcm)
        assertEquals("Opus", rig.session.codecName())
        assertEquals(220, rig.jitter.maxFrames)
        assertEquals(500L, rig.jitter.maxSeqJump)

        // 0ms 同样归一为 20ms；FORMAT_PCM 置 isPcm 并选择 PCM 编解码名
        val rig2 = Rig()
        rig2.connect(audioFormat = HelloAckPayload.FORMAT_PCM, frameMs = 0, bitrateKbps = 1536)
        assertEquals(20, rig2.session.frameDurationMs())
        assertTrue(rig2.session.snapshot().isPcm)
        assertEquals("PCM", rig2.session.codecName())
    }

    @Test
    fun helloAckV2_policyAndMode_selectInitialTransportAndJoinCallback() {
        // 强制单播：不加入组播组，回调 (false, 0, 0)
        val unicast = Rig()
        unicast.connect(policy = TransportPolicy.UNICAST, mode = TransportMode.UNICAST, group = 0, port = 0)
        assertEquals(listOf(false to (0 to 0)), unicast.joinCalls)
        assertEquals(TransportPolicy.UNICAST, unicast.session.snapshot().transportPolicy)
        assertEquals(TransportMode.UNICAST, unicast.session.transportMode())

        // 强制组播：ACK 即切入组播并加入组播组
        val mcast = Rig()
        mcast.connect(
            policy = TransportPolicy.MULTICAST,
            mode = TransportMode.MULTICAST,
            group = Rig.GROUP,
            port = Protocol.AUDIO_PORT,
        )
        assertEquals(listOf(true to (Rig.GROUP to Protocol.AUDIO_PORT)), mcast.joinCalls)
        val snap = mcast.session.snapshot()
        assertEquals(TransportPolicy.MULTICAST, snap.transportPolicy)
        assertEquals(TransportMode.MULTICAST, snap.transportMode)
        assertEquals(TransportMode.MULTICAST, mcast.session.transportMode())
    }

    @Test
    fun joinCallbacks_ackAutoJoin_thenSetTransportTogglesJoin() {
        val rig = Rig()
        rig.connectPcmLossless()
        assertEquals(listOf(true to (Rig.GROUP to Protocol.AUDIO_PORT)), rig.joinCalls)

        // 升级组播（epoch=1）：保持加入
        rig.sendSetTransport(TransportMode.MULTICAST, 1L)
        assertEquals(true to (Rig.GROUP to Protocol.AUDIO_PORT), rig.joinCalls.last())
        assertEquals(2, rig.joinCalls.size)
        // 同模式新 epoch（epoch=2）：再次回调 join=true（UdpPort.joinMulticast 幂等）
        rig.sendSetTransport(TransportMode.MULTICAST, 2L)
        assertEquals(true to (Rig.GROUP to Protocol.AUDIO_PORT), rig.joinCalls.last())
        assertEquals(3, rig.joinCalls.size)
        assertEquals(2L, rig.session.snapshot().transportEpoch)
        // 回退单播（epoch=3）：离开组播组
        rig.sendSetTransport(TransportMode.UNICAST, 3L)
        assertEquals(false to (Rig.GROUP to Protocol.AUDIO_PORT), rig.joinCalls.last())
        assertEquals(4, rig.joinCalls.size)
        assertEquals(TransportMode.UNICAST, rig.session.transportMode())
        assertEquals(3L, rig.session.snapshot().transportEpoch)
    }

    @Test
    fun setTransportAndProbe_rejectWrongDstWrongSessionAndMalformedPayload() {
        val rig = Rig()
        rig.connectPcmLossless()
        val joinsAfterConnect = rig.joinCalls.size
        rig.sent.clear()

        // 错误 dstId 的 SET_TRANSPORT：忽略（不切换、不触发回调）
        rig.sendSetTransport(TransportMode.MULTICAST, 1L, dstId = 2)
        assertEquals(TransportMode.UNICAST, rig.session.transportMode())
        assertEquals(0L, rig.session.snapshot().transportEpoch)
        assertEquals(joinsAfterConnect, rig.joinCalls.size)

        // 错误 sessionId 的 SET_TRANSPORT：被入口预校验丢弃
        rig.sendSetTransport(TransportMode.MULTICAST, 1L, dstId = 1, sessionId = 43L)
        assertEquals(TransportMode.UNICAST, rig.session.transportMode())
        assertEquals(joinsAfterConnect, rig.joinCalls.size)

        // 负载长度非法（应为 5B）：丢弃
        rig.deliver(
            Packet(
                type = PacketType.SET_TRANSPORT, sessionId = 42L, peerId = Protocol.SOURCE_PEER_ID,
                dstId = 1, timestampUs = rig.now, payload = ByteArray(3),
            ),
        )
        assertEquals(TransportMode.UNICAST, rig.session.transportMode())
        assertEquals(joinsAfterConnect, rig.joinCalls.size)

        // 正确 SET_TRANSPORT 生效（证明前述包均未被接受）
        rig.sendSetTransport(TransportMode.MULTICAST, 1L, dstId = 1)
        assertEquals(TransportMode.MULTICAST, rig.session.transportMode())
        assertEquals(1L, rig.session.snapshot().transportEpoch)

        // 错误 sessionId 的 MCAST_PROBE：不应答，也不占用 probeSeq 去重状态
        rig.sendProbe(7L, sessionId = 43L)
        assertTrue(rig.sent.none { it.type == PacketType.MCAST_ACK })
        // 正确会话的同 probeSeq 探测：应答一次，重复包不再应答
        rig.sendProbe(7L)
        rig.sendProbe(7L)
        assertEquals(1, rig.sent.count { it.type == PacketType.MCAST_ACK })
        // 负载非法（应为 4B）的探测：丢弃且不应答
        rig.sent.clear()
        rig.deliver(
            Packet(
                type = PacketType.MCAST_PROBE, sessionId = 42L, peerId = Protocol.SOURCE_PEER_ID,
                dstId = Protocol.BROADCAST_ID, seq = 8L, timestampUs = rig.now, payload = ByteArray(2),
            ),
        )
        assertTrue(rig.sent.none { it.type == PacketType.MCAST_ACK })
        // 新 probeSeq 再次应答
        rig.sendProbe(8L)
        assertEquals(1, rig.sent.count { it.type == PacketType.MCAST_ACK })
    }

    @Test
    fun multicastAudio_countsOnlyAcceptedFrames_andFlagsUpdateCodec() {
        val rig = Rig()
        rig.connectPcmLossless()
        // 初始单播阶段：flags 仅更新 codec 标记，不计组播帧
        rig.sendAudio(0L, rig.now, flags = Protocol.FLAG_PCM)
        assertTrue(rig.session.snapshot().isPcm)
        assertFalse(rig.session.snapshot().isAdpcm)
        assertEquals("PCM", rig.session.codecName())

        // 切入组播
        rig.sendSetTransport(TransportMode.MULTICAST, 1L)

        // 接受：seq=1（PCM）
        rig.sendAudio(1L, rig.now, flags = Protocol.FLAG_PCM)
        // 重复序号：抖动缓冲拒绝，不计组播帧
        rig.sendAudio(1L, rig.now, flags = Protocol.FLAG_PCM)
        // 跳变超限（5ms 档上限 2000）：非法序号拒绝，不计组播帧
        rig.sendAudio(5000L, rig.now, flags = Protocol.FLAG_PCM)
        // 接受：seq=2（ADPCM）-> codec 切换为 ADPCM
        rig.sendAudio(2L, rig.now, flags = Protocol.FLAG_ADPCM)
        assertFalse(rig.session.snapshot().isPcm)
        assertTrue(rig.session.snapshot().isAdpcm)
        assertEquals("ADPCM", rig.session.codecName())
        // 接受：seq=3（无标志）-> codec 回落 Opus
        rig.sendAudio(3L, rig.now, flags = 0)
        assertFalse(rig.session.snapshot().isPcm)
        assertFalse(rig.session.snapshot().isAdpcm)
        assertEquals("Opus", rig.session.codecName())
        assertEquals(4L, rig.session.snapshot().receivedFrames)

        // 1s 后 STATS：仅组播模式下被接受的 3 帧计入 multicastRxFrames（单播 seq=0 不计）
        val stats = rig.tickAndGetStats()
        assertEquals(3, stats.multicastRxFrames)

        // 下一窗口无组播帧：窗口增量回归 0
        val nextStats = rig.tickAndGetStats()
        assertEquals(0, nextStats.multicastRxFrames)
    }

    @Test
    fun statsV2_carriesRttMs() {
        val rig = Rig()
        rig.connect()
        // 去程 4ms + 源端处理 1ms + 回程 4ms：RTT = (4+1+4) - 1 = 8ms
        rig.sendPong()
        val stats = rig.tickAndGetStats()
        assertEquals(8, stats.rttMs)
        assertEquals(0, stats.multicastRxFrames)
        // 其余既有字段编码顺序未错位：无传输样本时建议延迟取 150ms 下限
        assertEquals(0, stats.maxTransitMs)
        assertEquals(0, stats.jitterMs)
        assertEquals(0, stats.lateFrames)
        assertEquals(0, stats.lossFrames)
        assertEquals(0, stats.underruns)
        assertEquals(0, stats.bufferedFrames)
        assertEquals(150, stats.suggestedDelayMs)
    }

    @Test
    fun reconnectAndStop_leaveMulticastAndResetTransportState() {
        val rig = Rig()
        rig.connectPcmLossless()
        rig.sendProbe(7L)
        assertEquals(1, rig.sent.count { it.type == PacketType.MCAST_ACK })
        rig.sendSetTransport(TransportMode.MULTICAST, 3L)
        assertEquals(TransportMode.MULTICAST, rig.session.transportMode())
        assertEquals(3L, rig.session.snapshot().transportEpoch)
        assertEquals(true to (Rig.GROUP to Protocol.AUDIO_PORT), rig.joinCalls.last())

        // 超过 2.5s 无源包 -> 进入重连：离开组播组并复位传输/协商字段
        rig.now += 2_600_000L
        rig.session.onTick(rig.now)
        val snap = rig.session.snapshot()
        assertEquals(ReceiverSession.State.RECONNECTING, snap.state)
        assertEquals(false to (0 to 0), rig.joinCalls.last())
        assertEquals(TransportMode.UNICAST, snap.transportMode)
        assertEquals(TransportMode.UNICAST, rig.session.transportMode())
        assertEquals(0L, snap.transportEpoch)
        assertEquals(0, snap.multicastGroup)
        assertEquals(0, snap.multicastPort)
        assertEquals(20, snap.frameDurationMs)
        assertEquals(256, snap.bitrateKbps)
        assertFalse(snap.isPcm)
        assertEquals(TransportPolicy.AUTO, snap.transportPolicy)

        // 重连后新会话 ACK 重新协商并再次加入组播组；probeSeq 去重状态已复位
        rig.sent.clear()
        val ack = Packet(
            type = PacketType.HELLO_ACK, sessionId = 43L, peerId = Protocol.SOURCE_PEER_ID,
            dstId = 1, timestampUs = rig.now,
            payload = HelloAckPayload.encode(
                HelloAckPayload(
                    1, 160, 1L, HelloAckPayload.FORMAT_PCM, 5, 1536,
                    TransportPolicy.AUTO.ordinal, TransportMode.UNICAST.ordinal,
                    Rig.GROUP, Protocol.AUDIO_PORT,
                ),
            ),
        ).encode()
        rig.deliver(ack)
        assertEquals(ReceiverSession.State.CONNECTED, rig.session.snapshot().state)
        assertEquals(true to (Rig.GROUP to Protocol.AUDIO_PORT), rig.joinCalls.last())
        assertEquals(5, rig.session.frameDurationMs())
        rig.sendProbe(7L, sessionId = 43L)
        assertEquals(
            "重连后 lastProbeSeqAcked 应复位，同 probeSeq 需重新应答",
            1,
            rig.sent.count { it.type == PacketType.MCAST_ACK },
        )

        // stop：离开组播组并复位全部 v2 字段
        val beforeStop = rig.joinCalls.size
        rig.session.stop()
        assertEquals(beforeStop + 1, rig.joinCalls.size)
        assertEquals(false to (0 to 0), rig.joinCalls.last())
        val stopped = rig.session.snapshot()
        assertEquals(TransportMode.UNICAST, stopped.transportMode)
        assertEquals(0L, stopped.transportEpoch)
        assertEquals(0, stopped.multicastGroup)
        assertEquals(0, stopped.multicastPort)
        assertEquals(20, stopped.frameDurationMs)
        assertEquals(256, stopped.bitrateKbps)
        assertFalse(stopped.isPcm)
        assertEquals("Opus", rig.session.codecName())
    }

    @Test
    fun statsSuggestedDelay_includesMeasuredOutputLatency() {
        // 旧机（Android 5.1）打开开关后，STATS 的建议延迟必须包含实测输出延迟
        val rig = Rig(reportSinkLatencyInStats = true)
        rig.connect()
        rig.sendPong()
        rig.now += 60_000L
        rig.session.onTick(rig.now)
        rig.sendPong()
        assertTrue("时钟应已同步就绪", rig.session.snapshot().clockReady)
        // 模拟实测输出延迟 200ms（解码提前量 + 余量 40ms → 建议延迟至少 240ms）
        rig.session.noteSinkLatencyUs(200_000L)
        rig.sendAudio(0L, rig.now)
        rig.sendAudio(1L, rig.now)
        val stats = rig.tickAndGetStats()
        assertTrue(
            "STATS suggestedDelayMs 应计入输出延迟，实际 ${stats.suggestedDelayMs}",
            stats.suggestedDelayMs >= 240,
        )
    }
}
