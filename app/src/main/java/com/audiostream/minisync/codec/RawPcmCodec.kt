/**
 * 无损 PCM 直通编码器：每个实例帧为 5ms 子帧（960B）。
 */
package com.audiostream.minisync.codec

/**
 * 无损 PCM 直通编码：每个实例帧为 5ms 子帧（960B）。
 *
 * 48kHz 立体声 16bit 下 5ms 负载为 960B（协议整包 992B），不压缩、不缓存跨帧状态。
 * SourcePipeline 负责把 20ms 采集帧（3840B）拆成 4 个 5ms 子帧后逐个 feed，
 * 因此本类每次 feed 只消费前 960B；空/短输入直接忽略。
 */
class RawPcmCodec(override val format: AudioCodec.Format) : AudioCodec {
    /** 待取出的编码帧队列，长度受 MAX_BACKLOG 限制；仅在 @Synchronized 方法内访问。 */
    private val queue = ArrayDeque<AudioCodec.EncodedFrame>()
    /** 是否已释放；置位后 feed 拒绝写入，直到再次 init。 */
    private var released = false

    /** PCM 直通输出不是 ADPCM（协议 flags bit0=0）。 */
    override val isAdpcm: Boolean get() = false
    /** PCM 直通输出标记为 true，接收端据此跳过 ADPCM 解码。 */
    override val isPcm: Boolean get() = true
    /** 单帧固定 5ms 子帧。 */
    override val frameDurationMs: Int get() = 5

    /** 输出队列超限时丢弃的最旧编码帧累计数；@Volatile 支持无锁读取。 */
    @Volatile
    override var outputBacklogDropped: Long = 0L
        private set

    /** 重置队列与统计；纯内存操作恒返回 true。 */
    override fun init(): Boolean {
        queue.clear()
        outputBacklogDropped = 0L
        released = false
        return true
    }

    /** 接收一个 5ms 子帧（960B）并按原时间戳入队；空/短输入不产出但返回 true；@Synchronized 线程安全。 */
    @Synchronized
    override fun feed(pcm: ByteArray, size: Int, captureTsUs: Long): Boolean {
        if (released) return false
        val safeSize = size.coerceIn(0, pcm.size)
        // 空/短输入不产出（与 ADPCM 空输入返回 true 一致）
        if (safeSize < FRAME_BYTES) return true
        // 只取前 960B 作为一帧 5ms 子帧，数据原样直通不压缩
        val out = pcm.copyOf(FRAME_BYTES)
        queue.addLast(
            AudioCodec.EncodedFrame(
                data = out,
                size = out.size,
                // 960B / 4B 每立体声 16bit 采样帧 = 240 采样点（按每声道计）
                sampleCount = out.size / 4,
                captureTimestampUs = captureTsUs,
            )
        )
        // 超过积压上限时丢弃最旧帧，保证队列有界
        while (queue.size > MAX_BACKLOG) {
            queue.removeFirst()
            outputBacklogDropped++
        }
        return true
    }

    /** 非阻塞取出一个 PCM 直通帧；队列为空返回 null；@Synchronized 线程安全。 */
    @Synchronized
    override fun pollOutput(): AudioCodec.EncodedFrame? = queue.removeFirstOrNull()

    /** 标记已释放并清空输出队列；@Synchronized 避免与 feed/pollOutput 并发。 */
    @Synchronized
    override fun release() {
        released = true
        queue.clear()
    }

    /** PCM 子帧尺寸与输出队列上限常量。 */
    companion object {
        /** 单个 5ms 子帧负载字节数（48kHz 立体声 16bit：48000 * 0.005 * 2 * 2）。 */
        const val FRAME_BYTES = 960
        /** 一个 20ms 采集帧包含的 5ms 子帧数。 */
        const val SUBFRAMES = 4
        /** 输出队列上限（帧）；超过时丢弃最旧帧并计入 outputBacklogDropped。 */
        private const val MAX_BACKLOG = 8
    }
}
