/**
 * 编码泵：封装「先排空输出、再喂入输入」的单轮驱动逻辑与喂入统计。
 */
package com.audiostream.minisync.codec

/**
 * 编码泵：保证 MediaCodec 循环严格「先 drain 输出，再 feed 输入」。
 *
 * MediaCodec 输入槽要等 codec 产出输出后才释放；若先 feed 再 drain，
 * 槽位占用时 feed 会阻塞等待 → 吞吐骤降 → 延迟线性累积。
 * 抽成纯逻辑后可用假 codec 在 JVM 单测中覆盖。
 */
class EncoderPump(
    /** 排空输出回调：每轮最先调用，用于取走输出并释放 MediaCodec 输入槽。 */
    var drain: () -> Unit,
    /** 尝试喂入一帧输入；返回 false 表示输入槽暂不可用（本帧未喂入，可重试）。 */
    var feedInput: () -> Boolean,
) {
    /** feedInput 返回 false 的累计次数（诊断用）。 */
    var feedFailures: Long = 0
        private set
    /** 成功喂入的累计帧数（诊断用）。 */
    var fedFrames: Long = 0
        private set

    // 非线程安全：需由持有它的编码器在锁内串行调用。
    /** 泵一次：先 drain，再 feedInput；返回是否成功喂入。 */
    fun pump(): Boolean {
        drain()
        if (!feedInput()) {
            feedFailures++
            return false
        }
        fedFrames++
        return true
    }
}
