package com.zjr.hesimusic.debug

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ProbeLedgerTest {

    private val sr = 48_000
    private val blockFrames = 480
    private val bpf = 2

    @Before
    fun setUp() = ProbeLedger.reset()

    private fun block(seq: Int): ByteArray {
        val bb = ByteBuffer.allocate(blockFrames * bpf).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 8) {
            bb.putShort(if (i % 2 == 0) 27_852 else -27_852)
        }
        bb.putInt(seq)
        while (bb.position() < bb.capacity()) {
            bb.putShort(((seq * 31 + bb.position()) and 0x7fff).toShort())
        }
        return bb.array()
    }

    private fun feed(blocks: List<ByteArray>, prefixSamples: Int = 0, ptsUs: Long = 0L) {
        val prefix = ByteArray(prefixSamples * bpf)
        val all = ByteArray(prefix.size + blocks.sumOf { it.size })
        prefix.copyInto(all, 0)
        var off = prefix.size
        for (b in blocks) {
            b.copyInto(all, off)
            off += b.size
        }
        ProbeLedger.feedForTest(
            ByteBuffer.wrap(all), 0, all.size, ptsUs, sr, 1, bpf,
        )
    }

    @Test
    fun alignedProbeKeepsSequenceMonotonic() {
        feed((0 until 20).map { block(it) })
        val s = ProbeLedger.status()
        assertEquals(20L, s["written"])
        assertEquals(0L, s["seqNonMonotonic"])
        assertEquals(0L, s["unaligned"])
        assertEquals(19, s["lastSeq"])
    }

    @Test
    fun offsetProbeStillAligns() {
        feed((0 until 20).map { block(it) }, prefixSamples = 37)
        val s = ProbeLedger.status()
        assertEquals(20L, s["written"])
        assertEquals(0L, s["seqNonMonotonic"])
        assertEquals(0L, s["unaligned"])
    }

    @Test
    fun repeatedBlockIsDetectedAtItsSeq() {
        val blocks = (0 until 20).map { block(it) }
        feed(blocks + blocks[5])
        val s = ProbeLedger.status()
        assertTrue("sameHashTwice 必须命中", (s["sameHashTwice"] as Long) > 0L)
        assertEquals(5, s["lastSeq"])
    }
}
