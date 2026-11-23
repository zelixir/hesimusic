package com.zjr.hesimusic.lab

import com.zjr.hesimusic.data.model.Song
import com.zjr.hesimusic.loop.analysis.LoopAlgorithm
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 共享钩子的默认状态:prod/demo/v2 不安装时不得出现 Lab 入口,也不得拦截点歌。
 * (algolab 变体真正的安装由 AlgolabBootstrapProvider 完成,见 testAlgolab 的入口判定测试。)
 */
class AlgoLabEntryTest {

    @After
    fun tearDown() {
        AlgoLabEntry.clearForTest()
    }

    @Test
    fun `without install the lab entry is invisible and taps are untouched`() {
        assertFalse(AlgoLabEntry.isLabEntryAvailable)
        assertFalse(AlgoLabEntry.shouldInterceptSongTap(song(id = 1L, path = "/music/a.mp3")))
        assertNull(AlgoLabEntry.onHostCreated)
        assertNull(AlgoLabEntry.onSongTap)
        assertNull(AlgoLabEntry.dualAnalyzer)
        assertNull(AlgoLabEntry.loopAlgorithmPanel)
        assertEquals(LoopAlgorithm.LEGACY, AlgoLabEntry.algorithmVersion.value)
    }

    @Test
    fun `installed hooks expose the entry and intercept only what they accept`() {
        AlgoLabEntry.install(
            openLab = { },
            onHostCreated = { },
            onSongTap = { candidate -> candidate.id == 7L },
        )

        assertTrue(AlgoLabEntry.isLabEntryAvailable)
        assertNotNull(AlgoLabEntry.onHostCreated)
        assertNotNull(AlgoLabEntry.onSongTap)
        assertTrue(AlgoLabEntry.shouldInterceptSongTap(song(id = 7L, path = "/music/a.mp3")))
        assertFalse(AlgoLabEntry.shouldInterceptSongTap(song(id = 8L, path = "/music/b.mp3")))
    }

    @Test
    fun `dual analyzer and algorithm version are optional hooks`() {
        var saved: LoopAlgorithm? = null
        AlgoLabEntry.install(
            openLab = { },
            onHostCreated = { },
            onSongTap = { false },
            dualAnalyzer = AlgoLabDualAnalyzer { _, _, _ -> null },
            loadAlgorithmVersion = { LoopAlgorithm.FUSED },
            saveAlgorithmVersion = { saved = it },
        )

        assertNotNull(AlgoLabEntry.dualAnalyzer)
        assertEquals("install 时按持久化值恢复版本", LoopAlgorithm.FUSED, AlgoLabEntry.algorithmVersion.value)
        AlgoLabEntry.selectAlgorithmVersion(LoopAlgorithm.LEGACY)
        assertEquals(LoopAlgorithm.LEGACY, AlgoLabEntry.algorithmVersion.value)
        assertEquals(LoopAlgorithm.LEGACY, saved)
    }
}

private fun song(id: Long, path: String): Song = Song(
    id = id,
    title = "t",
    artist = "a",
    album = "al",
    filePath = path,
    duration = 1000L,
    mimeType = "audio/mpeg",
    size = 1L,
    dateAdded = 0L,
)
