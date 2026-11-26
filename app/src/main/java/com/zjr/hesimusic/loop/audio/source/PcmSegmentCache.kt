package com.zjr.hesimusic.loop.audio.source

import com.zjr.hesimusic.loop.analysis.Pcm16Segment
import java.io.File

/**
 * issue 00035:常驻解码区间结果的进程内共享缓存(按 文件+区间 键)。
 *
 * 同一文件/同一区间被 ring band prelude/tail、预热与正式源各自请求时,只解一次。
 * 键里带文件 length/mtime,文件被替换不会命中旧数据。
 */
object PcmSegmentCache {

    private const val MAX_BYTES = 32L * 1024L * 1024L

    private data class Key(
        val path: String,
        val stamp: Long,
        val sampleRate: Int,
        val channels: Int,
        val startUs: Long,
        val endUs: Long,
        val allowShort: Boolean,
    )

    private val lock = Any()
    private val map = object : LinkedHashMap<Key, Pcm16Segment>(16, 0.75f, true) {}
    private var bytes = 0L

    @Volatile
    var enabled: Boolean = true

    fun get(
        path: String,
        sampleRate: Int,
        channels: Int,
        startUs: Long,
        endUs: Long,
        allowShort: Boolean,
    ): Pcm16Segment? {
        if (!enabled) return null
        val key = key(path, sampleRate, channels, startUs, endUs, allowShort) ?: return null
        return synchronized(lock) { map[key] }
    }

    fun put(
        path: String,
        sampleRate: Int,
        channels: Int,
        startUs: Long,
        endUs: Long,
        allowShort: Boolean,
        segment: Pcm16Segment,
    ) {
        if (!enabled || segment.data.isEmpty()) return
        val key = key(path, sampleRate, channels, startUs, endUs, allowShort) ?: return
        synchronized(lock) {
            val old = map.put(key, segment)
            if (old != null) bytes -= old.data.size.toLong()
            bytes += segment.data.size.toLong()
            val it = map.entries.iterator()
            while (bytes > MAX_BYTES && it.hasNext()) {
                val e = it.next()
                bytes -= e.value.data.size.toLong()
                it.remove()
            }
        }
    }

    fun resetForTest() {
        synchronized(lock) {
            map.clear()
            bytes = 0L
        }
    }

    private fun key(
        path: String,
        sampleRate: Int,
        channels: Int,
        startUs: Long,
        endUs: Long,
        allowShort: Boolean,
    ): Key? {
        if (path.startsWith("content:")) return null
        val f = File(path)
        val stamp = if (f.exists()) f.length() * 31 + f.lastModified() else 0L
        return Key(path, stamp, sampleRate, channels, startUs, endUs, allowShort)
    }
}
