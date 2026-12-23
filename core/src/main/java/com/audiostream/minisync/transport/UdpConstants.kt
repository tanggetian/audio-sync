package com.audiostream.minisync.transport

/**
 * UDP 传输层公共常量（主端与轻量接收端共用）。
 *
 * 发现层（DiscoveryPort / DiscoveryManager）位于 :core，不便直接引用各应用自己的 UdpPort，
 * 因此把与传输实现无关的常量集中在这里，避免两端出现不同取值。
 */
object UdpConstants {
    /** 发现端口（UDP 组播/广播探测）。 */
    const val DISCOVERY_PORT = 57430

    /** 单个 UDP 数据报最大长度（字节）。 */
    const val MAX_DATAGRAM = 2048
}
