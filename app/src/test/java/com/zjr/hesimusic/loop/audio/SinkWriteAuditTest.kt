package com.zjr.hesimusic.loop.audio

import com.zjr.hesimusic.service.AudioOutputGate
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SinkWriteAuditTest {

    private fun pcm(): ByteBuffer {
        val b = ByteBuffer.allocate(441 * 4)
        for (i in 0 until 441 * 2) {
            val v = ((i * 37) and 0x3fff) - 0x2000
            b.put((v and 0xff).toByte())
            b.put(((v shr 8) and 0xff).toByte())
        }
        b.flip()
        return b
    }

    @Before
    fun setUp() {
        AudioOutputGate.reset()
        SinkWriteAudit.resetForTest()
        DuplicateWriteDetector.resetForTest()
    }

    @Test
    fun expectedPreviewButMainOwnsCountsViolation() {
        AudioOutputGate.claimMain()
        val allowed = SinkWriteAudit.onWrite(
            "M3",
            AudioOutputGate.Owner.PREVIEW,
            pcm(),
            0L,
            44_100,
            2,
            4,
            "input",
        )
        assertTrue("闸门不符必须阻断", !allowed)
        val snap = SinkWriteAudit.snapshot()
        assertEquals(1L, snap["gateViolations"])
        assertEquals(1L, snap["blocked"])
        assertEquals("M3", snap["lastGateSink"])
        assertEquals("PREVIEW", snap["lastGateExpected"])
        assertEquals("MAIN", snap["lastGateActual"])
    }

    @Test
    fun matchingOwnerDoesNotCount() {
        AudioOutputGate.claimMain()
        val allowed = SinkWriteAudit.onWrite(
            "M3",
            AudioOutputGate.Owner.MAIN,
            pcm(),
            0L,
            44_100,
            2,
            4,
            "input",
        )
        assertTrue("属主匹配必须放行", allowed)
        assertEquals(0L, SinkWriteAudit.snapshot()["gateViolations"])
        assertEquals(0L, SinkWriteAudit.snapshot()["blocked"])
    }

    @Test
    fun nullOwnerBlocksUntilClaimed() {
        // 现场形状:actual=null(主播放没 claim),写入必须被丢弃。
        val blocked = SinkWriteAudit.onWrite(
            "M3",
            AudioOutputGate.Owner.MAIN,
            pcm(),
            0L,
            44_100,
            2,
            4,
            "input",
        )
        assertTrue(!blocked)
        assertEquals(1L, SinkWriteAudit.snapshot()["blocked"])

        AudioOutputGate.claimMain()
        val allowed = SinkWriteAudit.onWrite(
            "M3",
            AudioOutputGate.Owner.MAIN,
            pcm(),
            0L,
            44_100,
            2,
            4,
            "input",
        )
        assertTrue(allowed)
        assertEquals(1L, SinkWriteAudit.snapshot()["blocked"])
    }

    @Test
    fun isOwnedByOnlyMatchesPreviewToken() {
        val a = Any()
        val b = Any()
        AudioOutputGate.claimPreview(a)
        assertTrue(AudioOutputGate.isOwnedBy(a))
        assertTrue(!AudioOutputGate.isOwnedBy(b))
    }
}
