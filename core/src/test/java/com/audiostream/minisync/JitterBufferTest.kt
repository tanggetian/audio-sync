package com.audiostream.minisync

import com.audiostream.minisync.sync.JitterBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 抖动缓冲测试：排序、去重、容量溢出、迟到/过期丢弃与异常序号拒绝。 */
class JitterBufferTest {

    private fun frame(seq: Long, ts: Long, flags: Int = 0): JitterBuffer.Frame =
        JitterBuffer.Frame(seq, ts, byteArrayOf(seq.toByte()), flags, arrivalUs = ts + 5_000L)

    @Test
    fun offer_ordersByCaptureTimestamp() {
        val jb = JitterBuffer()
        assertTrue(jb.offer(frame(2, 2_040_000L)))
        assertTrue(jb.offer(frame(0, 2_000_000L)))
        assertTrue(jb.offer(frame(1, 2_020_000L)))
        assertEquals(listOf(0L, 1L, 2L), jb.snapshotSeqs())
        assertEquals(3, jb.size())
    }

    @Test
    fun offer_ordersBySeqWhenCaptureTimestampsOverlap() {
        val jb = JitterBuffer()
        // 模拟 5ms 多子帧采集时间戳重叠（两帧共 8 个子帧，时间戳均为 base..base+15ms 交错）：
        // 播放顺序必须严格按 seq，不能被时间戳排序打乱
        val base = 2_000_000L
        for (seq in 0L..7L) {
            assertTrue(jb.offer(frame(seq, base + (seq % 4) * 5_000L)))
        }
        assertEquals(listOf(0L, 1L, 2L, 3L, 4L, 5L, 6L, 7L), jb.snapshotSeqs())
    }

    @Test
    fun offer_rejectsDuplicateSeqAndAlreadyRemovedSeq() {
        val jb = JitterBuffer()
        assertTrue(jb.offer(frame(0, 2_000_000L)))
        assertFalse(jb.offer(frame(0, 2_000_000L)))
        assertEquals(1L, jb.duplicateDrops)

        // 取出 seq0 后，再次收到 seq0 视为迟到/重复，不能插回队首重播
        val got = jb.pollDue(nowUs = 2_200_000L, offsetUs = 0L, delayUs = 160_000L, leadUs = 0L)
        assertNotNull(got)
        assertEquals(0L, got!!.seq)
        assertFalse(jb.offer(frame(0, 2_000_000L)))
        assertEquals(2L, jb.duplicateDrops)
        assertTrue(jb.size() == 0)
    }

    @Test
    fun offer_overflowDropsOldestAndKeepsLatest40() {
        val jb = JitterBuffer(maxFrames = 40)
        for (i in 0 until 45) {
            assertTrue(jb.offer(frame(i.toLong(), 2_000_000L + i * 20_000L)))
        }
        assertEquals(40, jb.size())
        assertEquals(5L, jb.overflowDrops)
        val seqs = jb.snapshotSeqs()
        assertEquals(5L, seqs.first())
        assertEquals(44L, seqs.last())
        // 被挤掉的最旧帧不能再重入
        assertFalse(jb.offer(frame(0, 2_000_000L)))
    }

    @Test
    fun defaultCapacity_coversMaxDelay3000ms() {
        val jb = JitterBuffer()
        assertEquals(220, jb.maxFrames)
        // 151 帧 = 3020ms（3000ms 最大延迟 + 1 帧余量）应全部容纳、不触发溢出
        for (i in 0 until 151) {
            assertTrue(jb.offer(frame(i.toLong(), 2_000_000L + i * 20_000L)))
        }
        assertEquals(151, jb.size())
        assertEquals(0L, jb.overflowDrops)
    }

    @Test
    fun pollDue_respectsDecodeLeadAndIdealTime() {
        val jb = JitterBuffer()
        // captureTs=2_000_000, offset=0, D=160_000 → ideal=2_160_000
        jb.offer(frame(0, 2_000_000L))
        // 默认 lead=30ms → 2_130_000 才可取出
        assertNull(jb.pollDue(nowUs = 2_129_999L, offsetUs = 0L, delayUs = 160_000L))
        val f = jb.pollDue(nowUs = 2_130_000L, offsetUs = 0L, delayUs = 160_000L)
        assertNotNull(f)
        assertEquals(0L, f!!.seq)
        assertEquals(1L, jb.polledFrames)
    }

    @Test
    fun pollDue_dropsFramesLateBeyond80ms() {
        val jb = JitterBuffer()
        jb.offer(frame(0, 2_000_000L)) // ideal 2_160_000
        // 迟到 80ms 内仍可取（现在 ideal+80_000=2_240_000，lead 30ms）
        val lateOk = jb.pollDue(nowUs = 2_240_000L, offsetUs = 0L, delayUs = 160_000L, leadUs = 0L)
        assertNotNull(lateOk)
        assertEquals(0L, lateOk!!.seq)

        // 超过 80ms → 丢弃并计 lateDrops
        jb.offer(frame(1, 2_020_000L)) // ideal 2_180_000
        assertNull(jb.pollDue(nowUs = 2_260_001L, offsetUs = 0L, delayUs = 160_000L, leadUs = 0L))
        assertEquals(1L, jb.lateDrops)
        assertEquals(0, jb.size())

        // 被丢弃的 seq 不能再次入队
        assertFalse(jb.offer(frame(1, 2_020_000L)))
        assertEquals(1L, jb.duplicateDrops)
    }

    @Test
    fun delayIncrease_movesIdealTimeLater_noPrematurePoll() {
        val jb = JitterBuffer()
        jb.offer(frame(0, 2_000_000L))
        // D=160ms ideal=2_160_000；now=2_200_000 已过 ideal（40ms 晚，在容差内）
        // 若 D 升到 240ms → ideal=2_240_000，now=2_200_000 尚未到解码触发点 2_210_000
        assertNull(jb.pollDue(nowUs = 2_200_000L, offsetUs = 0L, delayUs = 240_000L))
        assertEquals(1, jb.size())
        // 到达触发点后可取出
        assertNotNull(jb.pollDue(nowUs = 2_210_000L, offsetUs = 0L, delayUs = 240_000L))
    }

    @Test
    fun delayDecrease_discardExpired_noReplay() {
        val jb = JitterBuffer()
        for (i in 0 until 5) {
            jb.offer(frame(i.toLong(), 2_000_000L + i * 20_000L))
        }
        // D=160ms: ideal = 2_160_000 / 2_180_000 / 2_200_000 / 2_220_000 / 2_240_000
        // D 降到 140ms: ideal 分别 2_140_000 ... 2_220_000；now=2_200_000
        val dropped = jb.discardExpired(nowUs = 2_200_000L, offsetUs = 0L, delayUs = 140_000L)
        // ideal <= 2_200_000 的 seq 0,1,2 过期丢弃；seq3(2_200_000) 也 <= now 丢弃；seq4(2_220_000) 保留
        assertEquals(4, dropped)
        assertEquals(0L, jb.lateDrops) // 过期丢弃不计入迟到帧（避免快速对齐把 D 抬高）
        assertEquals(4L, jb.expiredDrops)
        assertEquals(listOf(4L), jb.snapshotSeqs())
        // 过期帧不会补播，也不能重入
        assertNull(jb.pollDue(nowUs = 2_190_000L, offsetUs = 0L, delayUs = 140_000L, leadUs = 0L))
        assertFalse(jb.offer(frame(0, 2_000_000L)))
    }

    @Test
    fun clear_resetsFramesButKeepsCountersUntilResetStats() {
        val jb = JitterBuffer()
        jb.offer(frame(0, 2_000_000L))
        jb.offer(frame(1, 2_020_000L))
        jb.pollDue(nowUs = 2_160_000L, offsetUs = 0L, delayUs = 160_000L, leadUs = 0L)
        assertEquals(1L, jb.polledFrames)
        jb.clear()
        assertEquals(0, jb.size())
        assertEquals(1L, jb.polledFrames)
        // 新会话可从 seq 0 重新开始
        assertTrue(jb.offer(frame(0, 3_000_000L)))
        jb.resetStats()
        assertEquals(0L, jb.polledFrames)
        assertEquals(0L, jb.lateDrops)
        assertEquals(0L, jb.duplicateDrops)
        assertEquals(0L, jb.overflowDrops)
        assertEquals(0L, jb.expiredDrops)
        assertEquals(0L, jb.invalidSeqDrops)
    }

    @Test
    fun offer_rejectsOversizedSeqAndHugeJump() {
        val jb = JitterBuffer()
        assertTrue(jb.offer(frame(10, 2_000_000L)))
        assertFalse("单次跳变超过 500 的序号应被拒绝", jb.offer(frame(511, 2_020_000L)))
        assertFalse("超过 31 位上限的序号应被拒绝", jb.offer(frame(0x8000_0000L, 2_040_000L)))
        assertEquals(2L, jb.invalidSeqDrops)
        assertTrue(jb.offer(frame(11, 2_060_000L)))
        assertEquals(listOf(10L, 11L), jb.snapshotSeqs())
    }

    @Test
    fun clear_resetsMaxSeenSeqForNewSession() {
        val jb = JitterBuffer()
        assertTrue(jb.offer(frame(100, 2_000_000L)))
        jb.clear()
        assertTrue(jb.offer(frame(0, 3_000_000L)))
        assertEquals(listOf(0L), jb.snapshotSeqs())
    }

    @Test
    fun configure_sizesCapacityAndSeqJumpByFrameDuration() {
        val jb = JitterBuffer()
        // 默认跳变上限为 500（20ms 档的 10s 窗口）
        assertEquals(500L, jb.maxSeqJump)
        jb.configure(maxFrames = 800, maxSeqJump = 2000L)
        assertEquals(800, jb.maxFrames)
        assertEquals(2000L, jb.maxSeqJump)
        assertTrue(jb.offer(frame(1500, 2_000_000L))) // 跳变 1500 <= 2000 允许
        assertFalse(jb.offer(frame(4000, 2_020_000L))) // 4000-1500=2500 > 2000 拒绝
        assertEquals(1L, jb.invalidSeqDrops)
        // 新配置构造函数可选参数也可直接指定
        val custom = JitterBuffer(maxFrames = 800, maxSeqJump = 2000L)
        assertEquals(800, custom.maxFrames)
        assertEquals(2000L, custom.maxSeqJump)

        // 容量上限 40 帧时 45 帧丢 5 帧；configure 清空缓冲并重置序号高水位，但保留统计计数
        val small = JitterBuffer(maxFrames = 40)
        repeat(45) { assertTrue(small.offer(frame(it.toLong(), 2_000_000L + it * 20_000L))) }
        assertEquals(5L, small.overflowDrops)
        assertEquals(40, small.size())
        small.configure(maxFrames = 40, maxSeqJump = 500L)
        assertEquals(0, small.size()) // configure 清空缓冲
        assertEquals(5L, small.overflowDrops) // configure 不重置统计计数
        assertTrue(small.offer(frame(0, 3_000_000L))) // 序号高水位已重置，可从 0 重新入队

        // 非法配置下限裁剪到 1
        val clamped = JitterBuffer()
        clamped.configure(maxFrames = 0, maxSeqJump = 0L)
        assertEquals(1, clamped.maxFrames)
        assertEquals(1L, clamped.maxSeqJump)
    }
}
