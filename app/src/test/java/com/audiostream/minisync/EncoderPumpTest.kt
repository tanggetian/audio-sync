package com.audiostream.minisync

import com.audiostream.minisync.codec.EncoderPump
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 编码泵测试：输出排空与输入重试顺序。 */
class EncoderPumpTest {

    @Test
    fun pump_drainsBeforeFeed() {
        val order = ArrayList<String>()
        val pump = EncoderPump(
            drain = { order.add("drain") },
            feedInput = { order.add("feed"); true },
        )
        assertTrue(pump.pump())
        assertEquals(listOf("drain", "feed"), order)
        assertEquals(1L, pump.fedFrames)
        assertEquals(0L, pump.feedFailures)
    }

    @Test
    fun pump_feedFailure_isCountedAndDrainStillHappens() {
        val order = ArrayList<String>()
        var fail = 2
        val pump = EncoderPump(
            drain = { order.add("drain") },
            feedInput = {
                order.add("feed")
                if (fail > 0) {
                    fail--
                    false
                } else {
                    true
                }
            },
        )
        assertFalse(pump.pump())
        assertFalse(pump.pump())
        assertTrue(pump.pump())
        assertEquals(2L, pump.feedFailures)
        assertEquals(1L, pump.fedFrames)
        assertEquals(listOf("drain", "feed", "drain", "feed", "drain", "feed"), order)
    }

    @Test
    fun lambdas_canBeReassigned() {
        val log = ArrayList<String>()
        val pump = EncoderPump(drain = { log.add("d0") }, feedInput = { true })
        pump.drain = { log.add("d1") }
        pump.feedInput = { log.add("f1"); true }
        assertTrue(pump.pump())
        assertEquals(listOf("d1", "f1"), log)
    }
}
