package com.zjr.hesimusic.loop.audio.source

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random

class FrameSessionEquivalenceTest {

    private val frameSamples = 1152
    private val channels = 2
    private val frameCount = 600

    private class FakeFrameSource(
        override val frameSamples: Int,
        override val sampleRate: Int,
        override val channels: Int,
        val frames: List<ByteArray>,
    ) : FrameSource {
        private var next = 0L
        override fun seekToFrame(frameIndex: Long) { next = frameIndex.coerceAtLeast(0L) }
        override fun readFrame(): ByteArray? {
            if (next >= frames.size) return null
            return frames[next++.toInt()]
        }
    }

    private fun frameBytes(frameIndex: Int): ByteArray {
        val bb = ByteBuffer.allocate(frameSamples * channels * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frameSamples) {
            val abs = frameIndex.toLong() * frameSamples + i
            val v = ((abs * 1103515245L + 12345L) ushr 8).toShort()
            repeat(channels) { bb.putShort(v) }
        }
        return bb.array()
    }

    private fun allFrames() = (0 until frameCount).map { frameBytes(it) }

    private fun full(frames: List<ByteArray>): ByteArray {
        val total = frames.sumOf { it.size }
        val out = ByteArray(total)
        var o = 0
        for (f in frames) { f.copyInto(out, o); o += f.size }
        return out
    }

    private fun assertBytes(got: ByteArray, want: ByteArray, where: String) {
        assertEquals(where + " length", want.size, got.size)
        for (i in got.indices) {
            if (got[i] != want[i]) throw AssertionError(where + " mismatch at byte " + i +
                " got=" + got[i] + " want=" + want[i])
        }
    }

    @Test
    fun blockSizesEqualFullDecode() {
        val frames = allFrames()
        val ref = full(frames)
        for (block in listOf(1000, 1024, 1152, 4096, 3 * frameSamples)) {
            val session = FrameSessionCore(FakeFrameSource(frameSamples, 44_100, channels, frames))
            session.seekToSample(0)
            var pos = 0
            while (pos + block <= ref.size / (channels * 2)) {
                val out = ByteArray(block * channels * 2)
                assertEquals(block, session.readFrames(out, block))
                assertBytes(out, ref.copyOfRange(pos * channels * 2, (pos + block) * channels * 2), "block=$block pos=$pos")
                pos += block
            }
        }
    }

    @Test
    fun randomSeeksEqualFullDecode() {
        val frames = allFrames()
        val ref = full(frames)
        val session = FrameSessionCore(FakeFrameSource(frameSamples, 44_100, channels, frames))
        val rnd = Random(7)
        repeat(50) {
            val start = rnd.nextInt(frameCount * frameSamples - frameSamples * 4)
            session.seekToSample(start.toLong())
            val n = frameSamples * 3
            val out = ByteArray(n * channels * 2)
            assertEquals(n, session.readFrames(out, n))
            val want = ref.copyOfRange(start * channels * 2, (start + n) * channels * 2)
            assertBytes(out, want, "seek=$start")
        }
    }

    @Test
    fun freshSessionReads1024Immediately() {
        val frames = allFrames()
        val session = FrameSessionCore(FakeFrameSource(frameSamples, 48_000, channels, frames))
        val out = ByteArray(1024 * channels * 2)
        assertTrue("fresh session must return >0", session.readFrames(out, 1024) > 0)
    }

    @Test
    fun seekToNonFrameBoundaryReadsExactOneFrame() {
        val frames = allFrames()
        val ref = full(frames)
        val session = FrameSessionCore(FakeFrameSource(frameSamples, 48_000, channels, frames))
        val sample = 1152L * 7 + 577
        session.seekToSample(sample)
        val out = ByteArray(channels * 2)
        assertEquals(1, session.readFrames(out, 1))
        assertBytes(out, ref.copyOfRange(sample.toInt() * channels * 2, (sample.toInt() + 1) * channels * 2), "nonframe")
    }

    @Test
    fun peekDoesNotConsume() {
        val frames = allFrames()
        val session = FrameSessionCore(FakeFrameSource(frameSamples, 44_100, channels, frames))
        session.seekToSample(0)
        val peek = ByteArray(frameSamples * channels * 2)
        assertEquals(frameSamples, session.peekFrames(peek, frameSamples))
        val read = ByteArray(frameSamples * channels * 2)
        assertEquals(frameSamples, session.readFrames(read, frameSamples))
        assertArrayEquals(peek, read)
    }
}
