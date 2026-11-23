package com.zjr.hesimusic.lab

import android.app.Application
import com.zjr.hesimusic.BuildConfig
import com.zjr.hesimusic.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AlgolabLibraryImportTest {

    private val sample: AlgolabImportData by lazy {
        val file = listOf(
            File("src/test/resources/import/legacy-export-sample.json"),
            File("app/src/test/resources/import/legacy-export-sample.json"),
        ).firstOrNull { it.isFile }
        assertTrue("sample missing", file != null)
        AlgolabExportParser.parse(file!!.readText(Charsets.UTF_8))
    }

    @Test
    fun `parses legacy export and keeps cue splits`() {
        assertEquals(3, sample.songs.size)
        val cueTracks = sample.songs.filter { it.isCue }
        assertEquals(2, cueTracks.size)
        assertEquals(listOf(0L, 180_000L), cueTracks.map { it.startPosition })
        assertEquals(listOf(180_000L, 380_000L), cueTracks.map { it.endPosition })
        assertEquals("/storage/emulated/0/Music/a.cue", cueTracks.first().cueFilePath)
        // songLoops 原样解析(包含无法匹配歌曲的 999,由合并计划过滤)
        assertEquals(3, sample.songLoops.size)
        assertEquals(2, sample.playlists.size)
        assertEquals(4, sample.playlistEntries.size)
        assertEquals(2, sample.favorites.size)
        assertEquals(1, sample.hiddenSongs.size)
        assertEquals(1, sample.smartPlaylists.size)
        assertEquals("专辑A", sample.smartPlaylists.single().name)
    }

    @Test
    fun `parsing a raw adb export without format envelope works`() {
        val raw = """
            {"version":4,"songs":[
              {"id":9,"title":"x","artist":"a","album":"b","filePath":"/m/x.mp3",
               "duration":1000,"mimeType":"audio/mpeg","size":1,"dateAdded":2,
               "isCue":false,"startPosition":0,"endPosition":-1}
            ]}
        """.trimIndent()
        val parsed = AlgolabExportParser.parse(raw)
        assertEquals(1, parsed.songs.size)
        assertEquals(9L, parsed.songs.single().id)
        assertEquals(0L, parsed.songs.single().startPosition)
    }

    @Test
    fun `merge into an empty library preserves ids and cue identity`() {
        val plan = AlgolabMergePlanner.plan(emptyList(), emptyList(), sample)

        assertEquals(3, plan.songsToInsert.size)
        assertEquals(0, plan.songsToUpdate.size)
        assertEquals(listOf(101L, 102L, 103L), plan.songsToInsert.map { it.id })
        assertEquals(2, plan.songsToInsert.count { it.isCue })
        // 999 没有对应歌曲 → 丢弃;其余两条循环按原 songId 落库
        assertEquals(listOf(101L, 103L), plan.loopsToUpsert.map { it.songId })
        assertEquals(2, plan.playlistsToInsert.size)
        assertEquals(3, plan.playlistEntriesToInsert.size)
        assertEquals(0L, plan.playlistEntriesToInsert.first().id)
        assertEquals(1, plan.smartPlaylistsToInsert.size)
    }

    @Test
    fun `importing the same export twice is idempotent and keeps primary keys`() {
        val first = AlgolabMergePlanner.plan(emptyList(), emptyList(), sample)
        val existingSongs = first.songsToInsert
        val existingPlaylists = first.playlistsToInsert
        val existingSmartPlaylists = first.smartPlaylistsToInsert

        val second = AlgolabMergePlanner.plan(
            existingSongs,
            existingPlaylists,
            sample,
            existingSmartPlaylists,
        )

        assertEquals("no duplicate songs on re-import", 0, second.songsToInsert.size)
        assertEquals(3, second.songsToUpdate.size)
        assertEquals(existingSongs.map { it.id }, second.songsToUpdate.map { it.id })
        assertEquals(0, second.playlistsToInsert.size)
        assertEquals(2, second.playlistsToUpdate.size)
        // 重新导入时歌单条目先删后插,数量保持 3 而不是 6
        assertEquals(3, second.playlistEntriesToInsert.size)
        assertEquals(setOf(5L, 6L), second.playlistIdsToReplaceEntries)
        assertEquals(0, second.smartPlaylistsToInsert.size)
        assertEquals(1, second.smartPlaylistsToUpdate.size)
    }

    @Test
    fun `cue track matches a pre-existing plain row by path and start position`() {
        val existing = listOf(
            song(id = 1L, path = "/storage/emulated/0/Music/a.flac", start = 0L),
            song(id = 2L, path = "/storage/emulated/0/Music/a.flac", start = 180_000L, isCue = true),
        )
        val plan = AlgolabMergePlanner.plan(existing, emptyList(), sample)

        assertEquals("a.flac must not be inserted twice", 1, plan.songsToInsert.size)
        assertEquals("b.ogg", plan.songsToInsert.single().filePath.substringAfterLast('/'))
        assertEquals(2, plan.songsToUpdate.size)
        val firstCue = plan.songsToUpdate.first { it.startPosition == 0L }
        assertEquals(1L, firstCue.id)
        assertTrue("plain row becomes the CUE first track", firstCue.isCue)
        assertEquals(180_000L, firstCue.endPosition)
    }

    @Test
    fun `id collision gets a fresh id and loops follow the mapping`() {
        val existing = listOf(
            song(id = 101L, path = "/music/other.mp3", start = 0L),
            song(id = 7L, path = "/music/seven.mp3", start = 0L),
        )
        val plan = AlgolabMergePlanner.plan(existing, emptyList(), sample)

        val importedA = plan.songsToInsert.first { it.filePath.endsWith("a.flac") }
        assertTrue("collision id must be rewritten to a free id", importedA.id > 103L)
        assertEquals(3, plan.songsToInsert.size)
        val loopIds = plan.loopsToUpsert.map { it.songId }.toSet()
        assertTrue(loopIds.contains(importedA.id))
        assertTrue(loopIds.contains(103L))
        assertFalse(loopIds.contains(101L))
    }

    @Test
    fun `entry policy only intercepts non-cue songs in the algolab build`() {
        assertTrue(BuildConfig.ALGO_LAB)
        assertTrue(AlgolabEntryPolicy.shouldInterceptSongTap(song(1L, "/m/a.mp3"), true))
        assertFalse(AlgolabEntryPolicy.shouldInterceptSongTap(song(1L, "/m/a.mp3"), false))
        assertFalse(AlgolabEntryPolicy.shouldInterceptSongTap(song(1L, "/m/a.flac", isCue = true), true))
        assertFalse(AlgolabEntryPolicy.shouldInterceptSongTap(song(1L, ""), true))
        assertFalse(AlgolabEntryPolicy.shouldInterceptSongTap(null, true))
    }
}

private fun song(
    id: Long,
    path: String,
    start: Long = 0L,
    isCue: Boolean = false,
): Song = Song(
    id = id,
    title = path.substringAfterLast('/'),
    artist = "a",
    album = "al",
    filePath = path,
    duration = 10_000L,
    mimeType = "audio/flac",
    size = 1L,
    dateAdded = 0L,
    isCue = isCue,
    cueFilePath = if (isCue) path.substringBeforeLast('.') + ".cue" else null,
    startPosition = start,
    endPosition = if (isCue) start + 180_000L else -1L,
    titleInitial = "A",
    folderPath = path.substringBeforeLast('/'),
)
