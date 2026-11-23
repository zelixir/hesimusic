package com.zjr.hesimusic.lab

import com.zjr.hesimusic.data.model.Favorite
import com.zjr.hesimusic.data.model.HiddenSong
import com.zjr.hesimusic.data.model.Playlist
import com.zjr.hesimusic.data.model.PlaylistEntry
import com.zjr.hesimusic.data.model.SmartPlaylist
import com.zjr.hesimusic.data.model.Song
import com.zjr.hesimusic.data.model.SongLoop
import org.json.JSONArray
import org.json.JSONObject

/**
 * 原版曲库导出的解析 + 幂等合并计划(**纯逻辑**,不碰 Android/Room,便于 JVM 单测)。
 *
 * 兼容两种来源:
 * 1. `tools/export-legacy-data.ps1` 产出的 `legacy-export.json`(外层带 format/source 元信息);
 * 2. 原版 app `adb export` 产出的 `adb_export.json`(version 4,无 format 字段)。
 *
 * 匹配口径 = **(filePath, startPosition)**:CUE 分轨与原版用同一组字段,因此不会把
 * 同一物理文件的第 1 轨当成普通歌曲再插一遍;同 identity 的行被更新而不是新增,
 * 重复导入同一份 JSON 保持歌曲数量/主键稳定(幂等)。
 */
data class AlgolabImportData(
    val songs: List<Song>,
    val songLoops: List<SongLoop> = emptyList(),
    val playlists: List<Playlist> = emptyList(),
    val playlistEntries: List<PlaylistEntry> = emptyList(),
    val favorites: List<Favorite> = emptyList(),
    val hiddenSongs: List<HiddenSong> = emptyList(),
    val smartPlaylists: List<SmartPlaylist> = emptyList(),
)

data class AlgolabIdentity(val filePath: String, val startPosition: Long)

fun Song.algolabIdentity(): AlgolabIdentity = AlgolabIdentity(filePath, startPosition)

/**
 * 合并计划:调用方在一个 Room 事务里依次执行即可。
 *
 * - [songsToInsert]/[songsToUpdate] 都已解析成**最终主键**(不会传 0),
 *   这样 song_loop / playlist_entries 可以同事务里直接引用;
 * - [playlistIdsToReplaceEntries]:这些歌单的旧条目先删后插,重复导入不会翻倍;
 * - 歌曲/收藏/隐藏歌曲不删除:导入是合并,不是整库替换,algolab 本地后续操作不会被吞。
 */
data class AlgolabMergePlan(
    val songsToInsert: List<Song> = emptyList(),
    val songsToUpdate: List<Song> = emptyList(),
    val loopsToUpsert: List<SongLoop> = emptyList(),
    val playlistsToInsert: List<Playlist> = emptyList(),
    val playlistsToUpdate: List<Playlist> = emptyList(),
    val playlistIdsToReplaceEntries: Set<Long> = emptySet(),
    val playlistEntriesToInsert: List<PlaylistEntry> = emptyList(),
    val favoritesToInsert: List<Favorite> = emptyList(),
    val hiddenSongsToInsert: List<HiddenSong> = emptyList(),
    val smartPlaylistsToInsert: List<SmartPlaylist> = emptyList(),
    val smartPlaylistsToUpdate: List<SmartPlaylist> = emptyList(),
) {
    val insertedSongCount: Int get() = songsToInsert.size
}

object AlgolabExportParser {

    fun parse(text: String): AlgolabImportData {
        val root = JSONObject(text)
        val songsArray = root.optJSONArray("songs") ?: error("导出文件缺少 songs 数组")
        val songs = parseSongs(songsArray)
        return AlgolabImportData(
            songs = songs,
            songLoops = parseLoops(root.optJSONArray("songLoops") ?: JSONArray()),
            playlists = parsePlaylists(root.optJSONArray("playlists") ?: JSONArray()),
            playlistEntries = parsePlaylistEntries(root.optJSONArray("playlistEntries") ?: JSONArray()),
            favorites = parseFavorites(root.optJSONArray("favorites") ?: JSONArray()),
            hiddenSongs = parseHiddenSongs(root.optJSONArray("hiddenSongs") ?: JSONArray()),
            smartPlaylists = parseSmartPlaylists(root.optJSONArray("smartPlaylists") ?: JSONArray()),
        )
    }

    private fun parseSongs(array: JSONArray): List<Song> {
        val result = mutableListOf<Song>()
        val seen = mutableSetOf<AlgolabIdentity>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val song = parseSong(item) ?: continue
            // 同一份导出里理论上不会重复;防御性去重,后者覆盖前者。
            if (!seen.add(song.algolabIdentity())) continue
            result += song
        }
        return result
    }

    private fun parseSong(item: JSONObject): Song? {
        val filePath = item.stringOrNull("filePath") ?: return null
        if (filePath.isBlank()) return null
        val title = item.stringOrNull("title")
            ?: filePath.substringAfterLast('/').substringBeforeLast('.').ifBlank { filePath }
        val isCue = item.optBoolean("isCue", false)
        val startPosition = item.optLong("startPosition", 0L)
        val endPosition = item.optLong("endPosition", -1L)
        return Song(
            id = item.optLong("id", 0L),
            title = title,
            artist = item.stringOrNull("artist") ?: "Unknown Artist",
            album = item.stringOrNull("album") ?: "Unknown Album",
            filePath = filePath,
            duration = item.optLong("duration", 0L),
            trackNumber = item.optInt("trackNumber", 0),
            year = item.stringOrNull("year"),
            genre = item.stringOrNull("genre"),
            mimeType = item.stringOrNull("mimeType") ?: "audio/*",
            size = item.optLong("size", 0L),
            dateAdded = item.optLong("dateAdded", 0L),
            isCue = isCue,
            cueFilePath = item.stringOrNull("cueFilePath"),
            startPosition = startPosition,
            endPosition = endPosition,
            titleInitial = item.stringOrNull("titleInitial")
                ?: title.firstOrNull()?.uppercaseChar()?.toString().orEmpty(),
            folderPath = item.stringOrNull("folderPath") ?: filePath.substringBeforeLast('/', ""),
        )
    }

    private fun parseLoops(array: JSONArray): List<SongLoop> {
        val result = mutableListOf<SongLoop>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val songId = item.optLong("songId", 0L)
            if (songId <= 0L) continue
            result += SongLoop(
                songId = songId,
                loopStartSamples = item.optLong("loopStartSamples", 0L),
                loopEndSamples = item.optLong("loopEndSamples", 0L),
                sampleRate = item.optInt("sampleRate", 0),
                loopStartMs = item.optLong("loopStartMs", 0L),
                loopEndMs = item.optLong("loopEndMs", 0L),
                score = item.optDouble("score", 0.0),
                noteDistance = item.optDouble("noteDistance", 0.0),
                loudnessDifference = item.optDouble("loudnessDifference", 0.0),
                createdAt = item.optLong("createdAt", 0L),
                confirmed = item.optBoolean("confirmed", true),
                candidatesJson = item.stringOrNull("candidatesJson"),
            )
        }
        return result
    }

    private fun parsePlaylists(array: JSONArray): List<Playlist> {
        val result = mutableListOf<Playlist>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val id = item.optLong("id", 0L)
            if (id <= 0L) continue
            result += Playlist(
                id = id,
                name = item.stringOrNull("name").orEmpty(),
                createdAt = item.optLong("createdAt", 0L),
            )
        }
        return result
    }

    private fun parsePlaylistEntries(array: JSONArray): List<PlaylistEntry> {
        val result = mutableListOf<PlaylistEntry>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            result += PlaylistEntry(
                id = item.optLong("id", 0L),
                playlistId = item.optLong("playlistId", 0L),
                songId = item.optLong("songId", 0L),
                order = item.optInt("order", index),
            )
        }
        return result
    }

    private fun parseFavorites(array: JSONArray): List<Favorite> {
        val result = mutableListOf<Favorite>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val filePath = item.stringOrNull("filePath") ?: continue
            result += Favorite(
                filePath = filePath,
                startPosition = item.optLong("startPosition", 0L),
                dateAdded = item.optLong("dateAdded", 0L),
            )
        }
        return result
    }

    private fun parseHiddenSongs(array: JSONArray): List<HiddenSong> {
        val result = mutableListOf<HiddenSong>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val filePath = item.stringOrNull("filePath") ?: continue
            result += HiddenSong(
                filePath = filePath,
                startPosition = item.optLong("startPosition", 0L),
                hiddenAt = item.optLong("hiddenAt", 0L),
            )
        }
        return result
    }

    private fun parseSmartPlaylists(array: JSONArray): List<SmartPlaylist> {
        val result = mutableListOf<SmartPlaylist>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val name = item.stringOrNull("name") ?: continue
            val sql = item.stringOrNull("sql") ?: item.stringOrNull("sqlText") ?: continue
            if (name.isBlank() || sql.isBlank()) continue
            result += SmartPlaylist(
                id = item.optLong("id", 0L),
                name = name,
                createdAt = item.optLong("createdAt", 0L),
                sqlText = sql,
            )
        }
        return result
    }

    private fun JSONObject.stringOrNull(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val value = optString(key)
        return value.takeIf { it.isNotEmpty() && it != "null" }
    }
}

object AlgolabMergePlanner {

    fun plan(
        existingSongs: List<Song>,
        existingPlaylists: List<Playlist>,
        data: AlgolabImportData,
        existingSmartPlaylists: List<SmartPlaylist> = emptyList(),
    ): AlgolabMergePlan {
        val existingByIdentity = existingSongs.associateBy { it.algolabIdentity() }
        val usedSongIds = existingSongs.mapTo(mutableSetOf()) { it.id }
        var nextSongId = maxOf(
            usedSongIds.maxOrNull() ?: 0L,
            data.songs.maxOfOrNull { it.id } ?: 0L,
        ) + 1L

        val inserted = mutableListOf<Song>()
        val updated = mutableListOf<Song>()
        val importedSongIdToTarget = mutableMapOf<Long, Long>()

        data.songs.forEach { imported ->
            val existing = existingByIdentity[imported.algolabIdentity()]
            val targetId = when {
                existing != null -> existing.id
                imported.id > 0L && imported.id !in usedSongIds -> imported.id
                else -> nextSongId++
            }
            usedSongIds += targetId
            val resolved = imported.copy(id = targetId)
            if (existing != null) updated += resolved else inserted += resolved
            if (imported.id > 0L) importedSongIdToTarget[imported.id] = targetId
        }

        val loops = data.songLoops.mapNotNull { loop ->
            val targetSongId = importedSongIdToTarget[loop.songId] ?: return@mapNotNull null
            loop.copy(songId = targetSongId)
        }

        val existingPlaylistsById = existingPlaylists.associateBy { it.id }
        val existingPlaylistsByName = existingPlaylists.associateBy { it.name }
        val usedPlaylistIds = existingPlaylists.mapTo(mutableSetOf()) { it.id }
        var nextPlaylistId = maxOf(
            usedPlaylistIds.maxOrNull() ?: 0L,
            data.playlists.maxOfOrNull { it.id } ?: 0L,
        ) + 1L

        val playlistsToInsert = mutableListOf<Playlist>()
        val playlistsToUpdate = mutableListOf<Playlist>()
        val playlistIdMap = mutableMapOf<Long, Long>()
        data.playlists.forEach { imported ->
            val targetId = existingPlaylistsById[imported.id]?.id
                ?: existingPlaylistsByName[imported.name]?.id
                ?: if (imported.id > 0L && imported.id !in usedPlaylistIds) imported.id else nextPlaylistId++
            usedPlaylistIds += targetId
            playlistIdMap[imported.id] = targetId
            val resolved = imported.copy(id = targetId)
            if (existingPlaylistsById.containsKey(targetId)) {
                playlistsToUpdate += resolved
            } else {
                playlistsToInsert += resolved
            }
        }

        val entries = data.playlistEntries.mapNotNull { entry ->
            val targetPlaylistId = playlistIdMap[entry.playlistId] ?: return@mapNotNull null
            val targetSongId = importedSongIdToTarget[entry.songId] ?: return@mapNotNull null
            entry.copy(id = 0L, playlistId = targetPlaylistId, songId = targetSongId)
        }

        val existingSmartById = existingSmartPlaylists.associateBy { it.id }
        val existingSmartByName = existingSmartPlaylists.associateBy { it.name }
        val usedSmartIds = existingSmartPlaylists.mapTo(mutableSetOf()) { it.id }
        var nextSmartId = maxOf(
            usedSmartIds.maxOrNull() ?: 0L,
            data.smartPlaylists.maxOfOrNull { it.id } ?: 0L,
        ) + 1L
        val smartInsert = mutableListOf<SmartPlaylist>()
        val smartUpdate = mutableListOf<SmartPlaylist>()
        data.smartPlaylists.forEach { imported ->
            val targetId = existingSmartById[imported.id]?.id
                ?: existingSmartByName[imported.name]?.id
                ?: if (imported.id > 0L && imported.id !in usedSmartIds) imported.id else nextSmartId++
            usedSmartIds += targetId
            val resolved = imported.copy(id = targetId)
            if (existingSmartById.containsKey(targetId)) {
                smartUpdate += resolved
            } else {
                smartInsert += resolved
            }
        }

        return AlgolabMergePlan(
            songsToInsert = inserted,
            songsToUpdate = updated,
            loopsToUpsert = loops,
            playlistsToInsert = playlistsToInsert,
            playlistsToUpdate = playlistsToUpdate,
            playlistIdsToReplaceEntries = playlistIdMap.values.toSet(),
            playlistEntriesToInsert = entries,
            favoritesToInsert = data.favorites,
            hiddenSongsToInsert = data.hiddenSongs,
            smartPlaylistsToInsert = smartInsert,
            smartPlaylistsToUpdate = smartUpdate,
        )
    }
}
