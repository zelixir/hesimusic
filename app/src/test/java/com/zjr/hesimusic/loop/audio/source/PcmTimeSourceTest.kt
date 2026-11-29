package com.zjr.hesimusic.loop.audio.source

import org.junit.Assert.assertEquals
import org.junit.Test

class PcmTimeSourceTest {

    private class FakeSession : LoopPcmSession {
        var pos = 0L
        override fun readFrames(out: ByteArray, nFrames: Int): Int {
            val n = minOf(nFrames, 100_000)
            for (i in 0 until n) {
                val v = (pos + i).toInt().toShort()
                out[i * 2] = (v.toInt() and 0xff).toByte()
                out[i * 2 + 1] = ((v.toInt() shr 8) and 0xff).toByte()
            }
            pos += n
            return n
        }
        override fun peekFrames(out: ByteArray, nFrames: Int): Int = 0
        override fun seekToSample(sampleIndex: Long) { pos = sampleIndex }
        override fun release() {}
    }

    @Test
    fun seekSnapsToFrameBoundaryAndReadsWholeFrame() {
        val session = FakeSession()
        val src = PcmTimeSource(session, frameSamples = 1152, sampleRate = 44_100)
        val actualUs = src.seekTo(1_000_000L)
        val expectedSample = (1_000_000L * 44_100 / (1_000_000L * 1152)) * 1152
        assertEquals(expectedSample, session.pos)
        assertEquals(expectedSample * 1_000_000L / 44_100, actualUs)
        val out = ByteArray(39 * 1152 * 2)
        val got = src.readAt(actualUs, 1_000_000L, out)
        assertEquals("必须读整块(39 帧)", 39 * 1152, got)
        assertEquals(expectedSample + 39 * 1152, session.pos)
    }
}
