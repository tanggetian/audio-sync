package com.audiostream.minisync.util

import android.content.res.Resources
import com.audiostream.minisync.R
import com.audiostream.minisync.core.AudioQuality
import com.audiostream.minisync.core.TransportMode
import com.audiostream.minisync.core.TransportPolicy

/**
 * 界面文案本地化：把引擎/核心层产出的中文状态与错误文案映射到当前语言的字符串资源。
 * 核心层状态机保持不变（便于单测），只在显示层做映射；未知文案原样返回。
 */
object TextLocalizer {
    /** 音质档位名称。 */
    fun quality(res: Resources, q: AudioQuality): String = res.getString(
        when (q) {
            AudioQuality.LOSSLESS -> R.string.quality_lossless
            AudioQuality.HIGH -> R.string.quality_high
            AudioQuality.STANDARD -> R.string.quality_standard
            AudioQuality.LOW -> R.string.quality_low
        },
    )

    /** 传输策略名称（自动 / 组播 / 单播）。 */
    fun transportPolicy(res: Resources, p: TransportPolicy): String = res.getString(
        when (p) {
            TransportPolicy.AUTO -> R.string.transport_auto
            TransportPolicy.MULTICAST -> R.string.transport_multicast
            TransportPolicy.UNICAST -> R.string.transport_unicast
        },
    )

    /** 实际传输方式名称（单播 / 组播）。 */
    fun transportMode(res: Resources, m: TransportMode): String = res.getString(
        if (m == TransportMode.MULTICAST) R.string.transport_multicast else R.string.transport_unicast,
    )

    /** 把核心层状态文案（如“未启动”“已启动 · 接收端 2”）映射到当前语言。 */
    fun state(res: Resources, raw: String): String {
        val t = raw.trim()
        return when {
            t == "未启动" -> res.getString(R.string.state_idle)
            t == "正在启动…" -> res.getString(R.string.state_starting)
            t == "启动失败" -> res.getString(R.string.state_start_failed)
            t == "连接中" -> res.getString(R.string.state_connecting)
            t == "已连接 · 同步中" -> res.getString(R.string.state_connected_syncing)
            t == "已连接 · 等待时钟同步" -> res.getString(R.string.state_connected_wait_sync)
            t == "重连中" -> res.getString(R.string.state_reconnecting)
            t.startsWith("已启动 · 接收端 ") -> {
                val n = t.removePrefix("已启动 · 接收端 ").toIntOrNull() ?: 0
                res.getString(R.string.state_source_running, n)
            }
            else -> raw
        }
    }

    /** 把本机发声接管状态文案映射到当前语言。 */
    fun takeover(res: Resources, raw: String): String = when (raw.trim()) {
        "已关闭" -> res.getString(R.string.takeover_disabled)
        "等待媒体声…" -> res.getString(R.string.takeover_waiting)
        "正在接管…" -> res.getString(R.string.takeover_verifying)
        "已接管：本机发声已延后对齐" -> res.getString(R.string.takeover_active)
        "无法接管，已恢复本机音量" -> res.getString(R.string.takeover_capture_silenced)
        "闹钟音量为 0，无法本机播放" -> res.getString(R.string.takeover_alarm_silent)
        "仅系统音频采集时可用" -> res.getString(R.string.takeover_unavailable)
        "本地延迟播放失败，已恢复本机音量" -> res.getString(R.string.takeover_failed)
        else -> raw
    }

    /** 把发现到的源设备默认名“源设备”映射到当前语言。 */
    fun sourceName(res: Resources, raw: String): String =
        if (raw.isBlank() || raw == "源设备") res.getString(R.string.default_source_name) else raw

    /** 把核心/服务层产生的错误文案按已知模板映射到当前语言；不认识的原文返回。 */
    fun message(res: Resources, raw: String): String {
        if (raw.isBlank()) return raw
        val t = raw.trim()
        when (t) {
            "编码管线启动失败" -> return res.getString(R.string.err_encoding_pipeline)
            "系统音频采集启动失败" -> return res.getString(R.string.err_capture_start_plain)
            "音频端口绑定失败" -> return res.getString(R.string.err_audio_port_bind)
            "缺少系统音频授权数据" -> return res.getString(R.string.err_no_projection_data)
            "设备不支持系统音频捕获" -> return res.getString(R.string.err_unsupported)
            "获取系统音频授权失败，请重新授权" -> return res.getString(R.string.err_projection_failed)
            "缺少源地址" -> return res.getString(R.string.err_missing_host)
            "Opus 解码器异常，重试中" -> return res.getString(R.string.err_opus_retry)
            "Opus 解码器初始化失败" -> return res.getString(R.string.err_opus_init)
            "音频播放器异常，重试中" -> return res.getString(R.string.err_player_retry)
            "音频播放器启动失败" -> return res.getString(R.string.err_player_start)
        }
        Regex("^音频端口 (\\d+) 绑定失败$").matchEntire(t)?.let {
            return res.getString(R.string.err_audio_port_bind_fmt, it.groupValues[1].toInt())
        }
        Regex("^发现端口 (\\d+) 绑定失败，可手动输入源地址连接$").matchEntire(t)?.let {
            return res.getString(R.string.err_discovery_bind, it.groupValues[1].toInt())
        }
        Regex("^源地址无效：(.+)$").matchEntire(t)?.let {
            return res.getString(R.string.err_source_addr_invalid, it.groupValues[1])
        }
        Regex("^无法解析源地址：(.+)$").matchEntire(t)?.let {
            return res.getString(R.string.err_source_addr_unresolved, it.groupValues[1])
        }
        Regex("^前台服务启动失败：(.*)$").matchEntire(t)?.let {
            return res.getString(R.string.err_foreground_failed, it.groupValues[1])
        }
        Regex("^播放异常：(.*)$").matchEntire(t)?.let {
            return res.getString(R.string.err_playback, it.groupValues[1])
        }
        Regex("^构建系统音频捕获配置失败：(.*)$").matchEntire(t)?.let {
            return res.getString(R.string.err_capture_config, it.groupValues[1])
        }
        Regex("^无法创建系统音频采集（缓冲区无效：minBuf=(\\d+)）$").matchEntire(t)?.let {
            return res.getString(R.string.err_capture_buf, it.groupValues[1].toInt())
        }
        Regex("^创建系统音频采集失败：(.*)$").matchEntire(t)?.let {
            return res.getString(R.string.err_capture_create, it.groupValues[1])
        }
        Regex("^系统音频采集初始化失败 state=(\\d+)$").matchEntire(t)?.let {
            return res.getString(R.string.err_capture_init_state, it.groupValues[1].toInt())
        }
        Regex("^系统音频实际采样率为 (\\d+)Hz（请求 (\\d+)Hz），无法保证同步$").matchEntire(t)?.let {
            return res.getString(R.string.err_capture_rate, it.groupValues[1].toInt(), it.groupValues[2].toInt())
        }
        Regex("^系统音频采集启动失败：(.*)$").matchEntire(t)?.let {
            return res.getString(R.string.err_capture_start, it.groupValues[1])
        }
        Regex("^系统音频采集中断：AudioRecord 连续 (\\d+) 次读取失败$").matchEntire(t)?.let {
            return res.getString(R.string.err_capture_interrupted, it.groupValues[1].toInt())
        }
        return raw
    }
}
