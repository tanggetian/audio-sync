package com.audiostream.minisync

import com.audiostream.minisync.core.DiscoveredSource
import com.audiostream.minisync.core.DiscoveredSourceList
import com.audiostream.minisync.core.DiscoveryCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 自动发现纯逻辑测试：发现列表更新/过期/排序与响应包编解码。 */
class DiscoveryTest {

    @Test
    fun beaconPayload_roundTrip() {
        val raw = DiscoveryCodec.encodeBeaconPayload(57421, "客厅音箱")
        val d = DiscoveryCodec.decodeBeaconPayload(raw)
        assertNotNull(d)
        assertEquals(57421, d!!.audioPort)
        assertEquals("客厅音箱", d.name)
    }

    @Test
    fun beaconPayload_emptyNameAndAsciiBoundary() {
        val empty = DiscoveryCodec.decodeBeaconPayload(DiscoveryCodec.encodeBeaconPayload(1, ""))
        assertNotNull(empty)
        assertEquals("", empty!!.name)

        val ascii32 = "A".repeat(32)
        val raw32 = DiscoveryCodec.encodeBeaconPayload(57421, ascii32)
        assertEquals(3 + 32, raw32.size)
        assertEquals(ascii32, DiscoveryCodec.decodeBeaconPayload(raw32)!!.name)

        val ascii40 = "B".repeat(40)
        val raw40 = DiscoveryCodec.encodeBeaconPayload(57421, ascii40)
        assertEquals(3 + 32, raw40.size)
        assertEquals("B".repeat(32), DiscoveryCodec.decodeBeaconPayload(raw40)!!.name)
    }

    @Test
    fun beaconPayload_truncatesUtf8WithoutSplittingMultibyte() {
        // 每个中文字符 3 字节：11 个字 = 33 字节，必须截成 10 个字 = 30 字节
        val cn = "音".repeat(11)
        val truncated = DiscoveryCodec.truncateUtf8(cn, 32)
        assertEquals("音".repeat(10), truncated)
        assertEquals(30, truncated.toByteArray(Charsets.UTF_8).size)

        // 4 字节 emoji：8 个 = 32 字节刚好放下，第 9 个放不下
        val emoji = "😀".repeat(9)
        val tEmoji = DiscoveryCodec.truncateUtf8(emoji, 32)
        assertEquals("😀".repeat(8), tEmoji)
        assertEquals(32, tEmoji.toByteArray(Charsets.UTF_8).size)

        assertEquals("", DiscoveryCodec.truncateUtf8(cn, 0))
        assertEquals("a", DiscoveryCodec.truncateUtf8("abc", 1))
        assertEquals("ab", DiscoveryCodec.truncateUtf8("abc", 2))

        val raw = DiscoveryCodec.encodeBeaconPayload(57421, cn)
        assertEquals(3 + 30, raw.size)
        val decoded = DiscoveryCodec.decodeBeaconPayload(raw)!!
        assertEquals("音".repeat(10), decoded.name)
    }

    @Test
    fun beaconPayload_decodeRejectsMalformed() {
        val valid = DiscoveryCodec.encodeBeaconPayload(57421, "abc")
        assertNull(DiscoveryCodec.decodeBeaconPayload(ByteArray(0)))
        assertNull(DiscoveryCodec.decodeBeaconPayload(ByteArray(2)))
        assertNull(DiscoveryCodec.decodeBeaconPayload(valid, 2))
        assertNull(DiscoveryCodec.decodeBeaconPayload(valid, valid.size - 1))
        // 声明长度 >32
        val badLen = byteArrayOf(0x6D.toByte(), 0xE0.toByte(), 33) + ByteArray(33)
        assertNull(DiscoveryCodec.decodeBeaconPayload(badLen))
        // 声明长度与实际不符
        val mismatch = byteArrayOf(0x6D.toByte(), 0xE0.toByte(), 1, 65, 66)
        assertNull(DiscoveryCodec.decodeBeaconPayload(mismatch))
        // 端口 0
        val zeroPort = DiscoveryCodec.encodeBeaconPayload(0, "x")
        assertNull(DiscoveryCodec.decodeBeaconPayload(zeroPort))
        // 超过上界长度（nameLen 字段 255）
        val huge = ByteArray(3 + 255)
        huge[2] = 255.toByte()
        assertNull(DiscoveryCodec.decodeBeaconPayload(huge))
    }

    @Test
    fun parseManualAddress_validInputs() {
        val a = DiscoveryCodec.parseManualAddress("192.168.1.10")
        assertNotNull(a)
        assertEquals("192.168.1.10", a!!.host)
        assertEquals(57421, a.port)

        val b = DiscoveryCodec.parseManualAddress("  10.0.2.2:57450  ")
        assertEquals("10.0.2.2", b!!.host)
        assertEquals(57450, b.port)

        val c = DiscoveryCodec.parseManualAddress("0.0.0.0:65535")
        assertEquals(65535, c!!.port)
        val d = DiscoveryCodec.parseManualAddress("255.255.255.255:1")
        assertEquals("255.255.255.255", d!!.host)

        val custom = DiscoveryCodec.parseManualAddress("127.0.0.1", defaultPort = 6000)
        assertEquals(6000, custom!!.port)
    }

    @Test
    fun parseManualAddress_rejectsInvalidInputs() {
        val bad = listOf(
            "", "   ", "abc", "192.168.1", "192.168.1.2.3", "256.1.1.1", "1.2.3.999",
            "1.2.3.-1", "1.2.3.a", "1.2.3.4:", "1.2.3.4:0", "1.2.3.4:65536",
            "1.2.3.4:abc", "1.2.3.4:12x", ":57421", "2001:db8::1", "1.2.3.4:5:6",
            "1.2.3.4 ", // 内部空白已 trim；这里实际合法，改为带内部空格
        ).filter { it != "1.2.3.4 " }
        for (s in bad) {
            assertNull("应拒绝: '$s'", DiscoveryCodec.parseManualAddress(s))
        }
        assertNull(DiscoveryCodec.parseManualAddress("1.2. 3.4"))
        assertNull(DiscoveryCodec.parseManualAddress("1.2.3.4", defaultPort = 0))
    }

    @Test
    fun discoveredList_dedupesByHostAndSession_updatesEntry() {
        val list = DiscoveredSourceList(maxEntries = 16, ttlUs = 3_000_000L)
        val s1 = DiscoveredSource("A", "192.168.1.2", 57421, 100L, 1_000_000L)
        val s2 = DiscoveredSource("B", "192.168.1.3", 57421, 200L, 1_000_000L)
        list.upsert(s1)
        list.upsert(s2)
        assertEquals(2, list.snapshot().size)

        // 同 IP + sessionId 更新名称/端口/lastSeen，不新增
        val s1b = DiscoveredSource("A2", "192.168.1.2", 57422, 100L, 2_000_000L)
        val after = list.upsert(s1b)
        assertEquals(2, after.size)
        assertEquals("A2", after[0].name)
        assertEquals(57422, after[0].audioPort)
        assertEquals(2_000_000L, after[0].lastSeenUs)
        assertEquals("B", after[1].name)

        // 同 IP 不同 sessionId 视为不同源
        val s1c = DiscoveredSource("A-new", "192.168.1.2", 57421, 101L, 3_000_000L)
        assertEquals(3, list.upsert(s1c).size)
    }

    @Test
    fun discoveredList_expiresStaleEntries() {
        val list = DiscoveredSourceList(ttlUs = 3_000_000L)
        list.upsert(DiscoveredSource("old", "10.0.0.1", 57421, 1L, 0L))
        list.upsert(DiscoveredSource("new", "10.0.0.2", 57421, 2L, 2_000_000L))

        assertEquals(2, list.expire(2_999_999L).size) // 旧项刚好 2.999999s < 3s
        val after = list.expire(3_000_001L) // 旧项 3.000001s > 3s 过期
        assertEquals(1, after.size)
        assertEquals("new", after[0].name)
        assertTrue(list.expire(5_000_001L).isEmpty())
    }

    @Test
    fun discoveredList_capsAtMaxAndEvictsOldest() {
        val list = DiscoveredSourceList(maxEntries = 16, ttlUs = 10_000_000L)
        for (i in 0 until 16) {
            list.upsert(DiscoveredSource("s$i", "10.0.0.$i", 57421, i.toLong() + 1, i.toLong() * 1000L))
        }
        assertEquals(16, list.snapshot().size)
        // 刷新第 0 项，使其不再最旧
        list.upsert(DiscoveredSource("s0", "10.0.0.0", 57421, 1L, 100_000L))
        // 加入第 17 项，应淘汰最旧的 10.0.0.1
        val after = list.upsert(DiscoveredSource("s16", "10.0.0.16", 57421, 17L, 200_000L))
        assertEquals(16, after.size)
        assertTrue(after.any { it.name == "s0" })
        assertTrue(after.any { it.name == "s16" })
        assertTrue(after.none { it.name == "s1" })

        list.clear()
        assertTrue(list.snapshot().isEmpty())
    }
}
