package com.audiostream.minisync.sync

/**
 * 接收端抖动缓冲（纯逻辑）。
 * - 按 captureTsUs 升序插入（UDP 乱序重排），同 seq 重复丢弃；
 * - 拒绝越界或单次跳变超限的 seq（防止伪造/溢出序号毒化高水位）；
 * - 容量 40 帧（按 500ms 最大会话延迟 + 余量预留），满则丢最旧（保新弃旧）；
 * - pollDue 按理想播放时刻（减去解码提前量）取出；超过 80ms 迟到容差的帧丢弃并计 lateDrops；
 * - discardExpired 在 D 减小/快速对齐时丢弃已过期帧（idealPlay <= now），计 expiredDrops 不计 lateDrops。
 */
class JitterBuffer(
    val maxFrames: Int = 40,
    val lateToleranceUs: Long = PlaybackTimeline.MAX_LATE_US,
) {
    data class Frame(
        val seq: Long,
        val captureTsUs: Long,
        val data: ByteArray,
        val flags: Int,
        val arrivalUs: Long,
    )

    private val frames = ArrayList<Frame>(maxFrames)
    private var maxRemovedSeq: Long = -1L
    private var maxSeenSeq: Long = -1L

    @Volatile
    var overflowDrops: Long = 0L
        private set
    @Volatile
    var lateDrops: Long = 0L
        private set
    @Volatile
    var duplicateDrops: Long = 0L
        private set
    @Volatile
    var polledFrames: Long = 0L
        private set
    @Volatile
    var expiredDrops: Long = 0L
        private set
    @Volatile
    var invalidSeqDrops: Long = 0L
        private set

    @Synchronized
    fun offer(frame: Frame): Boolean {
        if (frame.seq < 0L || frame.seq > MAX_SEQ) {
            invalidSeqDrops++
            return false
        }
        if (maxSeenSeq >= 0L && frame.seq > maxSeenSeq + MAX_SEQ_JUMP) {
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
        var insertAt = frames.size
        for (i in frames.indices) {
            val f = frames[i]
            if (f.captureTsUs > frame.captureTsUs ||
                (f.captureTsUs == frame.captureTsUs && f.seq > frame.seq)
            ) {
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

    @Synchronized
    fun clear() {
        frames.clear()
        maxRemovedSeq = -1L
        maxSeenSeq = -1L
    }

    @Synchronized
    fun resetStats() {
        overflowDrops = 0L
        lateDrops = 0L
        duplicateDrops = 0L
        polledFrames = 0L
        expiredDrops = 0L
        invalidSeqDrops = 0L
    }

    @Synchronized
    fun size(): Int = frames.size

    @Synchronized
    fun snapshotSeqs(): List<Long> = frames.map { it.seq }

    companion object {
        const val MAX_SEQ = 0x7FFF_FFFFL
        const val MAX_SEQ_JUMP = 500L
    }
}
