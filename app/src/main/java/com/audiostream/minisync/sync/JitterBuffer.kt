package com.audiostream.minisync.sync

/**
 * 接收端抖动缓冲（纯逻辑）。
 * - 按 seq 升序插入（音频真实播放顺序；UDP 乱序重排；captureTs 仅用于排程，不作为排序依据，避免时间戳抖动/重叠打乱顺序），同 seq 重复丢弃；
 * - 拒绝越界或单次跳变超限的 seq（防止伪造/溢出序号毒化高水位），跳变上限可按帧时长配置；
 * - 默认容量 220 帧（按 3000ms 最大会话延迟 + 抖动余量预留，20ms/帧 ≈ 4.4s）；
 *   5ms 档由会话经 [configure] 配置为 800 帧（maxSeqJump=2000），满则丢最旧（保新弃旧）；
 * - pollDue 按理想播放时刻（减去解码提前量）取出；超过 80ms 迟到容差的帧丢弃并计 lateDrops；
 * - discardExpired 在 D 减小/快速对齐时丢弃已过期帧（idealPlay <= now），计 expiredDrops 不计 lateDrops。
 */
class JitterBuffer(
    /** 缓冲容量（帧数）；默认 220 帧按 20ms/帧覆盖最大会话延迟 D=3000ms 及抖动余量，运行期可经 [configure] 调整。 */
    maxFrames: Int = 220,
    /** 超过 idealPlay + 该容差仍未取走的帧判为迟到并丢弃。 */
    val lateToleranceUs: Long = PlaybackTimeline.MAX_LATE_US,
    /** 单次允许的 seq 跳变上限（帧数）；默认 [MAX_SEQ_JUMP]=500（20ms 档 10s），5ms 档由会话配置为 2000。 */
    maxSeqJump: Long = MAX_SEQ_JUMP,
) {
    /** 缓冲容量（帧数），外部只读；经 [configure] 按帧时长更新。 */
    var maxFrames: Int = maxFrames
        private set

    /** 单次允许的 seq 跳变上限（帧数），外部只读；经 [configure] 按帧时长更新。 */
    var maxSeqJump: Long = maxSeqJump.coerceAtLeast(1L)
        private set

    /** 缓冲中的一帧音频（携带原始采集时间戳、序号与负载）。 */
    data class Frame(
        val seq: Long,
        val captureTsUs: Long,
        val data: ByteArray,
        val flags: Int,
        val arrivalUs: Long,
    )

    /** 已入队帧，按 captureTsUs 升序（同时间戳按 seq）排列。 */
    private val frames = ArrayList<Frame>(maxFrames)

    /** 已取出/丢弃的最大 seq，用于拒绝回灌的旧帧。 */
    private var maxRemovedSeq: Long = -1L

    /** 已见最大 seq，用于拒绝单次跳变过大的异常序号。 */
    private var maxSeenSeq: Long = -1L

    /** 容量溢出丢弃帧数。 */
    @Volatile
    var overflowDrops: Long = 0L
        private set

    /** 超过迟到容差被丢弃的帧数（会导致自适应延迟抬升）。 */
    @Volatile
    var lateDrops: Long = 0L
        private set

    /** 重复/已移除序号被拒绝的次数。 */
    @Volatile
    var duplicateDrops: Long = 0L
        private set

    /** 成功取出交给解码/播放的帧数。 */
    @Volatile
    var polledFrames: Long = 0L
        private set

    /** 因 D 减小或快速对齐而过期丢弃的帧数（不计迟到）。 */
    @Volatile
    var expiredDrops: Long = 0L
        private set

    /** 序号越界或单次跳变过大被拒绝的次数。 */
    @Volatile
    var invalidSeqDrops: Long = 0L
        private set

    /**
     * 按帧时长更新缓冲配置（新会话/帧时长变化时调用）：
     * 清空缓冲并重置序号高水位（maxRemovedSeq/maxSeenSeq），不重置统计计数；
     * maxFrames 与 maxSeqJump 下限裁剪为 1。
     */
    @Synchronized
    fun configure(maxFrames: Int, maxSeqJump: Long) {
        this.maxFrames = maxFrames.coerceAtLeast(1)
        this.maxSeqJump = maxSeqJump.coerceAtLeast(1L)
        frames.clear()
        maxRemovedSeq = -1L
        maxSeenSeq = -1L
    }

    /** 入队一帧：拒绝非法/重复/旧序号，按 seq 升序插入，超容量丢最旧。返回是否接受。 */
    @Synchronized
    fun offer(frame: Frame): Boolean {
        if (frame.seq < 0L || frame.seq > MAX_SEQ) {
            invalidSeqDrops++
            return false
        }
        if (maxSeenSeq >= 0L && frame.seq > maxSeenSeq + maxSeqJump) {
            invalidSeqDrops++
            return false
        }
        if (frame.seq <= maxRemovedSeq) {
            duplicateDrops++
            return false
        }
        for (i in frames.indices) {
            if (frames[i].seq == frame.seq) {
                duplicateDrops++
                return false
            }
        }
        // 以 seq 为唯一排序键：seq 是发送端按采集顺序递增的真实播放顺序；
        // captureTs 可能因采集读取抖动出现重叠/回退（尤其 5ms PCM 子帧），按时间戳排序会打乱 seq 顺序
        var insertAt = frames.size
        for (i in frames.indices) {
            if (frames[i].seq > frame.seq) {
                insertAt = i
                break
            }
        }
        frames.add(insertAt, frame)

        while (frames.size > maxFrames) {
            val removed = frames.removeAt(0)
            overflowDrops++
            if (removed.seq > maxRemovedSeq) maxRemovedSeq = removed.seq
        }
        if (frame.seq > maxSeenSeq) maxSeenSeq = frame.seq
        return true
    }

    /** 查看队首帧（不移除），无帧返回 null。 */
    @Synchronized
    fun peek(): Frame? = frames.firstOrNull()

    /**
     * 取出队首应解码/播放的帧。
     * 1) 若队首已超过迟到容差（now > idealPlay + lateToleranceUs）→ 丢弃并计 lateDrops，继续看下一帧；
     * 2) 若 now >= idealPlay - leadUs → 取出并计 polledFrames 返回；
     * 3) 否则等待。
     */
    @Synchronized
    fun pollDue(
        nowUs: Long,
        offsetUs: Long,
        delayUs: Long,
        sinkOutputLatencyUs: Long = 0L,
        leadUs: Long = PlaybackTimeline.DECODE_LEAD_US,
    ): Frame? {
        while (frames.isNotEmpty()) {
            val head = frames[0]
            val ideal = PlaybackTimeline.idealPlayUs(head.captureTsUs, offsetUs, delayUs, sinkOutputLatencyUs)
            if (nowUs > ideal + lateToleranceUs) {
                frames.removeAt(0)
                if (head.seq > maxRemovedSeq) maxRemovedSeq = head.seq
                lateDrops++
                continue
            }
            if (nowUs >= ideal - leadUs) {
                frames.removeAt(0)
                if (head.seq > maxRemovedSeq) maxRemovedSeq = head.seq
                polledFrames++
                return head
            }
            return null
        }
        return null
    }

    /** 丢弃 idealPlay <= nowUs 的过期帧（D 减小或快速对齐时调用），返回丢弃数。 */
    @Synchronized
    fun discardExpired(
        nowUs: Long,
        offsetUs: Long,
        delayUs: Long,
        sinkOutputLatencyUs: Long = 0L,
    ): Int {
        var dropped = 0
        while (frames.isNotEmpty()) {
            val head = frames[0]
            val ideal = PlaybackTimeline.idealPlayUs(head.captureTsUs, offsetUs, delayUs, sinkOutputLatencyUs)
            if (ideal > nowUs) break
            frames.removeAt(0)
            if (head.seq > maxRemovedSeq) maxRemovedSeq = head.seq
            expiredDrops++
            dropped++
        }
        return dropped
    }

    /** 清空缓冲并重置序号高水位（新会话/重连时调用）。 */
    @Synchronized
    fun clear() {
        frames.clear()
        maxRemovedSeq = -1L
        maxSeenSeq = -1L
    }

    /** 清零所有统计计数（新会话时调用）。 */
    @Synchronized
    fun resetStats() {
        overflowDrops = 0L
        lateDrops = 0L
        duplicateDrops = 0L
        polledFrames = 0L
        expiredDrops = 0L
        invalidSeqDrops = 0L
    }

    /** 当前缓冲帧数。 */
    @Synchronized
    fun size(): Int = frames.size

    /** 当前缓冲内 seq 列表（按播放顺序，供测试/诊断）。 */
    @Synchronized
    fun snapshotSeqs(): List<Long> = frames.map { it.seq }

    companion object {
        /** 合法 seq 上限（协议 seq 为非负 Int 范围）。 */
        const val MAX_SEQ = 0x7FFF_FFFFL

        /** 默认单次允许的 seq 跳变上限（500 帧 = 20ms 档 10s），超过视为异常序号拒绝；运行期可按帧时长配置。 */
        const val MAX_SEQ_JUMP = 500L
    }
}
