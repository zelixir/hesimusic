package com.zjr.hesimusic.loop.audio.source

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 会话契约:按样本序号顺序读,seek 后仍从指定样本开始;不需要设备。
 */
class LoopPcmSessionContractTest {

    private class FakeSession : LoopPcmSession {
        var pos = 0L
        var closed = false
        override fun readFrames(out: ByteArray, nFrames: Int): Int {
            if (closed) return 0
            val n = minOf(nFrames, 10_000)
            for (i in 0 until n) {
                val v = (pos + i).toInt().toShort()
                out[i * 2] = (v.toInt() and 0xff).toByte()
                out[i * 2 + 1] = ((v.toInt() shr 8) and 0xff).toByte()
            }
            pos += n
            return n
        }

        override fun peekFrames(out: ByteArray, nFrames: Int): Int {
            val saved = pos
            val got = readFrames(out, nFrames)
            pos = saved
            return got
        }

        override fun seekToSample(sampleIndex: Long) {
            pos = sampleIndex
        }

        override fun release() {
            closed = true
        }
    }

    @Test
    fun sequentialReadContinuesAtExactSample() {
        val s = FakeSession()
        val out = ByteArray(4 * 2)
        assertEquals(4, s.readFrames(out, 4))
        assertEquals(4L, s.pos)
        assertEquals(4, s.readFrames(out, 4))
        assertEquals(8L, s.pos)
    }

    @Test
    fun seekResumesAtRequestedSample() {
        val s = FakeSession()
        s.seekToSample(1_000L)
        val out = ByteArray(2)
        assertEquals(1, s.readFrames(out, 1))
        assertEquals(1_000, (out[0].toInt() and 0xff) or ((out[1].toInt() and 0xff) shl 8))
        assertEquals(1_001L, s.pos)
    }
}
