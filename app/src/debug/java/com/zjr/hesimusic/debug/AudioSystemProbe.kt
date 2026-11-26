package com.zjr.hesimusic.debug

import android.content.Context
import android.media.AudioManager
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.audiofx.AudioEffect
import android.os.Build
import android.util.Log
import com.zjr.hesimusic.loop.audio.AudioSinkRegistry
import com.zjr.hesimusic.loop.audio.DebugAudioSink
import com.zjr.hesimusic.loop.audio.LoopAudioController
import java.lang.reflect.Field
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * issue 00035 系统/效果层新指标：输出双账本（供给 vs 消费）。
 *
 * 为什么需要它：此前所有指标（audibleCount / 系统账本 / dup 指纹 / 接缝 PCM / 整段互相关）
 * 都只覆盖"我们的 sink 写入"。用户听到的叠加若真实存在且候选相关，只可能是两种之一：
 *
 *   A. 我们写进去的音频多于实时 —— 叠加发生在 sink 之上（引擎/数据源重复供给）；
 *   B. 音频轨消费的比我们写入的多，或音频轨欠载后被下游重放 —— 叠加发生在
 *      AudioTrack / AudioFlinger 混音 / 会话效果 / 全局效果（MiSound、Dolby）/ HAL。
 *
 * 本探针每 200ms 同时读两侧数字（公共 API，只读，不改播放路径）：
 *   供给侧 = 已注册 sink 的累计写帧（AudioSinkRegistry.stats）
 *   消费侧 = AudioTrack 播放头 / getTimestamp().framePosition + getUnderrunCount()
 *
 * 换算成毫秒与墙钟比较：供给超额=+A，消费超额=+B，缓冲深度=head-write。
 * 候选 #1 / #3 只要听感不同，A 或 B 至少有一个窗口偏离；两者全程一致
 * 即可判定"叠加不在这两层"（见 docs/audio-system-probe.md）。
 *
 * 每 1~2s 快照系统/效果事实：本会话 AudioTrack 的采样率/会话号/缓冲、混音输出采样率
 * （PROPERTY_OUTPUT_SAMPLE_RATE）、输出设备、AudioEffect 描述符（名称/implementor/uuid/
 * 插入模式），用于判断 44.1k→48k 的 SRC 在 app 内还是 AudioFlinger，以及是否有全局音效。
 *
 * 后台线程只在 debug 进程懒启动（200ms 一次）；release 不编译本文件。
 */
object AudioSystemProbe {

    private const val TAG = "LoopSys"
    private const val PERIOD_MS = 200L
    private const val HISTORY_MS = 5_000L
    private const val ANOMALY_MS = 80L

    private class Sample(
        val atMs: Long,
        val writeFrames: Long,
        val headFrames: Long,
        val underruns: Long,
        val rate: Int,
    )

    private class TrackRef(val track: AudioTrack, val sessionId: Int)

    @Volatile
    private var latest: Map<String, Any?> = emptyMap()

    private var started = false
    private var appContext: Context? = null
    private var executor: ScheduledExecutorService? = null
    private val lock = Any()

    private val samples = ArrayDeque<Sample>()
    private val prevWriteByOwner = HashMap<String, Long>()
    private var lastUnderruns = -1L
    private var underrunDelta = 0L
    private var lastUnderrunAtMs = 0L
    private var playingSinceMs = 0L
    private var lastLogMs = 0L
    private var anomalyLoggedAtMs = 0L

    private var cachedTrack: TrackRef? = null
    private var trackLookupAtMs = 0L
    private var cachedController: LoopAudioController? = null
    private var controllerLookupAtMs = 0L
    /** 按候选窗口累计的输出账本：同一组指标按 #1 / #3 分开记，便于直接对比。 */
    private class CandStat(var fingerprint: String) {
        var activeMs = 0L
        var underruns = 0L
        var maxBacklogMs = 0L
        var maxSupplyExcessMs = 0L
        var maxHeadExcessMs = 0L
        var maxEmptyWindows = 0
        var samples = 0L
        var bandBytes = 0L
        var budgetBytes = 0L
        var bandVerdict = "?"
        var degradeBase = -1L
        var degrades = 0L
    }

    private val candStats = LinkedHashMap<String, CandStat>()

    private var effectsAtMs = 0L
    private var effects: List<Map<String, Any?>> = emptyList()

    private var sysAtMs = 0L
    private var sysSnapshot: Map<String, Any?> = emptyMap()

    /** 由 debug 面板懒启动；重复调用无副作用。 */
    fun ensureStarted(context: Context) {
        synchronized(lock) {
            if (started) return
            started = true
            appContext = context.applicationContext
            val ex = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "loop-audio-sys-probe").apply { isDaemon = true }
            }
            executor = ex
            ex.scheduleWithFixedDelay({ runCatching { tick() } }, 0L, PERIOD_MS, TimeUnit.MILLISECONDS)
        }
    }

    fun snapshot(): Map<String, Any?> = latest

    // ------------------------------------------------------------------ 采样

    private fun tick() {
        val now = System.currentTimeMillis()
        val ctx = appContext ?: return
        val am = ctx.getSystemService(AudioManager::class.java)

        // 供给侧：逐 sink 累计写帧（注册表内的 Main/Preview 都算）。
        var writeTotal = 0L
        runCatching {
            AudioSinkRegistry.stats().forEach { row ->
                val frames = (row["frames"] as? Long) ?: return@forEach
                val key = (row["id"] as? Long).toString() + "/" + (row["owner"] as? String)
                val prev = prevWriteByOwner[key]
                if (prev != null && frames >= prev) writeTotal += frames - prev
                if (prev != null && frames < prev) writeTotal += frames
                prevWriteByOwner[key] = frames
            }
        }
        if (prevWriteByOwner.size > 32) prevWriteByOwner.clear()

        // 候选身份：从 sink 的 controller 读当前 A/B（同一首歌换候选时用来对账 #1 vs #3）。
        val ctrl = resolveController()

        // 消费侧：AudioTrack 播放头 + 欠载计数。
        val trackRef = resolveTrack(now)
        val track = trackRef?.track
        val trackRate = runCatching { track?.sampleRate ?: 0 }.getOrDefault(0)
        val head = readHeadFrames(track)
        val underruns = runCatching { track?.underrunCount?.toLong() ?: -1L }.getOrDefault(-1L)
        var undTick = 0L
        if (underruns >= 0L) {
            if (lastUnderruns >= 0L && underruns >= lastUnderruns) {
                undTick = underruns - lastUnderruns
                underrunDelta += undTick
                if (undTick > 0L) lastUnderrunAtMs = now
            }
            lastUnderruns = underruns
        }

        val rate = if (trackRate > 0) trackRate else 44_100
        synchronized(lock) {
            samples.addLast(Sample(now, writeTotal, head, underruns, rate))
            while (samples.size > 1 && now - samples.first().atMs > HISTORY_MS) samples.removeFirst()
        }

        val playing = (am?.isMusicActive == true) || underrunDelta > 0L && writeTotal > 0L
        if (playing && playingSinceMs == 0L) playingSinceMs = now
        if (!playing) playingSinceMs = 0L

        val window = windowStats()
        val settle = playingSinceMs > 0L && now - playingSinceMs > 1_500L
        val alerts = ArrayList<String>(4)
        if (settle && window.writeMs - window.elapsedMs > ANOMALY_MS) alerts.add("supplyExcess")
        if (settle && window.headMs - window.elapsedMs > ANOMALY_MS) alerts.add("headExcess")
        if (settle && now - lastUnderrunAtMs <= 3_000L && lastUnderrunAtMs > 0L) {
            alerts.add("underrun")
        }
        if (settle && window.emptySupplyWindows >= 2) alerts.add("supplyGap")
        if (settle && window.bufferMs < -400L) alerts.add("queueGrowing")

        if (now - effectsAtMs >= 2_000L) {
            effectsAtMs = now
            effects = runCatching { readEffects() }.getOrDefault(emptyList())
        }
        if (now - sysAtMs >= 1_000L || sysSnapshot.isEmpty()) {
            sysAtMs = now
            sysSnapshot = runCatching { readSystem(am, trackRef, trackRate) }.getOrDefault(emptyMap())
        }

        // 按候选窗口累计同一组输出账本：候选 #1 / #3 直接可比。
        val win = ctrl?.let { runCatching { it.tapWindow ?: it.window }.getOrNull() }
        var currentWindow: String? = null
        if (win != null && win.isValid()) {
            val tag = "A=" + win.loopStartUs / 1000L + "s B=" + win.loopEndUs / 1000L + "s"
            currentWindow = tag
            val st = candStats.getOrPut(tag) { CandStat(fingerprint(trackRef, trackRate)) }
            if (track != null && trackRate > 0) st.fingerprint = fingerprint(trackRef, trackRate)
            // 候选相关核心读数：窗口 PCM 字节 vs heap/6 预算 -> 环带 or 分块回退。
            if (ctrl != null) {
                val (sr, bpf) = controllerFormat(ctrl)
                val (band, budget, verdict) = bandVerdict(
                    win,
                    if (sr > 0) sr else trackRate,
                    if (bpf > 0) bpf else 4,
                )
                st.bandBytes = band
                st.budgetBytes = budget
                st.bandVerdict = verdict
                val dg = runCatching { ctrl.degradeCount }.getOrDefault(-1L)
                if (st.degradeBase < 0L && dg >= 0L) st.degradeBase = dg
                if (st.degradeBase >= 0L && dg >= st.degradeBase) st.degrades = dg - st.degradeBase
            }
            st.activeMs += PERIOD_MS
            st.underruns += undTick
            st.samples += 1L
            if (-window.bufferMs > st.maxBacklogMs) st.maxBacklogMs = -window.bufferMs
            if (window.writeMs - window.elapsedMs > st.maxSupplyExcessMs) {
                st.maxSupplyExcessMs = window.writeMs - window.elapsedMs
            }
            if (window.headMs - window.elapsedMs > st.maxHeadExcessMs) {
                st.maxHeadExcessMs = window.headMs - window.elapsedMs
            }
            if (window.emptySupplyWindows > st.maxEmptyWindows) {
                st.maxEmptyWindows = window.emptySupplyWindows
            }
        }
        val cands = candStats.entries.map { e ->
            linkedMapOf<String, Any?>(
                "window" to e.key,
                "bandBytes" to e.value.bandBytes,
                "budgetBytes" to e.value.budgetBytes,
                "bandVerdict" to e.value.bandVerdict,
                "degrades" to e.value.degrades,
                "activeMs" to e.value.activeMs,
                "underruns" to e.value.underruns,
                "maxBacklogMs" to e.value.maxBacklogMs,
                "maxSupplyExcessMs" to e.value.maxSupplyExcessMs,
                "maxHeadExcessMs" to e.value.maxHeadExcessMs,
                "maxEmptyWindows" to e.value.maxEmptyWindows,
                "fingerprint" to e.value.fingerprint,
            )
        }
        val distinct = candStats.values.map { it.fingerprint }.toSet().size
        if (distinct > 1) alerts.add("sessionChangedAcrossCandidates")
        if (candStats.values.any { it.bandVerdict.startsWith("FALLBACK") }) {
            alerts.add("candidateBandFallback")
        }
        if (candStats.size >= 2) {
            val unds = candStats.values.map { it.underruns }
            val sups = candStats.values.map { it.maxSupplyExcessMs }
            val verdicts = candStats.values.map { it.bandVerdict }.toSet().size
            val degs = candStats.values.map { it.degrades }
            val differ = verdicts > 1 ||
                (unds.maxOrNull() ?: 0L) != (unds.minOrNull() ?: 0L) ||
                (degs.maxOrNull() ?: 0L) != (degs.minOrNull() ?: 0L) ||
                ((sups.maxOrNull() ?: 0L) - (sups.minOrNull() ?: 0L)) > ANOMALY_MS
            if (differ) alerts.add("candidateDifference")
        }

        latest = linkedMapOf(
            "playing" to playing,
            "trackFound" to (track != null),
            "sessionId" to (trackRef?.sessionId ?: -1),
            "trackRate" to trackRate,
            "writeMs1s" to window.writeMs,
            "headMs1s" to window.headMs,
            "elapsedMs" to window.elapsedMs,
            "bufferMs" to window.bufferMs,
            "emptySupplyWindows" to window.emptySupplyWindows,
            "underruns" to underruns,
            "underrunDelta" to underrunDelta,
            "windowAms" to (ctrl?.let { runCatching { it.tapWindow ?: it.window }.getOrNull() }
                ?.let { it.loopStartUs / 1000L } ?: -1L),
            "windowBms" to (ctrl?.let { runCatching { it.tapWindow ?: it.window }.getOrNull() }
                ?.let { it.loopEndUs / 1000L } ?: -1L),
            "loopMs" to (ctrl?.let { runCatching { (it.tapWindow ?: it.window)?.lengthUs ?: 0L }.getOrDefault(0L) }
                ?.div(1000L) ?: -1L),
            "seams" to (ctrl?.let { runCatching { it.seamCount }.getOrDefault(-1L) } ?: -1L),
            "degrades" to (ctrl?.let { runCatching { it.degradeCount }.getOrDefault(-1L) } ?: -1L),
            "ctrlRate" to (ctrl?.let { runCatching { it.outputSampleRate }.getOrDefault(0) } ?: 0),
            "currentWindow" to currentWindow,
            "candidates" to cands,
            "distinctFingerprints" to distinct,
            "alerts" to alerts,
            "system" to sysSnapshot,
            "effects" to effects,
            "atMs" to now,
        )

        if (now - lastLogMs >= 1_000L) {
            lastLogMs = now
            runCatching {
                Log.i(
                    TAG,
                    "write1s=" + window.writeMs + "ms head1s=" + window.headMs +
                        "ms buf=" + window.bufferMs + "ms und=" + underruns +
                        "(+" + underrunDelta + ") track=" + trackRate +
                        " effects=" + effects.size + " cand=" + candLog(candStats) +
                        " alerts=" + alerts,
                )
            }
        }
        if (alerts.isNotEmpty() && now - anomalyLoggedAtMs >= 1_000L) {
            anomalyLoggedAtMs = now
            runCatching {
                Log.w(
                    TAG,
                    "ALERT " + alerts.joinToString(",") +
                        " write1s=" + window.writeMs + " head1s=" + window.headMs +
                        " buf=" + window.bufferMs + " empty=" + window.emptySupplyWindows +
                        " und+" + underrunDelta,
                )
            }
        }
    }

    private class Window(
        val elapsedMs: Long,
        val writeMs: Long,
        val headMs: Long,
        val bufferMs: Long,
        val emptySupplyWindows: Int,
    )

    private fun windowStats(): Window {
        synchronized(lock) {
            if (samples.size < 2) return Window(0L, 0L, 0L, 0L, 0)
            val first = samples.first()
            val last = samples.last()
            val elapsed = (last.atMs - first.atMs).coerceAtLeast(1L)
            val rate = if (last.rate > 0) last.rate else 44_100
            val writeMs = (last.writeFrames - first.writeFrames) * 1000L / rate
            val headMs = if (first.headFrames >= 0L && last.headFrames >= first.headFrames) {
                (last.headFrames - first.headFrames) * 1000L / rate
            } else {
                -1L
            }
            var empty = 0
            var prev: Sample? = null
            for (s in samples) {
                val p = prev
                if (p != null && s.writeFrames == p.writeFrames && s.atMs - p.atMs >= 100L) empty += 1
                prev = s
            }
            return Window(
                elapsed, writeMs, headMs,
                if (headMs >= 0L) headMs - writeMs else 0L,
                empty,
            )
        }
    }

    /**
     * 环路预算判定（与 RingBandSource.canUse 同口径）：窗口 PCM 字节 <= heap/6 才建环带，
     * 否则回退分块实现。窗口帧数按引擎口径 ceil(B*sr) - ceil(A*sr)。
     * 这是"候选相关"的直接读数：同一台设备上不同候选窗口大小不同，判定可能不同。
     */
    private fun bandVerdict(window: com.zjr.hesimusic.loop.LoopWindow, sampleRate: Int, bpf: Int): Triple<Long, Long, String> {
        if (sampleRate <= 0 || bpf <= 0 || !window.isValid()) return Triple(0L, 0L, "?")
        val aFrame = ((window.loopStartUs * sampleRate + 999_999L) / 1_000_000L)
        val bFrame = ((window.loopEndUs * sampleRate + 999_999L) / 1_000_000L)
        val frames = (bFrame - aFrame).coerceAtLeast(0L)
        val band = frames * bpf
        val heap = Runtime.getRuntime().maxMemory()
        val budget = heap / 6L
        return Triple(band, budget, if (band in 1 until budget) "BAND" else "FALLBACK(SIZE)")
    }

    private fun candLog(stats: Map<String, CandStat>): String =
        stats.entries.joinToString(";") { e ->
            e.key + " un=" + e.value.underruns + " sup=" + e.value.maxSupplyExcessMs +
                " hea=" + e.value.maxHeadExcessMs + " bk=" + e.value.maxBacklogMs
        }

    private fun fingerprint(trackRef: TrackRef?, trackRate: Int): String {
        val sys = sysSnapshot
        val t = trackRef?.track
        val route = (sys["outputDevices"] as? List<*>)?.joinToString("|") ?: "-"
        val fx = effects.joinToString("|") {
            (it["name"] as? String ?: "?") + ":" + (it["implementor"] as? String ?: "?") + ":" +
                (it["uuid"] as? String ?: "?")
        }
        return "sess=" + (trackRef?.sessionId ?: -1) + " rate=" + trackRate +
            " buf=" + runCatching { t?.bufferCapacityInFrames ?: -1 }.getOrDefault(-1) +
            " perf=" + runCatching { t?.performanceMode ?: -1 }.getOrDefault(-1) +
            " mix=" + (sys["deviceMixRate"] ?: -1) + " route=" + route + " fx=" + fx
    }

    /** 读 controller 当前输出格式（sampleRate, bytesPerFrame），失败返回 0。 */
    private fun controllerFormat(ctrl: LoopAudioController): Pair<Int, Int> {
        val f = fieldOf(ctrl.javaClass, "currentFormat") ?: return 0 to 0
        val fmt = readField(f, ctrl as Any) ?: return 0 to 0
        val srField = fieldOf(fmt.javaClass, "sampleRate") ?: return 0 to 0
        val bpfField = fieldOf(fmt.javaClass, "bytesPerFrame") ?: return 0 to 0
        val sr = (readField(srField, fmt) as? Int) ?: 0
        val bpf = (readField(bpfField, fmt) as? Int) ?: 0
        return sr to bpf
    }

    // ------------------------------------------------------------------ AudioTrack

    /**
     * 从已注册 sink 的 controller 字段拿到**预览** controller（只读候选窗口/格式/接缝计数）。
     * 注册表里 Main 与 Preview 各一个 controller：优先 gateOwner=PREVIEW 的那个，
     * 否则 Main 的 window 会和面板显示的候选不是同一段。
     */
    private fun resolveController(): LoopAudioController? {
        val now = System.currentTimeMillis()
        val cached = cachedController
        if (cached != null && now - controllerLookupAtMs < 2_000L) return cached
        controllerLookupAtMs = now
        val sinks = runCatching { AudioSinkRegistry.debugTapTargets(includeMain = true) }
            .getOrDefault(emptyList())
        var best: LoopAudioController? = null
        var bestIsPreview = false
        for (sink in sinks) {
            val cf = fieldOf(sink.javaClass, "controller") ?: continue
            val c = readField(cf, sink as Any) as? LoopAudioController ?: continue
            val of = fieldOf(sink.javaClass, "gateOwner")
            val owner = if (of != null) readField(of, sink).toString() else ""
            val isPreview = owner.contains("PREVIEW", ignoreCase = true)
            if (best == null || (isPreview && !bestIsPreview)) {
                best = c
                bestIsPreview = isPreview
            }
            if (bestIsPreview) break
        }
        cachedController = best
        return best
    }

    private fun resolveTrack(now: Long): TrackRef? {
        val cached = cachedTrack
        if (cached != null && isAlive(cached.track)) return cached
        if (now - trackLookupAtMs < 2_000L) return null
        trackLookupAtMs = now
        val sinks = runCatching { AudioSinkRegistry.debugTapTargets(includeMain = true) }
            .getOrDefault(emptyList())
        for (sink in sinks) {
            val track = runCatching { unwrapTrack(sink) }.getOrNull() ?: continue
            if (isAlive(track)) {
                val ref = TrackRef(track, runCatching { track.audioSessionId }.getOrDefault(-1))
                cachedTrack = ref
                return ref
            }
        }
        cachedTrack = null
        return null
    }

    private fun isAlive(track: AudioTrack): Boolean =
        runCatching { track.state == AudioTrack.STATE_INITIALIZED }.getOrDefault(false)

    /**
     * 沿 ForwardingAudioSink.sink -> DefaultAudioSink.audioTrack 取真正的 AudioTrack 引用。
     * 只读私有字段拿对象，之后全部用 AudioTrack 公共 API；取不到就如实显示 trackFound=false。
     */
    private fun unwrapTrack(sink: Any): AudioTrack? {
        var cur: Any? = sink
        var depth = 0
        while (cur != null && cur !is AudioTrack && depth < 5) {
            val next = fieldOf(cur.javaClass, "sink")
                ?: fieldOf(cur.javaClass, "delegate")
                ?: fieldOf(cur.javaClass, "audioSink")
                ?: break
            cur = readField(next, cur)
            depth += 1
        }
        if (cur is AudioTrack) return cur
        val holder = cur ?: return null
        var c: Class<*>? = holder.javaClass
        while (c != null) {
            for (f in c.declaredFields) {
                if (!AudioTrack::class.java.isAssignableFrom(f.type)) continue
                val v = readField(f, holder)
                if (v is AudioTrack && isAlive(v)) return v
            }
            c = c.superclass
        }
        return null
    }

    private fun fieldOf(clazz: Class<*>, name: String): Field? {
        var c: Class<*>? = clazz
        while (c != null) {
            val f = runCatching { c.declaredFields.firstOrNull { it.name == name } }.getOrNull()
            if (f != null) return f
            c = c.superclass
        }
        return null
    }

    private fun readField(f: Field, target: Any): Any? =
        runCatching { f.isAccessible = true; f.get(target) }.getOrNull()

    /** 播放头：优先 AudioTimestamp.framePosition（long，不溢出），退化到 getPlaybackHeadPosition。 */
    private fun readHeadFrames(track: AudioTrack?): Long {
        if (track == null || !isAlive(track)) return -1L
        val ts = AudioTimestamp()
        val ok = runCatching { track.getTimestamp(ts) }.getOrDefault(false)
        if (ok) return ts.framePosition
        return runCatching { track.playbackHeadPosition.toLong() and 0xFFFF_FFFFL }.getOrDefault(-1L)
    }

    // ------------------------------------------------------------------ 系统/效果

    private fun readEffects(): List<Map<String, Any?>> {
        val descriptors = AudioEffect.queryEffects() ?: return emptyList()
        return descriptors.map { d ->
            linkedMapOf<String, Any?>(
                "name" to d.name,
                "implementor" to d.implementor,
                "type" to d.type.toString(),
                "uuid" to d.uuid.toString(),
                "connectMode" to d.connectMode,
                "globalLook" to isGlobalEffect(d.name, d.implementor),
            )
        }
    }

    /** 全局/机型音效的外观识别（只是名字线索；enable 状态要靠 dumpsys）。 */
    private fun isGlobalEffect(name: String?, implementor: String?): Boolean {
        val s = ((name ?: "") + " " + (implementor ?: "")).lowercase()
        return s.contains("misound") || s.contains("dolby") || s.contains("dirac") ||
            s.contains("dts") || s.contains("xiaomi") || s.contains("spatial")
    }

    private fun readSystem(am: AudioManager?, trackRef: TrackRef?, trackRate: Int): Map<String, Any?> {
        if (am == null) return emptyMap()
        val out = linkedMapOf<String, Any?>()
        out["deviceMixRate"] = am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: -1
        out["deviceFramesPerBuffer"] =
            am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull() ?: -1
        out["musicActive"] = runCatching { am.isMusicActive }.getOrDefault(false)
        out["musicVolume"] = runCatching { am.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(-1)
        out["musicVolumeMax"] = runCatching { am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(-1)
        out["mode"] = am.mode
        out["bluetoothA2dp"] = runCatching { am.isBluetoothA2dpOn }.getOrDefault(false)
        out["wiredHeadset"] = runCatching { am.isWiredHeadsetOn }.getOrDefault(false)
        out["outputDevices"] = runCatching {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { d ->
                d.type.toString() + ":" + (d.productName?.toString() ?: "?")
            }
        }.getOrDefault(emptyList<String>())
        if (trackRef != null) {
            val t = trackRef.track
            out["trackSessionId"] = trackRef.sessionId
            out["trackSampleRate"] = trackRate
            out["trackBufferSizeFrames"] = runCatching { t.bufferSizeInFrames }.getOrDefault(-1)
            out["trackBufferCapacityFrames"] = runCatching { t.bufferCapacityInFrames }.getOrDefault(-1)
            out["trackUnderruns"] = runCatching { t.underrunCount.toLong() }.getOrDefault(-1L)
            out["trackPerformanceMode"] = runCatching { t.performanceMode }.getOrDefault(-1)
            val mix = out["deviceMixRate"] as? Int ?: -1
            out["srcBelowApp"] = trackRate > 0 && mix > 0 && trackRate != mix
        }
        out["api"] = Build.VERSION.SDK_INT
        return out
    }
}
