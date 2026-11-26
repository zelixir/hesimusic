package com.zjr.hesimusic.debug

import com.zjr.hesimusic.loop.audio.ProbeLedgerHook
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque

/**
 * debug-only PRBS 探针账本。
 *
 * 探针块结构:8 个 ±0.85 交替样本(marker) + 4 字节 LE seq + PRBS。
 * 账本在任意 10ms 窗口内搜索 marker,再读 marker 后的 seq;找不到记 unaligned。
 * 这样起播点/重采样导致的块边界偏移不会把随机字节当 seq。
 */
object ProbeLedger {

    private const val MAX_BLOCKS = 4096
    private const val BLOCK_MS = 10
    private const val MARKER_SAMPLES = 8
    private const val MARKER_VALUE = 27_852 // 0.85 * 32767
    private const val MAX_BUFFER_BYTES = 1_000_000

    private data class Block(
        val seq: Int,
        val hash: Long,
        val frames: Int,
        val ptsUs: Long,
        val atMs: Long,
    )

    private val lock = Any()
    private val blocks = ArrayDeque<Block>()
    private val stream = ByteArrayOutputStream()
    private var streamPtsUs = Long.MIN_VALUE
    private var sampleRate = 0
    private var channels = 0
    private var bytesPerFrame = 0

    private var written = 0L
    private var seqNonMonotonic = 0L
    private var sameHashTwice = 0L
    private var loopWraps = 0L
    private var gaps = 0L
    private var unaligned = 0L
    private var lastSeq = Int.MIN_VALUE
    private var lastHash = 0L
    private var lastPtsUs = Long.MIN_VALUE
    private var lastAtMs = 0L

    fun install() {
        ProbeLedgerHook.onConsumed = { sink, buffer, start, length, pts, sr, ch, bpf ->
            onConsumed(sink, buffer, start, length, pts, sr, ch, bpf)
        }
    }

    fun uninstall() {
        ProbeLedgerHook.onConsumed = null
    }

    fun reset() {
        synchronized(lock) {
            blocks.clear()
            stream.reset()
            streamPtsUs = Long.MIN_VALUE
            sampleRate = 0
            channels = 0
            bytesPerFrame = 0
            written = 0L
            seqNonMonotonic = 0L
            sameHashTwice = 0L
            loopWraps = 0L
            gaps = 0L
            unaligned = 0L
            lastSeq = Int.MIN_VALUE
            lastHash = 0L
            lastPtsUs = Long.MIN_VALUE
            lastAtMs = 0L
        }
    }

    fun status(): Map<String, Any?> = synchronized(lock) {
        linkedMapOf(
            "written" to written,
            "seqNonMonotonic" to seqNonMonotonic,
            "sameHashTwice" to sameHashTwice,
            "lastSeq" to lastSeq,
            "lastHash" to lastHash,
            "gaps" to gaps,
            "unaligned" to unaligned,
            "loopWraps" to loopWraps,
            "lastPtsUs" to lastPtsUs,
            "lastAtMs" to lastAtMs,
            "blocks" to blocks.size,
            "sampleRate" to sampleRate,
            "channels" to channels,
        )
    }

    /** 单测入口:把一段 PCM 当作 delegate 输出喂入。 */
    fun feedForTest(
        buffer: ByteBuffer,
        startOffset: Int,
        length: Int,
        ptsUs: Long,
        sr: Int,
        ch: Int,
        bpf: Int,
    ) {
        onConsumed("TEST", buffer, startOffset, length, ptsUs, sr, ch, bpf)
    }

    private fun onConsumed(
        sink: String,
        buffer: ByteBuffer,
        startOffset: Int,
        length: Int,
        ptsUs: Long,
        sr: Int,
        ch: Int,
        bpf: Int,
    ) {
        if (sr <= 0 || ch <= 0 || bpf <= 0 || length <= 0) return
        synchronized(lock) {
            if (sr != sampleRate || ch != channels || bpf != bytesPerFrame) {
                sampleRate = sr
                channels = ch
                bytesPerFrame = bpf
                stream.reset()
                streamPtsUs = Long.MIN_VALUE
            }
            val limit = buffer.limit()
            val from = startOffset.coerceIn(0, limit)
            val to = (from + length).coerceAtMost(limit)
            if (to <= from) return
            val chunk = ByteArray(to - from)
            val dup = buffer.duplicate()
            dup.position(from)
            dup.get(chunk)
            if (stream.size() == 0) streamPtsUs = ptsUs
            stream.write(chunk)
            drain(sr, bpf)
        }
    }

    private fun drain(sr: Int, bpf: Int) {
        val blockFrames = sr / (1000 / BLOCK_MS)
        val blockBytes = blockFrames * bpf
        if (blockBytes <= 0) return
        while (true) {
            val data = stream.toByteArray()
            if (data.size > MAX_BUFFER_BYTES) {
                val drop = data.size - MAX_BUFFER_BYTES
                dropConsumed(drop, sr, bpf)
                continue
            }
            val marker = findMarker(data, bpf)
            if (marker < 0) {
                if (data.size >= blockBytes * 4) {
                    unaligned += 1L
                    dropConsumed(blockBytes, sr, bpf)
                    continue
                }
                return
            }
            if (data.size < marker + blockBytes) return
            val block = data.copyOfRange(marker, marker + blockBytes)
            val seqBytes = data.copyOfRange(marker + MARKER_SAMPLES * bpf, marker + MARKER_SAMPLES * bpf + 4)
            val seq = ByteBuffer.wrap(seqBytes).order(ByteOrder.LITTLE_ENDIAN).int
            val pts = streamPtsUs + marker / bpf * 1_000_000L / sr
            record(block, seq, pts)
            dropConsumed(marker + blockBytes, sr, bpf)
        }
    }

    /** marker = 8 个 ±0.85 交替 int16;允许任意样本偏移。 */
    private fun findMarker(data: ByteArray, bpf: Int): Int {
        if (bpf != 2) return -1
        val markerBytes = ByteArray(MARKER_SAMPLES * 2)
        for (i in 0 until MARKER_SAMPLES) {
            val v = if (i % 2 == 0) MARKER_VALUE else -MARKER_VALUE
            markerBytes[i * 2] = (v and 0xff).toByte()
            markerBytes[i * 2 + 1] = ((v shr 8) and 0xff).toByte()
        }
        var i = 0
        val end = data.size - markerBytes.size
        while (i <= end) {
            var j = 0
            while (j < markerBytes.size && data[i + j] == markerBytes[j]) j++
            if (j == markerBytes.size) return i
            i += 2
        }
        return -1
    }

    private fun dropConsumed(bytes: Int, sr: Int, bpf: Int) {
        if (bytes <= 0) return
        val all = stream.toByteArray()
        val keep = all.copyOfRange(bytes.coerceAtMost(all.size), all.size)
        stream.reset()
        if (keep.isNotEmpty()) stream.write(keep)
        if (stream.size() == 0) {
            streamPtsUs = Long.MIN_VALUE
        } else if (streamPtsUs != Long.MIN_VALUE) {
            streamPtsUs += bytes / bpf * 1_000_000L / sr
        }
    }

    private fun record(bytes: ByteArray, seq: Int, ptsUs: Long) {
        var hash = -0x340d631b7bdddcdbL
        for (b in bytes) {
            hash = hash xor (b.toLong() and 0xff)
            hash *= 0x100000001b3L
        }
        val frames = bytes.size / bytesPerFrame
        val now = System.currentTimeMillis()
        if (lastSeq != Int.MIN_VALUE) {
            if (seq == 0 && lastSeq > 0) {
                loopWraps += 1L
            } else if (seq != lastSeq + 1) {
                seqNonMonotonic += 1L
                gaps += kotlin.math.abs((seq - lastSeq - 1).toLong())
            }
        }
        for (b in blocks) {
            if (b.hash == hash) {
                sameHashTwice += 1L
                break
            }
        }
        lastSeq = seq
        lastHash = hash
        lastPtsUs = ptsUs
        lastAtMs = now
        written += 1L
        blocks.addLast(Block(seq, hash, frames, ptsUs, now))
        while (blocks.size > MAX_BLOCKS) blocks.removeFirst()
    }
}
