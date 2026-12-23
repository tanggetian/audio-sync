package com.audiostream.syncl

import com.audiostream.syncl.playback.OutputLatencyPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

/** 输出延迟策略测试：上限夹取、旧系统回退估算与缓冲帧换算。 */
class OutputLatencyPolicyTest {

    @Test
    fun clampMs_boundsInvalidAndHugeValues() {
        assertEquals(0, OutputLatencyPolicy.clampMs(-10))
        assertEquals(0, OutputLatencyPolicy.clampMs(0))
        assertEquals(60, OutputLatencyPolicy.clampMs(60))
        assertEquals(250, OutputLatencyPolicy.clampMs(250))
        assertEquals(500, OutputLatencyPolicy.clampMs(500))
        assertEquals(500, OutputLatencyPolicy.clampMs(5000))
    }

    @Test
    fun legacyFallbackMs_addsBufferDurationToProperty() {
        // 属性 50ms + 1920 帧缓冲（48k 下 40ms）= 90ms
        assertEquals(90, OutputLatencyPolicy.legacyFallbackMs(50, 1920, 48_000))
        // 属性缺失时仅按缓冲时长（960 帧 = 20ms）
        assertEquals(20, OutputLatencyPolicy.legacyFallbackMs(0, 960, 48_000))
        // 向上取整：2230 帧 ≈ 46.46ms → 47ms
        assertEquals(47, OutputLatencyPolicy.legacyFallbackMs(0, 2230, 48_000))
        // 均未知返回 0
        assertEquals(0, OutputLatencyPolicy.legacyFallbackMs(0, 0, 48_000))
        // 超过上限夹取到 500ms
        assertEquals(500, OutputLatencyPolicy.legacyFallbackMs(490, 1920, 48_000))
    }

    @Test
    fun bufferFramesFromBytes_convertsStereo16BitBuffer() {
        // 3840 字节 = 960 采样帧（48kHz 下 20ms）
        assertEquals(960, OutputLatencyPolicy.bufferFramesFromBytes(3840, 2))
        // 8916 字节 = 2229 采样帧（约 46.4ms）
        assertEquals(2229, OutputLatencyPolicy.bufferFramesFromBytes(8916, 2))
        assertEquals(0, OutputLatencyPolicy.bufferFramesFromBytes(0, 2))
        assertEquals(0, OutputLatencyPolicy.bufferFramesFromBytes(-100, 2))
        // 单声道每采样帧 2 字节
        assertEquals(1920, OutputLatencyPolicy.bufferFramesFromBytes(3840, 1))
    }
}
