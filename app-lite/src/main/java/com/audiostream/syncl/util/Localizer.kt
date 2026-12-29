package com.audiostream.syncl.util

import android.content.res.Resources
import com.audiostream.minisync.core.TransportPolicy
import com.audiostream.syncl.R

/** L 版界面文案本地化：把引擎/核心层产出的中文状态与错误文案映射到当前语言资源；未知原文返回。 */
object Localizer {
    /** 把状态文案映射到当前语言。 */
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
            else -> raw
        }
    }

    /** 把发现到的源设备默认名“源设备”映射到当前语言。 */
    fun sourceName(res: Resources, raw: String): String =
        if (raw.isBlank() || raw == "源设备") res.getString(R.string.default_source_name) else raw

    /** 传输策略名称。 */
    fun policy(res: Resources, p: TransportPolicy): String = res.getString(
        when (p) {
            TransportPolicy.AUTO -> R.string.policy_auto
            TransportPolicy.MULTICAST -> R.string.policy_multicast
            TransportPolicy.UNICAST -> R.string.policy_unicast
        },
    )

    /** 把引擎/服务层错误文案按已知模板映射到当前语言。 */
    fun message(res: Resources, raw: String): String {
        if (raw.isBlank()) return raw
        val t = raw.trim()
        when (t) {
            "音频端口绑定失败" -> return res.getString(R.string.err_audio_port_bind)
            "缺少源地址" -> return res.getString(R.string.err_missing_host)
            "Opus 解码器异常，重试中" -> return res.getString(R.string.err_opus_retry)
            "Opus 解码器初始化失败" -> return res.getString(R.string.err_opus_init)
            "音频播放器异常，重试中" -> return res.getString(R.string.err_player_retry)
            "音频播放器启动失败" -> return res.getString(R.string.err_player_start)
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
        return raw
    }
}
