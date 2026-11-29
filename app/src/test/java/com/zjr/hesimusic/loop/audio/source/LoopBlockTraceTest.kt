package com.zjr.hesimusic.loop.audio.source

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LoopBlockTraceTest {
    @Before
    fun setUp() { LoopBlockTrace.resetForTest() }
    @After
    fun tearDown() { LoopBlockTrace.resetForTest() }

    @Test
    fun recordsAreExportedAndFlagsAreSet() {
        LoopBlockTrace.update(true)
        LoopBlockTrace.record(91, 1104, 1008, 100L, 200L, 300L, 400L, wrap = false, shortRead = true)
        LoopBlockTrace.record(95, 1104, 1104, 900L, 0L, 500L, 600L, wrap = true, shortRead = false)
        val dump = LoopBlockTrace.dump()
        assertEquals(2, dump["records"])
        val items = dump["items"] as List<*>
        val first = items[0] as Map<*, *>
        assertEquals(91L, first["block"])
        assertEquals(1008L, first["returned"])
        assertEquals(true, first["shortRead"])
        val second = items[1] as Map<*, *>
        assertEquals(95L, second["block"])
        assertEquals(true, second["wrap"])
    }

    @Test
    fun disabledWritesNothing() {
        LoopBlockTrace.update(false)
        LoopBlockTrace.record(1, 1, 1, 0, 1, 0, 0, false, false)
        assertEquals(0, LoopBlockTrace.dump()["records"])
    }
}
