package com.zjr.hesimusic.loop.audio.source

import com.zjr.hesimusic.loop.analysis.Pcm16Segment
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class PcmSegmentCacheTest {

    private lateinit var file: File

    @Before
    fun setUp() {
        PcmSegmentCache.resetForTest()
        file = File.createTempFile("pcm-cache", ".bin")
        file.writeBytes(ByteArray(16))
    }

    @After
    fun tearDown() {
        PcmSegmentCache.resetForTest()
        file.delete()
    }

    @Test
    fun sameFileAndRangeReturnsSharedSegment() {
        val segment = Pcm16Segment(ByteArray(8), 44_100, 2, 2L)
        PcmSegmentCache.put(file.path, 44_100, 2, 1_000L, 2_000L, false, segment)
        val hit = PcmSegmentCache.get(file.path, 44_100, 2, 1_000L, 2_000L, false)
        assertEquals(segment, hit)
        assertNull(
            "不同区间不能命中",
            PcmSegmentCache.get(file.path, 44_100, 2, 1_000L, 2_500L, false),
        )
        assertNull(
            "allowShort 语义不同,不能混用",
            PcmSegmentCache.get(file.path, 44_100, 2, 1_000L, 2_000L, true),
        )
    }

    @Test
    fun fileReplacementInvalidatesKey() {
        PcmSegmentCache.put(
            file.path,
            44_100,
            2,
            0L,
            1_000L,
            false,
            Pcm16Segment(ByteArray(4), 44_100, 2, 1L),
        )
        file.writeBytes(ByteArray(32))
        file.setLastModified(file.lastModified() + 2_000L)
        assertNull(PcmSegmentCache.get(file.path, 44_100, 2, 0L, 1_000L, false))
    }
}
