package com.zjr.hesimusic.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GateFlushTargetsTest {

    @Before
    fun setUp() = GateFlushTargets.resetForTest()

    @Test
    fun flushMainTouchesOnlyMainSink() {
        var mainFlushes = 0
        var previewFlushes = 0
        GateFlushTargets.enabledOverrideForTest = true
        GateFlushTargets.setTargetsForTest(
            mainSinkId = 11,
            mainFlush = { mainFlushes += 1 },
            previewSinkId = 22,
            previewFlush = { previewFlushes += 1 },
        )
        assertTrue(GateFlushTargets.flushMain(null))
        assertEquals(1, mainFlushes)
        assertEquals("flush MAIN 不能碰 PREVIEW", 0, previewFlushes)

        assertTrue(GateFlushTargets.flushPreview(null))
        assertEquals(1, previewFlushes)
        assertEquals(1, mainFlushes)
    }

    @Test
    fun disabledSettingKeepsLegacyBehavior() {
        var mainFlushes = 0
        var previewFlushes = 0
        GateFlushTargets.enabledOverrideForTest = false
        GateFlushTargets.setTargetsForTest(11, { mainFlushes += 1 }, 22, { previewFlushes += 1 })

        assertTrue(!GateFlushTargets.flushMain(null))
        assertTrue(!GateFlushTargets.flushPreview(null))
        assertEquals(0, mainFlushes)
        assertEquals(0, previewFlushes)
    }
}
