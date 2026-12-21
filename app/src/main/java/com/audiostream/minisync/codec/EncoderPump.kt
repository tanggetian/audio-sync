package com.audiostream.minisync.codec

/**
 * 编码泵：保证 MediaCodec 循环严格「先 drain 输出，再 feed 输入」。
 *
 * MediaCodec 输入槽要等 codec 产出输出后才释放；若先 feed 再 drain，
 * 槽位占用时 feed 会阻塞等待 → 吞吐骤降 → 延迟线性累积。
 * 抽成纯逻辑后可用假 codec 在 JVM 单测中覆盖。
 */
class EncoderPump(
    var drain: () -> Unit,
    var feedInput: () -> Boolean,
) {
    var feedFailures: Long = 0
        private set
    var fedFrames: Long = 0
        private set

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
