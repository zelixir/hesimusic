package com.zjr.hesimusic.loop.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * issue 00035 后续：输出侧 PCM 回声探针（**只观测**，不改任何播放/丢弃逻辑）。
 *
 * 为什么需要它：
 * - 现有 [DuplicateWriteDetector] 对交错的 10ms 块做指纹。如果两路声音在**写入 delegate 之前
 *   已经按样本求和**，每个 10ms 块都变成 s(t)+s(t-d) 的混合块，块指纹不会相等 → dup 恒 0；
 * - 只有看“已经混好的输出波形”的自相关，才能把“同一段声音错开 d 叠加”直接测出来。
 *
 * 判据（两路等幅叠加的理论上界是 0.5，不是 0.7）：
 * - [ECHO_THRESHOLD] = 0.35：低于理论峰值留出等幅/增益差/窗长误差的余量；
 * - 误报抑制：音乐本身在 100ms 级也可能有自相关，所以同时要求
 *   ratio = r(d)/r(2d) >= [ECHO_RATIO_THRESHOLD]（纯回声 r(d)≈g/(1+g²), r(2d)≈g²/(1+g²)，
 *   等幅时约 2；纯周期信号 r(d)≈r(2d)≈1，ratio≈1）；
 * - 以及持续 [ECHO_HOLD_MS] 以上（固定延迟回声会稳定出现在同一 lag，音乐自相关随音符漂移）。
 *
 * 计算在 100~300ms 的采样线程里做一次，单次约 1M 次乘加；采集在音频线程只做单声道下混 + 环形写。
 * 默认关闭；debug 源集的 DebugInitProvider 打开（release 不编译 debug 源集，且 enabled 默认 false）。
 */
object PcmEchoProbe {

    /** 环形缓冲保留秒数（内存约 4s × sr × 4B ≈ 0.8MB/路）。 */
    const val RING_SECONDS: Int = 4

    /** 当前窗口长度；与 20~300ms 的搜索范围配合，可分辨 100ms 级偏移。 */
    const val WINDOW_MS: Int = 120

    const val MIN_LAG_MS: Int = 20
    const val MAX_LAG_MS: Int = 300

    /** 归一化互相关峰值门槛。两路等幅叠加理论上界 ≈ 0.5，不能用 0.7。 */
    const val ECHO_THRESHOLD: Double = 0.35

    /** 二次回波比 r(d)/r(2d) 门槛；纯周期信号该比值 ≈ 1。 */
    const val ECHO_RATIO_THRESHOLD: Double = 1.5

    /** 同一 lag 上连续超门槛的持续时间。 */
    const val ECHO_HOLD_MS: Long = 600L

    /** 与 1 秒前输出的相关；用于发现整段重复（而非 100ms 级回声）。 */
    const val REPEAT_THRESHOLD: Double = 0.35

    private const val COARSE_STEP_MS: Int = 5
    private const val GAP_RESET_MS: Long = 400L
    private const val MIN_COMPUTE_INTERVAL_MS: Long = 250L
    private const val MAX_STREAMS: Int = 3

    /** 计算窗口 = 1s（1 秒前相关）+ 120ms 当前窗。 */
    private const val HISTORY_MS: Int = 1_000

    /** 仅 debug 打开；打开后音频线程才做下混/环形写。 */
    @Volatile
    var enabled: Boolean = false

    internal data class EchoReading(
        /** 20~300ms 内归一化互相关峰值。 */
        val peak: Double,
        /** 峰值对应的 lag（ms）。 */
        val lagMs: Int,
        /** 2×lag 处的相关；等幅单回声理论值 ≈ g²/(1+g²)（g=1 时 0.25）。 */
        val corr2x: Double,
        /** 与 1 秒前同长度窗口的相关。 */
        val corr1s: Double,
        /** 搜索范围内相关系数的中位数（音乐自相关基线）。 */
        val median: Double,
        /** 环形缓冲是否够长（>= 1s + 120ms）。 */
        val ready: Boolean,
    )

    private class Ring(val sampleRate: Int) {
        val data = FloatArray(sampleRate * RING_SECONDS)
        var write = 0
        var count = 0
        var frames = 0L
        var lastCaptureNs = 0L
    }

    private val lock = Any()
    private val rings = LinkedHashMap<Any, Ring>()

    private var lastComputeNs = 0L
    private var cached: Map<String, Any?> = emptyMap()
    private var gapResets = 0L

    private var holdStartNs = 0L
    private var holdLagMs = -1
    private var holdFrames = 0

    /** 喂入自检:总 capture 次数/最近喂入时间(只读)。 */
    @Volatile
    private var captureCalls: Long = 0L
    @Volatile
    private var lastFeedNs: Long = 0L

    /**
     * 音频线程入口：把 delegate 实际消费的一段 PCM 下混进该 controller 的环形缓冲。
     *
     * @param key 流的身份（用 controller 实例），主播放/预览互不污染
     * @param offset/length 相对 buffer 的绝对字节区间
     */
    fun capture(
        key: Any,
        buffer: ByteBuffer,
        offset: Int,
        length: Int,
        sampleRate: Int,
        channels: Int,
        bytesPerFrame: Int,
        pcmFloat: Boolean,
        ptsUs: Long = Long.MIN_VALUE,
        requestedBytes: Int = length,
    ) {
        if (!enabled || sampleRate <= 0 || channels <= 0 || bytesPerFrame <= 0 || length <= 0) return
        val limit = buffer.limit()
        val start = offset.coerceIn(0, limit)
        val frames = min(length, limit - start) / bytesPerFrame
        if (frames <= 0) return

        val bb = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val now = System.nanoTime()
        captureCalls += 1L
        lastFeedNs = now
        synchronized(lock) {
            var ring = rings[key]
            if (ring == null || ring.sampleRate != sampleRate) {
                ring = Ring(sampleRate)
                rings[key] = ring
                trimStreamsLocked()
            }
            // 停写/切候选/换播放器造成的时间断层：清空，避免拿旧内容做假相关。
            if (ring.lastCaptureNs != 0L && (now - ring.lastCaptureNs) / 1_000_000L > GAP_RESET_MS) {
                ring.write = 0
                ring.count = 0
                gapResets += 1L
                holdStartNs = 0L
                holdLagMs = -1
                holdFrames = 0
            }
            val data = ring.data
            val cap = data.size
            var w = ring.write
            var c = ring.count
            var pos = start
            for (f in 0 until frames) {
                var acc = 0.0f
                if (pcmFloat) {
                    var p = pos
                    for (ch in 0 until channels) {
                        acc += bb.getFloat(p)
                        p += 4
                    }
                } else {
                    var p = pos
                    for (ch in 0 until channels) {
                        acc += bb.getShort(p).toFloat()
                        p += 2
                    }
                }
                val v = if (pcmFloat) acc / channels else acc / channels / 32768.0f
                data[w] = v
                w += 1
                if (w == cap) w = 0
                if (c < cap) c += 1
                pos += bytesPerFrame
            }
            ring.write = w
            ring.count = c
            ring.frames += frames
            ring.lastCaptureNs = now
        }
        if (ptsUs != Long.MIN_VALUE) {
            PcmRefEchoProbe.feed(
                key, buffer, offset, length, sampleRate, channels, bytesPerFrame, pcmFloat, ptsUs,
                requestedFrames = requestedBytes / bytesPerFrame,
            )
        }
    }

    /**
     * 结果页/诊断接口：对**最近写入的那一路**做一次相关分析（250ms 内复用缓存）。
     *
     * 返回键：enabled/ready/peak/lagMs/corr2x/ratio/corr1s/median/holdMs/echoAlert/repeatAlert/
     * sources/gapResets/seconds。
     */
    fun snapshot(): Map<String, Any?> {
        if (!enabled) return linkedMapOf("enabled" to false, "ready" to false)
        val now = System.nanoTime()
        var copy: FloatArray? = null
        var sampleRate = 0
        var activeStreams = 0
        var gap = 0L
        var frames = 0L
        var seconds = 0.0

        synchronized(lock) {
            if (lastComputeNs != 0L &&
                (now - lastComputeNs) / 1_000_000L < MIN_COMPUTE_INTERVAL_MS &&
                cached.isNotEmpty()
            ) {
                return cached
            }
            val ring = rings.values.maxByOrNull { it.lastCaptureNs }
            val need = (sampleRateOf(ring) * (HISTORY_MS + WINDOW_MS) / 1000)
            if (ring == null || ring.count < need || need <= 0) {
                lastComputeNs = now
                cached = linkedMapOf(
                    "enabled" to true,
                    "ready" to false,
                    "seconds" to (if (ring != null && ring.sampleRate > 0) {
                        ring.count.toDouble() / ring.sampleRate
                    } else {
                        0.0
                    }),
                    "sources" to activeStreamsLocked(now),
                    "gapResets" to gapResets,
                    "fedFrames" to (ring?.frames ?: 0L),
                    "fedAgeMs" to fedAgeMsLocked(now),
                    "captureCalls" to captureCalls,
                )
                return cached
            }
            val want = min(ring.count, ring.sampleRate * (HISTORY_MS + WINDOW_MS) / 1000)
            val data = ring.data
            val out = FloatArray(want)
            var idx = ring.write - want
            if (idx < 0) idx += data.size
            for (i in 0 until want) {
                out[i] = data[idx]
                idx += 1
                if (idx == data.size) idx = 0
            }
            copy = out
            sampleRate = ring.sampleRate
            activeStreams = activeStreamsLocked(now)
            gap = gapResets
            frames = ring.frames
            seconds = ring.count.toDouble() / ring.sampleRate
            lastComputeNs = now
        }

        val reading = analyzeMono(copy!!, sampleRate)
        val ratio = when {
            reading.corr2x.isNaN() -> Double.NaN
            abs(reading.corr2x) <= 0.01 -> 99.0
            else -> reading.peak / abs(reading.corr2x)
        }
        synchronized(lock) {
            val echoLike = reading.peak >= ECHO_THRESHOLD && ratio >= ECHO_RATIO_THRESHOLD
            if (echoLike) {
                if (holdLagMs < 0 || abs(reading.lagMs - holdLagMs) <= 5) {
                    if (holdStartNs == 0L) holdStartNs = now
                    holdLagMs = reading.lagMs
                    holdFrames += 1
                } else {
                    holdStartNs = now
                    holdLagMs = reading.lagMs
                    holdFrames = 1
                }
            } else {
                holdStartNs = 0L
                holdLagMs = -1
                holdFrames = 0
            }
            val holdMs = if (holdStartNs == 0L) 0L else (now - holdStartNs) / 1_000_000L
            val echoAlert = echoLike && holdMs >= ECHO_HOLD_MS
            val repeatAlert = !reading.corr1s.isNaN() && reading.corr1s >= REPEAT_THRESHOLD
            cached = linkedMapOf(
                "enabled" to true,
                "ready" to reading.ready,
                "peak" to reading.peak,
                "lagMs" to reading.lagMs,
                "corr2x" to reading.corr2x,
                "ratio" to ratio,
                "corr1s" to reading.corr1s,
                "median" to reading.median,
                "holdMs" to holdMs,
                "holdFrames" to holdFrames,
                "echoAlert" to echoAlert,
                "repeatAlert" to repeatAlert,
                "sources" to activeStreams,
                "gapResets" to gap,
                "frames" to frames,
                "fedFrames" to frames,
                "fedAgeMs" to fedAgeMsLocked(now),
                "captureCalls" to captureCalls,
                "seconds" to seconds,
                "windowMs" to WINDOW_MS,
                "minLagMs" to MIN_LAG_MS,
                "maxLagMs" to MAX_LAG_MS,
                "threshold" to ECHO_THRESHOLD,
            )
            return cached
        }
    }

    /**
     * 换播放器/换格式/切候选时清空该流：下一次采样从干净缓冲开始，
     * 避免上一候选的尾巴污染本候选的峰值。
     */
    fun resetStream(key: Any) {
        synchronized(lock) {
            rings.remove(key)
            lastComputeNs = 0L
            cached = emptyMap()
            holdStartNs = 0L
            holdLagMs = -1
            holdFrames = 0
            if (rings.isEmpty()) gapResets = 0L
        }
    }

    /** 单测隔离。 */
    internal fun resetForTest() {
        synchronized(lock) {
            rings.clear()
            lastComputeNs = 0L
            cached = emptyMap()
            gapResets = 0L
            holdStartNs = 0L
            holdLagMs = -1
            holdFrames = 0
        }
    }

    /**
     * 纯算法：对 [samples]（单声道，[-1,1]）做当前窗 vs 过去窗的归一化互相关。
     *
     * 搜索 20~300ms（先 5ms 粗扫，再在峰值 ±4ms 内 1ms 精修），同时算 2×lag 与 1s 处的相关。
     * 不做任何分配以外的副作用；JVM 单测直接调用。
     */
    internal fun analyzeMono(samples: FloatArray, sampleRate: Int): EchoReading {
        val window = max(1, sampleRate * WINDOW_MS / 1000)
        val size = samples.size
        if (sampleRate <= 0 || size < window + sampleRate) {
            return EchoReading(0.0, -1, Double.NaN, Double.NaN, 0.0, false)
        }
        val aStart = size - window
        var sa = 0.0
        var saa = 0.0
        for (i in 0 until window) {
            val v = samples[aStart + i].toDouble()
            sa += v
            saa += v * v
        }
        val meanA = sa / window
        val varA = saa - sa * sa / window
        if (varA <= 1e-12) {
            return EchoReading(0.0, -1, Double.NaN, Double.NaN, 0.0, false)
        }
        val minLag = max(1, sampleRate * MIN_LAG_MS / 1000)
        val maxLag = min(sampleRate * MAX_LAG_MS / 1000, aStart)
        if (maxLag < minLag) {
            return EchoReading(0.0, -1, Double.NaN, Double.NaN, 0.0, false)
        }
        val step = max(1, sampleRate * COARSE_STEP_MS / 1000)
        val coarse = ArrayList<Double>(maxLag / step + 2)
        // 取正向 r 的峰值：等幅同相叠加 r(d)≈0.5；反相叠加会让 r(d) 变负，
        // 这种情况在面板上会以 corr1s/duplicate 的另一侧证据呈现，不在此处误判成回声。
        var best = -2.0
        var bestLag = minLag
        var lag = minLag
        while (lag <= maxLag) {
            val r = corrAt(samples, aStart, window, lag, meanA, varA)
            coarse.add(r)
            if (r > best) {
                best = r
                bestLag = lag
            }
            lag += step
        }
        val refineLo = max(minLag, bestLag - step + 1)
        val refineHi = min(maxLag, bestLag + step - 1)
        for (l in refineLo..refineHi) {
            val r = corrAt(samples, aStart, window, l, meanA, varA)
            if (r > best) {
                best = r
                bestLag = l
            }
        }
        val lag2 = bestLag * 2
        val corr2x = if (aStart - lag2 >= 0) {
            corrAt(samples, aStart, window, lag2, meanA, varA)
        } else {
            Double.NaN
        }
        val lag1s = sampleRate
        val corr1s = if (aStart - lag1s >= 0) {
            corrAt(samples, aStart, window, lag1s, meanA, varA)
        } else {
            Double.NaN
        }
        coarse.sort()
        val median = coarse[coarse.size / 2]
        return EchoReading(
            peak = best.coerceIn(0.0, 1.0),
            lagMs = (bestLag * 1000.0 / sampleRate).toInt(),
            corr2x = corr2x,
            corr1s = corr1s,
            median = median,
            ready = true,
        )
    }

    private fun corrAt(
        samples: FloatArray,
        aStart: Int,
        n: Int,
        lag: Int,
        meanA: Double,
        varA: Double,
    ): Double {
        val bStart = aStart - lag
        var sb = 0.0
        var sbb = 0.0
        var cross = 0.0
        for (i in 0 until n) {
            val b = samples[bStart + i].toDouble()
            sb += b
            sbb += b * b
            cross += samples[aStart + i].toDouble() * b
        }
        val meanB = sb / n
        val varB = sbb - sb * sb / n
        if (varB <= 1e-12) return 0.0
        val r = (cross - n * meanA * meanB) / sqrt(varA * varB)
        return r.coerceIn(-1.0, 1.0)
    }

    private fun sampleRateOf(ring: Ring?): Int = ring?.sampleRate ?: 0

    private fun fedAgeMsLocked(now: Long): Long {
        val last = rings.values.maxOfOrNull { it.lastCaptureNs } ?: 0L
        return if (last <= 0L) Long.MAX_VALUE else (now - last) / 1_000_000L
    }

    private fun activeStreamsLocked(now: Long): Int =
        rings.values.count { (now - it.lastCaptureNs) / 1_000_000L < 1_000L }

    private fun trimStreamsLocked() {
        while (rings.size > MAX_STREAMS) {
            val oldest = rings.entries.minByOrNull { it.value.lastCaptureNs } ?: break
            rings.remove(oldest.key)
        }
    }
}
