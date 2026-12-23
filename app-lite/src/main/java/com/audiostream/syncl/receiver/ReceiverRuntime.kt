package com.audiostream.syncl.receiver

/**
 * 进程内接收状态总线：Service/ReceiverEngine 写入，界面与通知轮询读取。
 * 使用 @Volatile 单字段发布，不引入协程/AndroidX，降低旧机开销。
 */
object ReceiverRuntime {
    /** 最新状态快照；整体替换，读取时无需加锁。 */
    @Volatile
    var status: ReceiverStatus = ReceiverStatus()
        private set

    /** 发布新的状态快照（整体覆盖）。 */
    fun publish(s: ReceiverStatus) {
        status = s
    }

    /** 重置为默认的未启动状态。 */
    fun reset() {
        status = ReceiverStatus()
    }
}
