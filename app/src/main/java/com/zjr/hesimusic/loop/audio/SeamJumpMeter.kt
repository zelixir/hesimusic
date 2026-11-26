package com.zjr.hesimusic.loop.audio

import android.util.Log
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * issue 00035 接缝层新指标：**接缝剖面（SeamProfile）**——每次 B→A 跳变算一组数，
 * 只观测、不改播放路径、不丢弃/中止任何数据。
 *
 * 为什么现有指标看不见：
 * - audibleCount / 系统账本 / duplicateWrite 都是"写入层"的量，候选 #1 与 #3 完全相同；
 * - PCM 互相关是"整段统计"，回声被平均掉。
 * 候选相关差异只可能出在**接缝这一次跳变的局部形态**：A/B 落在什么段落、
 * 跳变瞬间补了多少/漏了多少样本、跳变后的 0.6s 里有没有"同一段错开 d 的副本"。
 *
 * 每个接缝产出：
 * 1. ptsGapUs：期望 pts（上一块 pts+时长+引擎应跳量）与实际 pts 的差 → 时间轴缺口；
 * 2. clickPre/clickPost：接缝前/后各 20ms 的二阶差分峰值 / 该窗 RMS（样本级不连续度）；
 * 3. rmsPreDb/rmsPostDb：接缝前后各 100ms 的能量 → 解释"#3 落在满编段、#1 落在安静段"；
 * 4. wrapSim/wrapSimLagMs：前 100ms 与跳变后 100ms 的归一化相关（接缝把同一段又放一遍 → ≈1）；
 * 5. echoPeak/echoLagMs：跳变后 600ms 内的自相关峰（20~300ms）。两路等幅叠加的理论上界
 *    是 0.5（g/(1+g²)），不是 0.7 —— 与 [PcmEchoProbe] 的整段统计互补：这里只看接缝之后，
 *    因此"只在接缝后出现几秒的副本"不会被整段平均掉；
 * 6. periodMs：相邻两次接缝之间的实际帧数/时长（应等于 B−A）。
 *
 * 采集在音频/加载线程只做单声道下混 + 环形写（每次一个 buffer，开销 O(frames)）；
 * 计算只在接缝后 600ms 触发一次（每圈一次，量级 <1ms）。
 * 默认 enabled=false，只在 debug 源集打开（release 不编译 debug 源集）。
 */
object SeamJumpMeter {

    /** 仅 debug 打开；关闭时音频线程只有一次 volatile 读。 */
    @Volatile
    var enabled: Boolean = false

    const val PRE_MS: Int = 150
    const val POST_MS: Int = 600
    const val CLICK_MS: Int = 20
    const val SIM_MS: Int = 100
    const val ECHO_WINDOW_MS: Int = 100
    const val MIN_LAG_MS: Int = 20
    const val MAX_LAG_MS: Int = 300

    /** 两路等幅叠加的理论上界 ≈0.5；留余量取 0.35。 */
    const val ECHO_THRESHOLD: Double = 0.35
    /** click = |Δ²|峰值 / 邻域 |Δ²| RMS；稳态音乐 3~5，硬切 ≥10。 */
    const val CLICK_THRESHOLD: Double = 8.0

    /** click 的自归一化邻域（接缝前后各 200ms）。 */
    const val CLICK_CTX_MS: Int = 200
    /** 前 100ms 与后 100ms 相似到这个程度 = 接缝把同一段又放了一遍。 */
    const val WRAP_SIM_THRESHOLD: Double = 0.8
    /** 时间轴缺口（|期望−实际|）超过 30ms 视为异常。 */
    const val GAP_THRESHOLD_US: Long = 30_000L
    /** 接缝前后能量差超过 12dB = 试听段落切换极不连续（候选相关差异的直接读数）。 */
    const val LEVEL_THRESHOLD_DB: Double = 12.0

    private const val DECIM = 8
    private const val MAX_STREAMS = 4
    private const val HISTORY = 4

    private class Stream(val key: Any, val sampleRate: Int, val channels: Int) {
        val cap: Int = Integer.highestOneBit(max(1, sampleRate * 2 - 1)) shl 1
        val ring = FloatArray(cap)
        var write = 0
        var total = 0L
        var lastPtsUs = Long.MIN_VALUE
        var lastFrames = 0
        var lastSource: String? = null
        var seamIndex = -1L
        var seamPrevIndex = -1L
        var seamExpectedJumpUs = 0L
        var seamPtsActualUs = 0L
        var seamPtsExpectedUs = 0L
        var seamSource = ""
        var seamCount = 0L
        var lastSeamAtMs = 0L
        var lastEvaluatedAtMs = 0L
        var lastRecord: Map<String, Any?>? = null
    }

    private class SeamRecord(
        val ptsGapUs: Long,
        val clickPre: Double,
        val clickPost: Double,
        val rmsPreDb: Double,
        val rmsPostDb: Double,
        val wrapSim: Double,
        val wrapSimLagMs: Int,
        val echoPeak: Double,
        val echoLagMs: Int,
        val periodMs: Long,
        val source: String,
        val atMs: Long,
    ) {
        fun toMap(): Map<String, Any?> = linkedMapOf(
            "atMs" to atMs,
            "source" to source,
            "ptsGapMs" to ptsGapUs / 1000L,
            "clickPre" to round3(clickPre),
            "clickPost" to round3(clickPost),
            "rmsPreDb" to round1(rmsPreDb),
            "rmsPostDb" to round1(rmsPostDb),
            "wrapSim" to round3(wrapSim),
            "wrapSimLagMs" to wrapSimLagMs,
            "echoPeak" to round3(echoPeak),
            "echoLagMs" to echoLagMs,
            "periodMs" to periodMs,
            "alerts" to alerts(),
        )

        fun alerts(): List<String> {
            val out = ArrayList<String>(4)
            if (abs(ptsGapUs) > GAP_THRESHOLD_US) out.add("seamPtsGap")
            if (max(clickPre, clickPost) >= CLICK_THRESHOLD) out.add("seamClick")
            if (echoPeak >= ECHO_THRESHOLD) out.add("seamEcho@" + echoLagMs + "ms")
            if (wrapSim >= WRAP_SIM_THRESHOLD) out.add("seamWrapReplay")
            if (abs(rmsPreDb - rmsPostDb) >= LEVEL_THRESHOLD_DB) out.add("seamLevelJump")
            return out
        }
    }

    private val lock = Any()
    private val streams = LinkedHashMap<Any, Stream>()
    private val history = ArrayDeque<Map<String, Any?>>()
    private var lastStreamAtMs = 0L
    private var alertCount = 0L

    /**
     * 音频/加载线程入口（M3′ sink 与 SOURCE 核共用）。
     *
     * @param key 流身份（sink 或核实例），主播放/预览不互相污染
     * @param expectedJumpUs 跳变处 pts 的**应有**位移（SOURCE 的时间轴连续 = 0；
     *        M3′ 重放按媒体时间回跳 = −(B−A)）
     * @param seamAtStart true = 本块**开头**就是 B→A（M3′ 第一块重放）
     * @param seamAtEnd   true = 本块**结尾**才越过 B（SOURCE 读块跨 B）
     */
    fun onBuffer(
        key: Any,
        buffer: ByteBuffer,
        sampleRate: Int,
        channels: Int,
        bytesPerFrame: Int,
        ptsUs: Long,
        source: String,
        expectedJumpUs: Long,
        seamAtStart: Boolean,
        seamAtEnd: Boolean,
    ) {
        if (!enabled) return
        if (sampleRate <= 0 || channels <= 0 || bytesPerFrame != channels * 2) return
        val dup = buffer.duplicate()
        appendLocked(key, null, dup, dup.position(), dup.limit(), sampleRate, channels,
            bytesPerFrame, ptsUs, source, expectedJumpUs, seamAtStart, seamAtEnd)
    }

    /** SOURCE 数据源 reads（手头已经是 ByteArray，避免再拷一次）。 */
    fun onBytes(
        key: Any,
        data: ByteArray,
        frames: Int,
        sampleRate: Int,
        channels: Int,
        bytesPerFrame: Int,
        ptsUs: Long,
        source: String,
        expectedJumpUs: Long,
        seamAtStart: Boolean,
        seamAtEnd: Boolean,
    ) {
        if (!enabled) return
        if (sampleRate <= 0 || channels <= 0 || bytesPerFrame != channels * 2) return
        if (frames <= 0 || data.size < frames * bytesPerFrame) return
        appendLocked(key, data, null, 0, frames * bytesPerFrame, sampleRate, channels,
            bytesPerFrame, ptsUs, source, expectedJumpUs, seamAtStart, seamAtEnd)
    }

    private fun appendLocked(
        key: Any,
        data: ByteArray?,
        buffer: ByteBuffer?,
        startByte: Int,
        endByte: Int,
        sampleRate: Int,
        channels: Int,
        bytesPerFrame: Int,
        ptsUs: Long,
        source: String,
        expectedJumpUs: Long,
        seamAtStart: Boolean,
        seamAtEnd: Boolean,
    ) {
        val frames = (endByte - startByte) / bytesPerFrame
        if (frames <= 0) return
        synchronized(lock) {
            var st = streams[key]
            if (st == null || st.sampleRate != sampleRate || st.channels != channels) {
                st = Stream(key, sampleRate, channels)
                streams[key] = st
                trimStreamsLocked()
            }
            val now = System.currentTimeMillis()
            lastStreamAtMs = now
            val ring = st.ring
            val cap = st.cap
            var w = st.write
            var p = startByte
            for (f in 0 until frames) {
                var acc = 0
                for (ch in 0 until channels) {
                    val lo = if (data != null) data[p].toInt() and 0xff
                    else buffer!!.get(p).toInt() and 0xff
                    val hi = if (data != null) data[p + 1].toInt()
                    else buffer!!.get(p + 1).toInt()
                    acc += (hi shl 8) or lo
                    p += 2
                }
                ring[w] = acc / (channels * 32768.0f)
                w += 1
                if (w == cap) w = 0
                p += bytesPerFrame - channels * 2
            }
            val before = st.total
            st.total += frames
            st.write = w

            // 时间轴缺口：只在接缝处算（期望 = 上块 pts + 上块时长 + 引擎应有的跳变量）。
            val isSeam = seamAtStart || seamAtEnd
            if (isSeam && st.lastPtsUs != Long.MIN_VALUE) {
                val expected = st.lastPtsUs + st.lastFrames * 1_000_000L / sampleRate + expectedJumpUs
                st.seamPtsActualUs = ptsUs
                st.seamPtsExpectedUs = expected
            } else if (isSeam) {
                st.seamPtsActualUs = 0L
                st.seamPtsExpectedUs = 0L
            }
            st.lastPtsUs = ptsUs
            st.lastFrames = frames
            st.lastSource = source

            if (seamAtStart) markSeamLocked(st, before, expectedJumpUs, source, now)
            if (seamAtEnd) markSeamLocked(st, st.total, expectedJumpUs, source, now)

            val seam = st.seamIndex
            if (seam >= 0L && st.total >= seam + postSamples(sampleRate)) {
                evaluateLocked(st, seam, sampleRate)
                st.seamIndex = -1L
            }
        }
    }

    private fun markSeamLocked(st: Stream, atIndex: Long, expectedJumpUs: Long, source: String, now: Long) {
        st.seamPrevIndex = if (st.seamIndex >= 0L) st.seamPrevIndex else st.seamPrevIndex
        st.seamIndex = atIndex
        st.seamExpectedJumpUs = expectedJumpUs
        st.seamSource = source
        st.seamCount += 1L
        st.lastSeamAtMs = now
    }

    private fun evaluateLocked(st: Stream, seam: Long, sampleRate: Int) {
        val preN = min(sampleRate * PRE_MS / 1000, (seam).toInt().coerceAtLeast(0))
        val postN = sampleRate * POST_MS / 1000
        if (preN < sampleRate * CLICK_MS / 2000) return // 前段太短（刚起播），本轮不算
        val clickN = sampleRate * CLICK_MS / 1000
        val simN = min(sampleRate * SIM_MS / 1000, preN)

        val clickPre = clickScore(st, seam - clickN, seam)
        val clickPost = clickScore(st, seam, seam + clickN)
        val rmsPre = rmsDb(st, seam - simN, seam)
        val rmsPost = rmsDb(st, seam, seam + simN)
        val wrapSim = corr(st, seam - simN, seam, seam, simN)
        val (wrapLag, wrapBest) = bestWrapLag(st, seam, simN, postN)
        val (echoLag, echoPeak) = echoPeak(st, seam, sampleRate, postN)

        val ptsGap = if (st.seamPtsExpectedUs != 0L || st.seamPtsActualUs != 0L) {
            st.seamPtsActualUs - st.seamPtsExpectedUs
        } else {
            0L
        }
        val periodMs = if (st.seamPrevIndex >= 0L && seam > st.seamPrevIndex) {
            (seam - st.seamPrevIndex) * 1000L / sampleRate
        } else {
            0L
        }
        st.seamPrevIndex = seam
        st.lastEvaluatedAtMs = System.currentTimeMillis()

        val record = SeamRecord(
            ptsGapUs = ptsGap,
            clickPre = clickPre,
            clickPost = clickPost,
            rmsPreDb = rmsPre,
            rmsPostDb = rmsPost,
            wrapSim = wrapBest,
            wrapSimLagMs = wrapLag,
            echoPeak = echoPeak,
            echoLagMs = echoLag,
            periodMs = periodMs,
            source = st.seamSource,
            atMs = st.lastEvaluatedAtMs,
        )
        val map = record.toMap()
        st.lastRecord = map
        val alerts = record.alerts()
        if (alerts.isNotEmpty()) {
            alertCount += 1L
            history.addLast(map)
            while (history.size > HISTORY) history.removeFirst()
        }
        runCatching {
            Log.i(
                "LoopSeam",
                "seam#" + st.seamCount + " src=" + st.seamSource +
                    " ptsGap=" + (ptsGap / 1000L) + "ms" +
                    " click=" + round3(clickPre) + "/" + round3(clickPost) +
                    " rms=" + round1(rmsPre) + "/" + round1(rmsPost) + "dB" +
                    " wrapSim=" + round3(wrapBest) + "@" + wrapLag + "ms" +
                    " echo=" + round3(echoPeak) + "@" + echoLag + "ms" +
                    " period=" + periodMs + "ms" +
                    if (alerts.isEmpty()) "" else " ALERT " + alerts.joinToString(","),
            )
        }
    }

    private fun slot(st: Stream, index: Long): Float =
        st.ring[((st.write + (index - st.total)).toInt()) and (st.cap - 1)]

    /**
     * 样本级不连续度：接缝 ±20ms 内 |Δ²| 峰值 / **同一 200ms 邻域的 |Δ²| RMS**。
     *
     * 不用"除以波形 RMS"：音乐的高频成分本身就让 Δ² 有 1~3 的量级（8k/44.1k 都一样），
     * 除以波形 RMS 会把"正常明亮的段落"误判成 click。除以邻域 Δ² 的 RMS 是自归一化的：
     * 稳态音乐 ≈3~5，真正的阶跃硬切 ≥10（阶跃 0.5 在安静段可到 100+）。
     */
    private fun clickScore(st: Stream, from: Long, to: Long): Double {
        if (to - from < 2L) return 0.0
        val lo = max(from, st.total - st.cap + 2L)
        var peak = 0.0
        for (i in (lo + 2L)..to) {
            val a = abs(d2(st, i).toDouble())
            if (a > peak) peak = a
        }
        val ctxN = st.sampleRate * CLICK_CTX_MS / 1000
        val ctxLo = max(lo - ctxN.toLong(), st.total - st.cap + 2L)
        val ctxHi = min(to + ctxN.toLong(), st.total)
        if (ctxHi - ctxLo < 8L) return 0.0
        var acc = 0.0
        var n = 0
        var i = ctxLo + 2L
        while (i <= ctxHi) {
            val d = d2(st, i).toDouble()
            acc += d * d
            n += 1
            i += 1
        }
        if (n <= 0) return 0.0
        val base = sqrt(acc / n)
        return peak / max(1e-6, base)
    }

    private fun d2(st: Stream, i: Long): Float = slot(st, i) - 2f * slot(st, i - 1) + slot(st, i - 2)

    private fun rms(st: Stream, from: Long, to: Long): Double {
        if (to <= from) return 0.0
        val lo = max(from, st.total - st.cap)
        var acc = 0.0
        for (i in lo until to) {
            val v = slot(st, i).toDouble()
            acc += v * v
        }
        return sqrt(acc / (to - lo).coerceAtLeast(1L))
    }

    private fun rmsDb(st: Stream, from: Long, to: Long): Double =
        20.0 * log10(max(1e-9, rms(st, from, to)))

    /** Pearson 相关：A=[aStart,aStart+n) 与 B=[bStart,bStart+n)。 */
    private fun corr(st: Stream, aStart: Long, aEnd: Long, bStart: Long, n: Int): Double {
        val aLo = max(aStart, st.total - st.cap)
        if (aEnd - aLo < n || st.total - bStart < n) return 0.0
        var sa = 0.0
        var sb = 0.0
        var saa = 0.0
        var sbb = 0.0
        var sab = 0.0
        for (i in 0 until n) {
            val a = slot(st, aLo + i).toDouble()
            val b = slot(st, bStart + i).toDouble()
            sa += a; sb += b; saa += a * a; sbb += b * b; sab += a * b
        }
        val va = saa - sa * sa / n
        val vb = sbb - sb * sb / n
        if (va <= 1e-12 || vb <= 1e-12) return 0.0
        return ((sab - sa * sb / n) / sqrt(va * vb)).coerceIn(-1.0, 1.0)
    }

    /** 跳变前的 100ms 是否在跳变后的 0~500ms 里又出现（同一段被再放一遍）。 */
    private fun bestWrapLag(st: Stream, seam: Long, n: Int, postN: Int): Pair<Int, Double> {
        val maxLag = (postN - n).coerceAtLeast(0)
        if (maxLag <= 0) return 0 to 0.0
        val step = max(1, st.sampleRate / 200) // 5ms 粗扫
        var bestLag = 0
        var best = -2.0
        var lag = 0
        while (lag <= maxLag) {
            val r = corr(st, seam - n, seam, seam + lag, n)
            if (r > best) { best = r; bestLag = lag }
            lag += step
        }
        var refineLag = bestLag
        for (l in max(0, bestLag - step + 1)..min(maxLag, bestLag + step - 1)) {
            val r = corr(st, seam - n, seam, seam + l, n)
            if (r > best) { best = r; refineLag = l }
        }
        return (refineLag * 1000 / st.sampleRate) to best
    }

    /**
     * 跳变后 600ms 的**标准归一化自相关**峰（lag 20~300ms）。
     *
     * 为什么用"整窗 ACF"而不是"100ms 小窗"：小窗在 lag < 窗长时两个窗采样互相重叠
     * （lag=20ms/窗=100ms 重叠 80%），随机内容也会给出 ≈0.8 的相关 → 必然误报。
     * 这里 r(l)=Σ(x[i]-m)(x[i+l]-m)/((N-l)·var)，每对样本只计一次：
     * 白噪声的 σ≈1/sqrt(N-l)（44.1k/600ms 时 ≈0.02），而"同一段错开 d 叠加"的理论值
     * 是 g/(1+g²)（等幅 ≈0.5），两者差一个数量级，阈值才站得住。
     * 为控制开销先 ×8 抽取（Box 低通），单次接缝约 4M 次乘加，一圈一次。
     */
    private fun echoPeak(st: Stream, seam: Long, sampleRate: Int, postN: Int): Pair<Int, Double> {
        val n = postN / DECIM
        if (n <= 8) return 0 to 0.0
        val x = FloatArray(n)
        for (i in 0 until n) {
            var acc = 0.0
            for (k in 0 until DECIM) acc += slot(st, seam + (i * DECIM + k).toLong())
            x[i] = (acc / DECIM).toFloat()
        }
        var mean = 0.0
        for (i in 0 until n) mean += x[i]
        mean /= n
        var variance = 0.0
        for (i in 0 until n) {
            val d = x[i] - mean
            variance += d * d
        }
        variance /= n
        if (variance <= 1e-12) return 0 to 0.0
        val dsr = sampleRate / DECIM
        val minLag = max(1, dsr * MIN_LAG_MS / 1000)
        val maxLag = min(dsr * MAX_LAG_MS / 1000, n - 1)
        if (maxLag <= minLag) return 0 to 0.0
        var best = -2.0
        var bestLag = minLag
        for (l in minLag..maxLag) {
            var acc = 0.0
            val count = n - l
            for (i in 0 until count) {
                acc += (x[i] - mean) * (x[i + l] - mean)
            }
            val r = acc / (count * variance)
            if (r > best) { best = r; bestLag = l }
        }
        return (bestLag * 1000 / dsr) to best.coerceIn(-1.0, 1.0)
    }

    private fun postSamples(sampleRate: Int): Int = sampleRate * POST_MS / 1000

    private fun trimStreamsLocked() {
        while (streams.size > MAX_STREAMS) {
            val oldest = streams.values.minByOrNull { max(it.lastSeamAtMs, it.lastEvaluatedAtMs) } ?: break
            streams.remove(oldest.key)
        }
    }

    /** 结果页实时面板/诊断接口。 */
    fun snapshot(): Map<String, Any?> {
        if (!enabled) return linkedMapOf("enabled" to false)
        synchronized(lock) {
            val active = streams.values.maxByOrNull { max(it.lastSeamAtMs, it.lastEvaluatedAtMs) }
            val record = active?.lastRecord
            return linkedMapOf(
                "enabled" to true,
                "ready" to (record != null),
                "seamCount" to (active?.seamCount ?: 0L),
                "alertCount" to alertCount,
                "lastSeamAgoMs" to if (active == null || active.lastSeamAtMs == 0L) -1L
                    else (System.currentTimeMillis() - active.lastSeamAtMs),
                "profile" to record,
                "history" to history.toList(),
                "preMs" to PRE_MS,
                "postMs" to POST_MS,
                "echoThreshold" to ECHO_THRESHOLD,
                "clickThreshold" to CLICK_THRESHOLD,
            )
        }
    }

    /** 单测隔离。 */
    internal fun resetForTest() {
        synchronized(lock) {
            streams.clear()
            history.clear()
            lastStreamAtMs = 0L
            alertCount = 0L
        }
    }

    private fun round3(v: Double): Double = Math.round(v * 1000.0) / 1000.0

    private fun round1(v: Double): Double = Math.round(v * 10.0) / 10.0
}
