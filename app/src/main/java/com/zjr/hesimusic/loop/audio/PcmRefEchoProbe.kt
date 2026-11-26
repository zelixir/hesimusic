package com.zjr.hesimusic.loop.audio

import com.zjr.hesimusic.loop.analysis.Pcm16Segment
import com.zjr.hesimusic.loop.audio.source.LoopingPcmTimeline
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 参照式重复检测(issue 00035):sink 实际输出 vs 按 PTS 对齐的源解码 PCM。
 *
 * 直接比对:输出环逐帧记录 (PTS, 单声道样本);按 PTS 映射到源媒体位置,解码同区间,
 * 取最近 4096 帧逐样本比较。**不做 ±250ms 搜索**,映射错时直接报 ready/error,不猜偏移。
 *
 * 只读:输出环/参考解码都在后台线程,不改变播放。
 */
object PcmRefEchoProbe {

    private const val DIRECT_FRAMES = 4096
    private const val RING_SECONDS = 3
    private const val ANALYSIS_INTERVAL_MS = 400L
    private const val DIFF_THRESHOLD = 0.01f // 约 -40 dBFS,用于 firstDiffMs

    private class Ring(val sampleRate: Int) {
        val data = FloatArray(sampleRate * RING_SECONDS)
        val ptsUs = LongArray(sampleRate * RING_SECONDS)
        var write = 0
        var count = 0
        var frames = 0L
        var lastPtsUs = Long.MIN_VALUE
        var gapResets = 0L
        var loopJump = 0L
        var lastGapMs = 0L
        var lastGapAtMs = 0L
    }

    private class Context(
        val path: String,
        val timeline: LoopingPcmTimeline,
        val decode: (Long, Long) -> Pcm16Segment,
    )

    @Volatile
    var enabled: Boolean = false

    private val lock = Any()
    @Volatile
    private var context: Context? = null
    private val rings = LinkedHashMap<Any, Ring>()
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "pcm-ref-echo").apply { isDaemon = true }
    }
    private val analysisPending = AtomicBoolean(false)
    private val gapTimesMs = ArrayDeque<Long>()
    private var lastAnalysisMs = 0L
    private var partialWrites = 0L
    private var requestedFramesTotal = 0L
    private var consumedFramesTotal = 0L
    private var lastRequestedFrames = 0
    private var lastConsumedFrames = 0
    private var cached: Map<String, Any?> = linkedMapOf("enabled" to false)

    fun configure(
        path: String,
        timeline: LoopingPcmTimeline,
        decode: (Long, Long) -> Pcm16Segment,
    ) {
        if (!enabled) return
        synchronized(lock) {
            context = Context(path, timeline, decode)
            rings.clear()
            lastAnalysisMs = 0L
            cached = linkedMapOf("enabled" to true, "ready" to false)
        }
    }

    fun clear() {
        synchronized(lock) {
            context = null
            rings.clear()
            cached = linkedMapOf("enabled" to enabled, "ready" to false)
        }
    }

    /** 输出喂入;ptsUs = 本 buffer 第一帧的数据源时间轴 PTS。 */
    fun feed(
        key: Any,
        buffer: ByteBuffer,
        offset: Int,
        length: Int,
        sampleRate: Int,
        channels: Int,
        bytesPerFrame: Int,
        pcmFloat: Boolean,
        ptsUs: Long,
        requestedFrames: Int = 0,
    ) {
        if (!enabled || sampleRate <= 0 || channels <= 0 || bytesPerFrame <= 0 || length <= 0) return
        if (context == null || ptsUs == Long.MIN_VALUE) return
        val limit = buffer.limit()
        val start = offset.coerceIn(0, limit)
        val frames = min(length, limit - start) / bytesPerFrame
        if (frames <= 0) return
        val bb = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (requestedFrames > frames) {
                partialWrites += 1L
                lastRequestedFrames = requestedFrames
                lastConsumedFrames = frames
            }
            requestedFramesTotal += requestedFrames.coerceAtLeast(frames).toLong()
            consumedFramesTotal += frames
            var ring = rings[key]
            if (ring == null || ring.sampleRate != sampleRate) {
                ring = Ring(sampleRate)
                rings[key] = ring
            }
            // 逐帧 PTS 已记录;这里只对"大 gap"重置环,小 gap(<20ms)保留,由分析滑动找连续段。
            val stepUs = 1_000_000.0 / sampleRate
            if (ring.count > 0 && ring.lastPtsUs != Long.MIN_VALUE) {
                val deltaUs = abs(ptsUs - ring.lastPtsUs)
                if (deltaUs > stepUs * 2) {
                    val timeline = context?.timeline
                    val oldMedia = timeline?.mediaUs(ring.lastPtsUs) ?: 0L
                    val newMedia = timeline?.mediaUs(ptsUs) ?: 0L
                    val loopLike = timeline != null &&
                        oldMedia >= timeline.loopEndUs - 250_000L &&
                        newMedia <= timeline.loopStartUs + 250_000L
                    ring.lastGapMs = deltaUs / 1000L
                    ring.lastGapAtMs = now
                    if (loopLike) ring.loopJump += 1L
                    if (deltaUs >= 20_000L || loopLike) {
                        ring.write = 0
                        ring.count = 0
                        ring.gapResets += 1L
                        gapTimesMs.addLast(now)
                        while (gapTimesMs.isNotEmpty() && now - gapTimesMs.first > 2_000L) {
                            gapTimesMs.removeFirst()
                        }
                    }
                }
            }
            val data = ring.data
            val pts = ring.ptsUs
            val cap = data.size
            var w = ring.write
            var c = ring.count
            var pos = start
            for (f in 0 until frames) {
                var acc = 0.0f
                var p = pos
                for (ch in 0 until channels) {
                    acc += if (pcmFloat) bb.getFloat(p) else bb.getShort(p).toFloat()
                    p += if (pcmFloat) 4 else 2
                }
                data[w] = if (pcmFloat) acc / channels else acc / channels / 32768.0f
                pts[w] = ptsUs + f * 1_000_000L / sampleRate
                w += 1
                if (w == cap) w = 0
                if (c < cap) c += 1
                pos += bytesPerFrame
            }
            ring.write = w
            ring.count = c
            ring.frames += frames
            ring.lastPtsUs = ptsUs + frames * 1_000_000L / sampleRate
        }
        maybeAnalyze(now)
    }

    fun snapshot(): Map<String, Any?> {
        if (!enabled || context == null) return linkedMapOf("enabled" to enabled, "ready" to false)
        maybeAnalyze(System.currentTimeMillis())
        return synchronized(lock) { cached }
    }

    private fun maybeAnalyze(nowMs: Long) {
        if (analysisPending.get()) return
        if (nowMs - lastAnalysisMs < ANALYSIS_INTERVAL_MS) return
        val output: FloatArray
        val outPts: LongArray
        val sr: Int
        val ctx: Context
        synchronized(lock) {
            while (gapTimesMs.isNotEmpty() && nowMs - gapTimesMs.first > 2_000L) {
                gapTimesMs.removeFirst()
            }
            val ring = rings.values.maxByOrNull { it.frames } ?: return
            val gapStats = linkedMapOf<String, Any?>(
                "gapResets" to ring.gapResets,
                "loopJump" to ring.loopJump,
                "lastGapMs" to ring.lastGapMs,
                "lastGapAtMs" to ring.lastGapAtMs,
            ) + partialStatsLocked()
            if (gapTimesMs.size > 10) {
                cached = linkedMapOf("enabled" to true, "ready" to false, "error" to "pts-unstable") + gapStats
                return
            }
            if (ring.count < DIRECT_FRAMES) {
                cached = linkedMapOf("enabled" to true, "ready" to false, "error" to "warming") + gapStats
                return
            }
            val total = ring.count
            val allData = FloatArray(total)
            val allPts = LongArray(total)
            var idx = ring.write - total
            if (idx < 0) idx += ring.data.size
            for (i in 0 until total) {
                allData[i] = ring.data[idx]
                allPts[i] = ring.ptsUs[idx]
                idx += 1
                if (idx == ring.data.size) idx = 0
            }
            val stepUs = 1_000_000.0 / ring.sampleRate
            var runEnd = total - 1
            var runStart = -1
            var i = total - 2
            while (i >= 0) {
                if (abs((allPts[i + 1] - allPts[i]) - stepUs) > stepUs * 2) {
                    if (runEnd - i >= DIRECT_FRAMES) {
                        runStart = runEnd - DIRECT_FRAMES + 1
                        break
                    }
                    runEnd = i
                }
                i -= 1
            }
            if (runStart < 0 && runEnd + 1 >= DIRECT_FRAMES) {
                runStart = runEnd - DIRECT_FRAMES + 1
            }
            if (runStart < 0) {
                cached = linkedMapOf(
                    "enabled" to true,
                    "ready" to false,
                    "error" to "no-contiguous-run",
                ) + gapStats + partialStatsLocked()
                return
            }
            output = allData.copyOfRange(runStart, runStart + DIRECT_FRAMES)
            outPts = allPts.copyOfRange(runStart, runStart + DIRECT_FRAMES)
            sr = ring.sampleRate
            ctx = context ?: return
            lastAnalysisMs = nowMs
        }
        if (!analysisPending.compareAndSet(false, true)) return
        executor.execute {
            try {
                val t0 = outPts[0]
                val stepUs = 1_000_000.0 / sr
                var ptsGap = false
                for (i in 1 until outPts.size) {
                    if (abs((outPts[i] - outPts[i - 1]) - stepUs) > stepUs * 2) {
                        ptsGap = true
                        break
                    }
                }
                if (ptsGap) {
                    publishError("no-contiguous-run")
                    return@execute
                }
                // PTS 可能是"数据源时间轴 T"(T=0 对 A),也可能已是媒体时间;两种都算,取高者。
                val viaTimeline = tryDirect(ctx, output, t0, sr, useTimeline = true)
                val viaAbsolute = tryDirect(ctx, output, t0, sr, useTimeline = false)
                val best = when {
                    viaTimeline == null -> viaAbsolute
                    viaAbsolute == null -> viaTimeline
                    viaAbsolute.corr > viaTimeline.corr -> viaAbsolute
                    else -> viaTimeline
                } ?: run {
                    publishError("decode-failed")
                    return@execute
                }
                val ring = synchronized(lock) { rings.values.maxByOrNull { it.frames } }
                synchronized(lock) {
                    cached = linkedMapOf(
                        "enabled" to true,
                        "ready" to true,
                        "corr" to best.corr,
                        "rmsDiffDb" to best.rmsDiffDb,
                        "maxDiff" to best.maxDiff,
                        "firstDiffMs" to best.firstDiffMediaMs,
                        "ratio" to best.ratio,
                        "frames" to DIRECT_FRAMES,
                        "mapUsed" to best.mapUsed,
                        "outputPtsMs" to t0 / 1000.0,
                        "refFromMs" to best.refFromUs / 1000.0,
                        "refToMs" to best.refToUs / 1000.0,
                        // 旧搜索式字段保留为别名,脚本兼容;直接比对以 corr/rmsDiff 为准。
                        "refCorr" to best.corr,
                        "bestCorr" to best.corr,
                        "bestOffsetMs" to 0.0,
                        "residualRatio" to sqrt((1.0 - best.corr * best.corr).coerceIn(0.0, 1.0)),
                        "lastAnalysis" to linkedMapOf(
                            "outputPosMs" to t0 / 1000.0,
                            "refFromMs" to best.refFromUs / 1000.0,
                            "refToMs" to best.refToUs / 1000.0,
                            "corr" to best.corr,
                            "mapUsed" to best.mapUsed,
                        ),
                        "gapResets" to (ring?.gapResets ?: 0L),
                        "loopJump" to (ring?.loopJump ?: 0L),
                        "lastGapMs" to (ring?.lastGapMs ?: 0L),
                        "lastGapAtMs" to (ring?.lastGapAtMs ?: 0L),
                    ) + partialStatsLocked()
                }
            } catch (t: Throwable) {
                publishError(t.message ?: t.javaClass.simpleName)
            } finally {
                analysisPending.set(false)
            }
        }
    }

    private data class DirectResult(
        val corr: Double,
        val rmsDiffDb: Double,
        val maxDiff: Float,
        val firstDiffMediaMs: Double,
        val ratio: Double,
        val refFromUs: Long,
        val refToUs: Long,
        val mapUsed: String,
    )

    private fun tryDirect(
        ctx: Context,
        output: FloatArray,
        t0: Long,
        sr: Int,
        useTimeline: Boolean,
    ): DirectResult? {
        val timeline = ctx.timeline
        val frame0 = if (useTimeline) {
            timeline.frameAtTimeline(t0)
        } else {
            com.zjr.hesimusic.loop.analysis.Pcm16Frames.frameAtOrAfterUs(t0, sr)
        }
        val ref = FloatArray(output.size)
        var filled = 0
        var frame = frame0
        var firstMediaUs = -1L
        var lastMediaUs = -1L
        while (filled < output.size) {
            val remaining = output.size - filled
            val count: Int
            val runStartFrame: Long
            if (useTimeline) {
                val wrapEnd = timeline.bFrame
                if (frame < timeline.aFrame) frame = timeline.aFrame
                if (frame >= wrapEnd) frame = timeline.aFrame
                runStartFrame = frame
                count = min(remaining.toLong(), wrapEnd - frame).toInt()
            } else {
                runStartFrame = frame
                count = remaining
            }
            if (count <= 0) return null
            val startUs = timeline.frameUs(runStartFrame)
            val endUs = timeline.frameUs(runStartFrame + count)
            val seg = try {
                ctx.decode(startUs, endUs)
            } catch (_: Throwable) {
                return null
            }
            val segFrames = min(seg.frames.toInt(), count)
            if (segFrames <= 0) return null
            val bpf = seg.channels * 2
            val bb = ByteBuffer.wrap(seg.data).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until segFrames) {
                var acc = 0.0f
                var p = i * bpf
                for (ch in 0 until seg.channels) {
                    acc += bb.getShort(p).toFloat()
                    p += 2
                }
                ref[filled + i] = acc / seg.channels / 32768.0f
            }
            if (firstMediaUs < 0L) firstMediaUs = startUs
            lastMediaUs = endUs
            filled += segFrames
            if (segFrames < count) return null
            if (useTimeline) {
                frame += count
                if (frame >= timeline.bFrame) frame = timeline.aFrame
            } else {
                frame += count
            }
        }
        val corr = corr(output, ref)
        if (corr.isNaN()) return null
        var sumOut = 0.0
        var sumRef = 0.0
        var sumDiff = 0.0
        var maxDiff = 0f
        var firstDiff = -1
        for (i in output.indices) {
            val o = output[i].toDouble()
            val r = ref[i].toDouble()
            sumOut += o * o
            sumRef += r * r
            val d = abs(o - r)
            sumDiff += d * d
            if (d > maxDiff) maxDiff = d.toFloat()
            if (firstDiff < 0 && d > DIFF_THRESHOLD) firstDiff = i
        }
        val ratio = if (sumRef > 1e-12) sumOut / sumRef else Double.NaN
        val rms = sqrt(sumDiff / output.size)
        val rmsDb = if (rms <= 1e-12) -120.0 else 20.0 * log10(rms)
        val firstDiffMediaMs = if (firstDiff >= 0) {
            val t = t0 + firstDiff * 1_000_000L / sr
            val media = if (useTimeline) timeline.mediaUs(t) else t
            media / 1000.0
        } else {
            -1.0
        }
        return DirectResult(
            corr = corr,
            rmsDiffDb = rmsDb,
            maxDiff = maxDiff,
            firstDiffMediaMs = firstDiffMediaMs,
            ratio = ratio,
            refFromUs = firstMediaUs,
            refToUs = lastMediaUs,
            mapUsed = if (useTimeline) "timeline" else "absolute",
        )
    }

    private fun partialStatsLocked(): Map<String, Any?> = linkedMapOf(
        "partialWrites" to partialWrites,
        "lastRequestedFrames" to lastRequestedFrames,
        "lastConsumedFrames" to lastConsumedFrames,
        "requestedFramesTotal" to requestedFramesTotal,
        "consumedFramesTotal" to consumedFramesTotal,
    )

    private fun publishError(error: String) {
        synchronized(lock) {
            cached = linkedMapOf("enabled" to true, "ready" to false, "error" to error) +
                partialStatsLocked()
        }
    }

    private fun corr(a: FloatArray, b: FloatArray): Double {
        val n = min(a.size, b.size)
        if (n <= 0) return Double.NaN
        var sa = 0.0
        var sb = 0.0
        var saa = 0.0
        var sbb = 0.0
        var sab = 0.0
        for (i in 0 until n) {
            val x = a[i].toDouble()
            val y = b[i].toDouble()
            sa += x; sb += y; saa += x * x; sbb += y * y; sab += x * y
        }
        val va = saa - sa * sa / n
        val vb = sbb - sb * sb / n
        if (va <= 1e-12 || vb <= 1e-12) return Double.NaN
        return ((sab - sa * sb / n) / sqrt(va * vb)).coerceIn(-1.0, 1.0)
    }
}
