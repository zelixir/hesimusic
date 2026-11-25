package com.zjr.hesimusic.loop.audio

import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class DuplicateWriteDetectorTest {

    private fun pcm(frames: Int, seed: Int): ByteBuffer {
        val buf = ByteBuffer.allocate(frames * 4)
        var v = seed
        repeat(frames * 2) {
            v = v * 1103515245 + 12345
            val s = ((v ushr 8) and 0x3fff) - 0x2000
            buf.put((s and 0xff).toByte())
            buf.put(((s shr 8) and 0xff).toByte())
        }
        buf.flip()
        return buf
    }

    private fun silence(frames: Int): ByteBuffer = ByteBuffer.allocate(frames * 4)

    @Before
    fun setUp() = DuplicateWriteDetector.resetForTest()

    @Test
    fun sameBlockWithin300msIsDuplicate() {
        val block = pcm(441, seed = 7)
        DuplicateWriteDetector.onBuffer("SOURCE", block.duplicate(), 0L, 44_100, 2, 4)
        DuplicateWriteDetector.onBuffer("SOURCE", block.duplicate(), 100_000L, 44_100, 2, 4)
        val snap = DuplicateWriteDetector.snapshot()
        assertEquals(1L, snap["count"])
        assertEquals(100L, snap["lastLagMs"])
        assertEquals("SOURCE", snap["lastSink"])
    }

    @Test
    fun differentContentIsNotDuplicate() {
        DuplicateWriteDetector.onBuffer("SOURCE", pcm(441, 1), 0L, 44_100, 2, 4)
        DuplicateWriteDetector.onBuffer("SOURCE", pcm(441, 2), 100_000L, 44_100, 2, 4)
        assertEquals(0L, DuplicateWriteDetector.snapshot()["count"])
    }

    @Test
    fun silenceIsIgnored() {
        DuplicateWriteDetector.onBuffer("SOURCE", silence(441), 0L, 44_100, 2, 4)
        DuplicateWriteDetector.onBuffer("SOURCE", silence(441), 100_000L, 44_100, 2, 4)
        assertEquals(0L, DuplicateWriteDetector.snapshot()["count"])
    }

    @Test
    fun backwardPositionJumpIsRecordedAsWrap() {
        DuplicateWriteDetector.onBuffer("SOURCE", pcm(441, 3), 10_000_000L, 44_100, 2, 4)
        DuplicateWriteDetector.onBuffer("SOURCE", pcm(441, 4), 9_800_000L, 44_100, 2, 4)
        val snap = DuplicateWriteDetector.snapshot()
        assertEquals(1L, snap["wrapCount"])
        assertEquals(10_000L, snap["lastWrapFromMs"])
        assertEquals(9_800L, snap["lastWrapToMs"])
    }
}
