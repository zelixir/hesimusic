package com.zjr.hesimusic.loop.audio

import android.util.Log
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicLong

/**
 * issue 00035:写入层重复检测。
 *
 * 现场判定"同一段声音被写两次"时,外部录音/互相关只能给现象;这里直接在 AudioSink 写入口
 * 按 ~10ms 块做内容指纹,若同一块在 <=300ms 内被再次写入(且位置不同),就是引擎/数据源
 * 层的重复写:
 *
 *   duplicate write sink=SOURCE lag=96ms pos=12345ms prev=12249ms
 *
 * 同时记录 10ms 块位置序列:位置回退 >50ms(且间隔 <500ms)= wrap/回读,打
 *   wrap jump sink=... from=... to=... delta=...
 * /state.duplicateWrite 暴露计数与最近一次明细。
 */
object DuplicateWriteDetector {

    private const val CHUNK_MS = 10L
    private const val MIN_LAG_MS = 20L
    private const val MAX_LAG_MS = 300L
    private const val HISTORY_MS = 500L
    private const val MIN_PEAK = 200 // 16-bit PCM 幅度阈值,跳过静音/极轻块
    private const val MAX_HISTORY = 128

    private class Chunk(
        val hash: Long,
        val posUs: Long,
        val wallMs: Long,
        val sink: String,
        val source: String,
    )

    private val lock = Any()
    private val history = ArrayDeque<Chunk>()
    private val lastPosUsBySink = HashMap<String, Long>()
    private val lastWallMsBySink = HashMap<String, Long>()
    private val lastPositions = ArrayDeque<Long>()

    private val count = AtomicLong(0L)
    private var lastLagMs: Long = -1L
    private var lastPosMs: Long = -1L
    private var lastPrevPosMs: Long = -1L
    private var lastSink: String? = null
    private var lastSource: String? = null
    private var lastAtMs: Long = 0L

    private var wrapCount = 0L
    private var lastWrapFromMs: Long = -1L
    private var lastWrapToMs: Long = -1L
    private var lastWrapAtMs: Long = 0L

    /** 音频线程入口:对 buffer 剩余部分按 ~10ms 切块做指纹/位置检查。 */
    fun onBuffer(
        sink: String,
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        sampleRate: Int,
        channels: Int,
        bytesPerFrame: Int,
        source: String = "input",
        startOffset: Int = -1,
        length: Int = -1,
    ) {
        if (sampleRate <= 0 || channels <= 0 || bytesPerFrame <= 0) return
        val start = if (startOffset >= 0) startOffset.coerceIn(0, buffer.limit()) else buffer.position()
        val end = if (length >= 0) (start + length).coerceAtMost(buffer.limit()) else buffer.limit()
        val remaining = (end - start).coerceAtLeast(0)
        if (remaining < bytesPerFrame) return
        val frames = remaining / bytesPerFrame
        val chunkFrames = (sampleRate * CHUNK_MS / 1000L).toInt().coerceAtLeast(1)
        val wallMs = System.currentTimeMillis()
        var frame = 0
        while (frame < frames) {
            val n = minOf(chunkFrames, frames - frame)
            val byteOffset = start + frame * bytesPerFrame
            val byteLen = n * bytesPerFrame
            val hash = hashAt(buffer, byteOffset, byteLen)
            val peak = peakAt(buffer, byteOffset, byteLen)
            // presentationTimeUs 是 buffer 起点;delegate 部分消费后 buffer.position 已前进,
            // 位置必须加上当前消费偏移,否则每 6ms 会伪造一次回退。
            val baseFrame = start / bytesPerFrame
            val posUs = presentationTimeUs + (baseFrame + frame) * 1_000_000L / sampleRate
            if (hash != 0L && peak >= MIN_PEAK) {
                record(sink, source, hash, posUs, wallMs)
            } else {
                // 静音块仍然维护位置,便于 wrap 检测。
                trackPosition(sink, source, posUs, wallMs)
            }
            frame += n
        }
    }

    private fun record(sink: String, source: String, hash: Long, posUs: Long, wallMs: Long) {
        var duplicateLag = -1L
        var duplicatePrev = -1L
        synchronized(lock) {
            val it = history.descendingIterator()
            while (it.hasNext()) {
                val c = it.next()
                if (wallMs - c.wallMs > HISTORY_MS) break
                if (c.sink != sink || c.hash != hash) continue
                val lagMs = kotlin.math.abs(posUs - c.posUs) / 1000L
                if (lagMs in MIN_LAG_MS..MAX_LAG_MS) {
                    duplicateLag = lagMs
                    duplicatePrev = c.posUs / 1000L
                    break
                }
            }
            if (duplicateLag >= 0L) {
                count.incrementAndGet()
                lastLagMs = duplicateLag
                lastPosMs = posUs / 1000L
                lastPrevPosMs = duplicatePrev
                lastSink = sink
                lastSource = source
                lastAtMs = wallMs
            }
            trackPositionLocked(sink, source, posUs, wallMs)
            history.addLast(Chunk(hash, posUs, wallMs, sink, source))
            while (history.size > MAX_HISTORY || (history.peekFirst()?.let { wallMs - it.wallMs > HISTORY_MS } == true)) {
                history.removeFirst()
            }
        }
        if (duplicateLag >= 0L) {
            runCatching {
                Log.w(
                    "LoopDup",
                    "duplicate write sink=" + sink + " source=" + source +
                        " lag=" + duplicateLag + "ms" +
                        " pos=" + (posUs / 1000L) + "ms prev=" + duplicatePrev + "ms",
                )
            }
        }
    }

    private fun trackPosition(sink: String, source: String, posUs: Long, wallMs: Long) {
        synchronized(lock) { trackPositionLocked(sink, source, posUs, wallMs) }
    }

    private fun trackPositionLocked(sink: String, source: String, posUs: Long, wallMs: Long) {
        val prev = lastPosUsBySink[sink]
        val prevWall = lastWallMsBySink[sink]
        if (prev != null && prevWall != null && wallMs - prevWall <= 500L &&
            posUs < prev - 50_000L
        ) {
            wrapCount += 1L
            lastSource = source
            lastWrapFromMs = prev / 1000L
            lastWrapToMs = posUs / 1000L
            lastWrapAtMs = wallMs
            val around = lastPositions.toList().takeLast(6).joinToString(",")
            runCatching {
                Log.w(
                    "LoopDup",
                    "wrap jump sink=" + sink + " source=" + source +
                        " from=" + (prev / 1000L) + "ms to=" + (posUs / 1000L) +
                        "ms delta=" + ((posUs - prev) / 1000L) + "ms recent=" + around,
                )
            }
        }
        lastPosUsBySink[sink] = posUs
        lastWallMsBySink[sink] = wallMs
        lastPositions.addLast(posUs / 1000L)
        while (lastPositions.size > MAX_HISTORY) lastPositions.removeFirst()
    }

    fun snapshot(): Map<String, Any?> = synchronized(lock) {
        linkedMapOf(
            "count" to count.get(),
            "lastLagMs" to lastLagMs,
            "lastPosMs" to lastPosMs,
            "lastPrevPosMs" to lastPrevPosMs,
            "lastSink" to lastSink,
            "lastSource" to lastSource,
            "lastAtMs" to lastAtMs,
            "wrapCount" to wrapCount,
            "lastWrapFromMs" to lastWrapFromMs,
            "lastWrapToMs" to lastWrapToMs,
            "lastWrapAtMs" to lastWrapAtMs,
        )
    }

    /** 单测隔离。 */
    fun resetForTest() {
        synchronized(lock) {
            history.clear()
            lastPosUsBySink.clear()
            lastWallMsBySink.clear()
            lastPositions.clear()
            count.set(0L)
            lastLagMs = -1L
            lastPosMs = -1L
            lastPrevPosMs = -1L
            lastSink = null
            lastAtMs = 0L
            wrapCount = 0L
            lastWrapFromMs = -1L
            lastWrapToMs = -1L
            lastWrapAtMs = 0L
        }
    }

    private fun hashAt(buffer: ByteBuffer, offset: Int, length: Int): Long {
        var h = -0x340d631b7bdddcdbL // FNV offset basis
        val end = offset + length
        var i = offset
        while (i < end) {
            h = h xor (buffer.get(i).toLong() and 0xffL)
            h *= 0x100000001b3L
            i += 2 // 16-bit PCM: 每样本取低字节已足够做时间对齐指纹
        }
        return h
    }

    private fun peakAt(buffer: ByteBuffer, offset: Int, length: Int): Int {
        var peak = 0
        val end = offset + length
        var i = offset
        while (i + 1 < end) {
            val v = (buffer.get(i + 1).toInt() shl 8) or (buffer.get(i).toInt() and 0xff)
            val abs = kotlin.math.abs(v)
            if (abs > peak) peak = abs
            i += 2
        }
        return peak
    }
}
