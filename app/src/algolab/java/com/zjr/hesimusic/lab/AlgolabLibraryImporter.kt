package com.zjr.hesimusic.lab

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.room.withTransaction
import com.zjr.hesimusic.data.AppDatabase
import com.zjr.hesimusic.data.model.Song
import com.zjr.hesimusic.data.scanner.CueParser
import com.zjr.hesimusic.utils.AlphabetIndexer
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import dagger.hilt.InstallIn
import dagger.hilt.EntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/** algolab 启动时的导入决策。 */
sealed interface AlgolabImportPlan {
    /** 已导入过同一份导出(指纹一致)或库里已有歌曲,直接跳过。 */
    data object AlreadyImported : AlgolabImportPlan

    data class Json(val file: File, val fingerprint: String) : AlgolabImportPlan

    data object MediaStore : AlgolabImportPlan
}

sealed interface AlgolabImportProgress {
    data object Idle : AlgolabImportProgress
    data class Running(val message: String, val done: Int = 0, val total: Int = 0) : AlgolabImportProgress
    data class Done(val summary: AlgolabImportSummary) : AlgolabImportProgress
    data class Failed(val message: String) : AlgolabImportProgress
}

data class AlgolabImportSummary(
    val source: String,
    val songs: Int,
    val cueSongs: Int,
    val inserted: Int,
    val updated: Int,
    val loops: Int,
    val playlists: Int,
)

/**
 * algolab 曲库自动导入:
 * 1. 优先读同设备已有的原版导出(/sdcard/Download/hessi-import/<ts>/legacy-export.json、
 *    adb_export.json 等),用 (filePath, startPosition) 合并进 algolab 自己的 Room 库;
 * 2. 找不到/读不了/解析失败 → 静默退回 MediaStore 枚举音频(一次 READ_MEDIA_AUDIO 授权);
 * 3. 导入是幂等的:同一份文件按指纹跳过;重复合并不会新增重复歌曲,CUE 分轨保留。
 *
 * 导入在应用级 CoroutineScope 里跑,Activity 旋转/重建不会中断。
 */
@Singleton
class AlgolabLibraryImporter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val database: AppDatabase,
    private val cueParser: CueParser,
) {
    companion object {
        private const val TAG = "AlgolabImport"
        private const val PREFS = "algolab_import"
        private const val KEY_JSON_FINGERPRINT = "json_fingerprint"
        private const val KEY_JSON_SONGS = "json_songs"
        private const val ORIGINAL_PACKAGE = "com.zjr.hesimusic"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val started = AtomicBoolean(false)

    private val _progress = MutableStateFlow<AlgolabImportProgress>(AlgolabImportProgress.Idle)
    val progress: StateFlow<AlgolabImportProgress> = _progress.asStateFlow()

    private val preferences
        get() = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 启动时只读地判断走哪条路径;不写库。 */
    suspend fun planStartupImport(): AlgolabImportPlan = withContext(Dispatchers.IO) {
        val existingSongs = runCatching { database.songDao().getAllSongsList().size }.getOrDefault(0)
        val exportFile = AlgolabExportLocator.find(context)
        if (exportFile != null) {
            val fingerprint = fingerprintOf(exportFile)
            val imported = preferences.getString(KEY_JSON_FINGERPRINT, null)
            if (existingSongs > 0 && imported == fingerprint) {
                Log.i(TAG, "skip import: same export fingerprint $fingerprint")
                return@withContext AlgolabImportPlan.AlreadyImported
            }
            return@withContext AlgolabImportPlan.Json(exportFile, fingerprint)
        }
        if (existingSongs > 0) {
            Log.i(TAG, "skip import: library already has $existingSongs songs")
            return@withContext AlgolabImportPlan.AlreadyImported
        }
        AlgolabImportPlan.MediaStore
    }

    fun startJsonImport(file: File, fingerprint: String): Job? =
        startImport("json") { importJsonInternal(file, fingerprint) }

    fun startMediaStoreImport(): Job? =
        startImport("media") { importMediaStoreInternal() }

    private fun startImport(source: String, block: suspend () -> AlgolabImportSummary?): Job? {
        if (!started.compareAndSet(false, true)) return null
        return scope.launch {
            _progress.value = AlgolabImportProgress.Running("正在读取曲库…")
            try {
                val summary = block()
                if (summary == null) {
                    _progress.value = AlgolabImportProgress.Failed("没有可导入的曲库")
                } else {
                    Log.i(
                        TAG,
                        "import done source=" + summary.source +
                            " songs=" + summary.songs +
                            " cue=" + summary.cueSongs +
                            " inserted=" + summary.inserted +
                            " updated=" + summary.updated,
                    )
                    _progress.value = AlgolabImportProgress.Done(summary)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "import failed source=$source", t)
                _progress.value = AlgolabImportProgress.Failed(t.message ?: t.javaClass.simpleName)
            }
        }
    }

    private suspend fun importJsonInternal(file: File, fingerprint: String): AlgolabImportSummary? {
        _progress.value = AlgolabImportProgress.Running("正在读取导出文件…")
        val text = try {
            withContext(Dispatchers.IO) { file.readText(Charsets.UTF_8) }
        } catch (t: Throwable) {
            Log.w(TAG, "read export failed: " + file.absolutePath, t)
            return fallbackToMediaStore("导出文件不可读")
        }
        val data = try {
            AlgolabExportParser.parse(text)
        } catch (t: Throwable) {
            Log.w(TAG, "parse export failed: " + file.absolutePath, t)
            return fallbackToMediaStore("导出文件解析失败")
        }
        if (data.songs.isEmpty()) {
            Log.w(TAG, "export has no songs: " + file.absolutePath)
            return fallbackToMediaStore("导出文件没有歌曲")
        }
        _progress.value = AlgolabImportProgress.Running(
            "已读取 " + data.songs.size + " 首,正在写入曲库…",
            0,
            data.songs.size,
        )
        val summary = applyMerge(data, "json", fingerprint)
        preferences.edit().putString(KEY_JSON_FINGERPRINT, fingerprint)
            .putInt(KEY_JSON_SONGS, data.songs.size)
            .apply()
        return summary
    }

    private suspend fun fallbackToMediaStore(reason: String): AlgolabImportSummary? {
        Log.i(TAG, "fallback to MediaStore: $reason")
        return importMediaStoreInternal()
    }

    private suspend fun importMediaStoreInternal(): AlgolabImportSummary? {
        _progress.value = AlgolabImportProgress.Running("正在从媒体库读取歌曲…")
        val songs = if (context.hasAudioReadPermission()) {
            withContext(Dispatchers.IO) { queryMediaStoreSongs() }
        } else {
            Log.w(TAG, "MediaStore fallback skipped: READ_MEDIA_AUDIO not granted")
            return null
        }
        if (songs.isEmpty()) return null
        _progress.value = AlgolabImportProgress.Running(
            "已找到 " + songs.size + " 首,正在写入曲库…",
            0,
            songs.size,
        )
        return applyMerge(AlgolabImportData(songs = songs), "media", null)
    }

    private suspend fun applyMerge(
        data: AlgolabImportData,
        source: String,
        fingerprint: String?,
    ): AlgolabImportSummary {
        var inserted = 0
        var updated = 0
        var loopCount = 0
        var playlistCount = 0
        database.withTransaction {
            val existingSongs = database.songDao().getAllSongsList()
            val existingPlaylists = database.playlistDao().getAllPlaylistsList()
            val existingSmartPlaylists = database.smartPlaylistDao().getAllList()
            val plan = AlgolabMergePlanner.plan(
                existingSongs,
                existingPlaylists,
                data,
                existingSmartPlaylists,
            )
            inserted = plan.songsToInsert.size
            updated = plan.songsToUpdate.size
            loopCount = plan.loopsToUpsert.size
            playlistCount = plan.playlistsToInsert.size + plan.playlistsToUpdate.size

            if (plan.songsToInsert.isNotEmpty()) database.songDao().insertAll(plan.songsToInsert)
            if (plan.songsToUpdate.isNotEmpty()) database.songDao().insertAll(plan.songsToUpdate)

            plan.playlistIdsToReplaceEntries.forEach { playlistId ->
                database.playlistDao().deletePlaylistEntries(playlistId)
            }
            if (plan.playlistsToInsert.isNotEmpty()) {
                database.playlistDao().insertAll(plan.playlistsToInsert)
            }
            if (plan.playlistsToUpdate.isNotEmpty()) {
                database.playlistDao().insertAll(plan.playlistsToUpdate)
            }
            if (plan.playlistEntriesToInsert.isNotEmpty()) {
                database.playlistEntryDao().insertAll(plan.playlistEntriesToInsert)
            }
            if (plan.favoritesToInsert.isNotEmpty()) {
                database.favoriteDao().insertAll(plan.favoritesToInsert)
            }
            if (plan.hiddenSongsToInsert.isNotEmpty()) {
                database.hiddenSongDao().insertAll(plan.hiddenSongsToInsert)
            }
            if (plan.loopsToUpsert.isNotEmpty()) {
                database.songLoopDao().upsertAll(plan.loopsToUpsert)
            }
            if (plan.smartPlaylistsToInsert.isNotEmpty()) {
                database.smartPlaylistDao().insertAll(plan.smartPlaylistsToInsert)
            }
            if (plan.smartPlaylistsToUpdate.isNotEmpty()) {
                database.smartPlaylistDao().insertAll(plan.smartPlaylistsToUpdate)
            }
        }
        return AlgolabImportSummary(
            source = source,
            songs = data.songs.size,
            cueSongs = data.songs.count { it.isCue },
            inserted = inserted,
            updated = updated,
            loops = loopCount,
            playlists = playlistCount,
        )
    }

    // ------------------------------------------------------------ MediaStore

    private fun queryMediaStoreSongs(): List<Song> {
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.TRACK,
            MediaStore.Audio.Media.YEAR,
            MediaStore.Audio.Media.MIME_TYPE,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.DATA,
            MediaStore.Audio.Media.DISPLAY_NAME,
        )
        val rows = mutableListOf<Song>()
        try {
            val cursor = context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                MediaStore.Audio.Media.IS_MUSIC + " != 0",
                null,
                MediaStore.Audio.Media.TITLE + " COLLATE NOCASE ASC",
            ) ?: return emptyList()
            cursor.use { c ->
                while (c.moveToNext()) {
                    val path = c.getStringOrNull(c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA))
                        ?: continue
                    if (path.isBlank()) continue
                    val displayName = c.getStringOrNull(c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME))
                    val title = c.getStringOrNull(c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE))
                        ?: displayName?.substringBeforeLast('.')
                        ?: path.substringAfterLast('/').substringBeforeLast('.')
                    val artist = c.getStringOrNull(c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST))
                        ?: "Unknown Artist"
                    val album = c.getStringOrNull(c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM))
                        ?: "Unknown Album"
                    val duration = c.getLong(c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION))
                    val track = c.getInt(c.getColumnIndexOrThrow(MediaStore.Audio.Media.TRACK))
                    val yearValue = c.getInt(c.getColumnIndexOrThrow(MediaStore.Audio.Media.YEAR))
                    val mime = c.getStringOrNull(c.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE))
                        ?: "audio/" + path.substringAfterLast('.', "").lowercase()
                    rows += Song(
                        id = c.getLong(c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)),
                        title = title,
                        artist = artist,
                        album = album,
                        filePath = path,
                        duration = duration,
                        trackNumber = track,
                        year = yearValue.takeIf { it > 0 }?.toString(),
                        genre = null,
                        mimeType = mime,
                        size = c.getLong(c.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)),
                        dateAdded = c.getLong(c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)) * 1000L,
                        isCue = false,
                        cueFilePath = null,
                        startPosition = 0L,
                        endPosition = -1L,
                        titleInitial = AlphabetIndexer.getInitial(title).toString(),
                        folderPath = path.substringBeforeLast('/', ""),
                    )
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "MediaStore query failed", t)
            return emptyList()
        }
        val deduped = rows.distinctBy { it.filePath to it.startPosition }
        return addCueTracks(deduped)
    }

    /**
     * MediaStore 只枚举音频文件,.cue 不在其中。若已授予「所有文件访问」,对歌曲所在目录
     * 做一次 .cue 覆盖:被 CUE 引用的整轨音频从结果里移除,换成与原版扫描一致的分轨行。
     * 没有该权限时保持 MediaStore 结果(不会因此失败)。
     */
    private fun addCueTracks(normalSongs: List<Song>): List<Song> {
        if (!Environment.isExternalStorageManager()) return normalSongs
        val durationByPath = normalSongs.associate { it.filePath to it.duration }
        val result = normalSongs.toMutableList()
        val cueOwnedAudio = mutableSetOf<String>()
        val cueSongs = mutableListOf<Song>()
        normalSongs.map { it.folderPath }.distinct().forEach { folderPath ->
            val folder = File(folderPath)
            val cueFiles = runCatching {
                folder.listFiles()?.filter { it.isFile && it.extension.equals("cue", ignoreCase = true) }
            }.getOrNull().orEmpty()
            cueFiles.forEach { cueFile ->
                val tracks = runCatching { cueParser.parse(cueFile) }.getOrNull().orEmpty()
                tracks.groupBy { it.fileName }.forEach { (fileName, fileTracks) ->
                    val audioFile = File(cueFile.parentFile, fileName)
                    if (!audioFile.exists()) return@forEach
                    cueOwnedAudio += audioFile.absolutePath
                    val totalDuration = durationByPath[audioFile.absolutePath] ?: 0L
                    fileTracks.forEachIndexed { index, track ->
                        val next = fileTracks.getOrNull(index + 1)
                        val endMs = next?.startMs ?: -1L
                        cueSongs += Song(
                            id = 0L,
                            title = track.title.ifBlank { audioFile.nameWithoutExtension },
                            artist = track.performer.ifBlank { "Unknown Artist" },
                            album = track.album.ifBlank { "Unknown Album" },
                            filePath = audioFile.absolutePath,
                            duration = if (endMs != -1L) {
                                (endMs - track.startMs).coerceAtLeast(0L)
                            } else {
                                (totalDuration - track.startMs).coerceAtLeast(0L)
                            },
                            trackNumber = track.trackNumber,
                            year = null,
                            genre = null,
                            mimeType = "audio/" + audioFile.extension.lowercase(),
                            size = 0L,
                            dateAdded = System.currentTimeMillis(),
                            isCue = true,
                            cueFilePath = cueFile.absolutePath,
                            startPosition = track.startMs,
                            endPosition = endMs,
                            titleInitial = AlphabetIndexer.getInitial(
                                track.title.ifBlank { audioFile.nameWithoutExtension }
                            ).toString(),
                            folderPath = audioFile.parent.orEmpty(),
                        )
                    }
                }
            }
        }
        if (cueSongs.isEmpty()) return normalSongs
        result.removeAll { it.filePath in cueOwnedAudio }
        result += cueSongs
        return result.distinctBy { it.filePath to it.startPosition }
    }

    private fun fingerprintOf(file: File): String =
        file.absolutePath + "|" + file.length() + "|" + file.lastModified()
}

/** 跨 flavor 的 Hilt 入口(algolab 启动钩子从 Activity 取出同一个单例)。 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface AlgolabLibraryEntryPoint {
    fun importer(): AlgolabLibraryImporter
}

fun android.content.Context.algolabLibraryImporter(): AlgolabLibraryImporter =
    EntryPointAccessors.fromApplication(this, AlgolabLibraryEntryPoint::class.java).importer()

/** minSdk 31,Android 13+ 用 READ_MEDIA_AUDIO,12 及以下用旧的存储读权限。 */
fun Context.hasAudioReadPermission(): Boolean {
    val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Manifest.permission.READ_MEDIA_AUDIO
    } else {
        Manifest.permission.READ_EXTERNAL_STORAGE
    }
    return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED ||
        Environment.isExternalStorageManager()
}

private fun android.database.Cursor.getStringOrNull(index: Int): String? =
    if (index < 0 || isNull(index)) null else getString(index)

/**
 * 导出文件发现(按优先级):
 * 1. Download/hessi-import/<最新子目录>/legacy-export.json(或 adb_export.json)
 * 2. Download/hessi-import/legacy-export.json
 * 3. Download/legacy-export.json、Download/adb_export.json
 * 4. 原版 app 的外部私有目录 adb_export.json(MANAGE_EXTERNAL_STORAGE 时可见)
 * 5. algolab 自己的外部/内部私有目录 import/legacy-export.json(便于 adb 手动放置)
 */
object AlgolabExportLocator {
    private const val EXPORT_NAME = "legacy-export.json"
    private const val ADB_EXPORT_NAME = "adb_export.json"

    fun find(context: Context): File? = candidates(context).firstOrNull { it.isFile && it.canRead() }

    fun candidates(context: Context): List<File> {
        val externalRoot = Environment.getExternalStorageDirectory()
        val download = File(externalRoot, "Download")
        val importRoot = File(download, "hessi-import")
        val original = File(File(externalRoot, "Android/data/com.zjr.hesimusic/files"), ADB_EXPORT_NAME)
        val appExternalImport = context.getExternalFilesDir(null)?.let { File(it, "import") }
        val appPrivateImport = File(context.filesDir, "import")

        val result = mutableListOf<File>()
        val versionDirs = runCatching {
            importRoot.listFiles()
                ?.filter { it.isDirectory }
                ?.sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
        }.getOrNull().orEmpty()
        versionDirs.forEach { dir ->
            result += File(dir, EXPORT_NAME)
            result += File(dir, ADB_EXPORT_NAME)
        }
        result += File(importRoot, EXPORT_NAME)
        result += File(importRoot, ADB_EXPORT_NAME)
        result += File(download, EXPORT_NAME)
        result += File(download, ADB_EXPORT_NAME)
        result += original
        appExternalImport?.let { result += File(it, EXPORT_NAME) }
        result += File(appPrivateImport, EXPORT_NAME)
        return result
    }
}
