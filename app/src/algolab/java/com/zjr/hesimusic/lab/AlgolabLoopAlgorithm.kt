package com.zjr.hesimusic.lab

import android.content.Context
import com.zjr.hesimusic.loop.analysis.LoopAlgorithm
import com.zjr.hesimusic.loop.analysis.LoopCandidateKt
import com.zjr.hesimusic.loop.analysis.ProgressSink

/**
 * algolab 结果页的算法参数(与 Lab 对比页共用同一套引擎字段)。
 *
 * 默认值 = 「双版本可用」:接缝融合打开(w=0.50,三项 0.50/0.30/0.20),
 * 因此一次分析就能同时拿到初版 top N 与新版 top N;默认展示的版本仍是**初版**
 * (与正式包结果一致),用户切到新版即可看到融合排名。
 */
data class AlgolabLoopSettings(
    val seamEnabled: Boolean = true,
    val seamWeight: Double = 0.50,
    val corrWeight: Double = 0.50,
    val rmsWeight: Double = 0.30,
    val fluxWeight: Double = 0.20,
    val refineEnabled: Boolean = true,
    val refineRangeMs: Int = 30,
    val maxCandidates: Int = 10,
) {
    fun toLabParams(): LabParams = LabParams(
        seamEnabled = seamEnabled,
        refineEnabled = refineEnabled,
        seamWeight = seamWeight,
        corrWeight = corrWeight,
        rmsWeight = rmsWeight,
        fluxWeight = fluxWeight,
        refineRangeMs = refineRangeMs,
        maxCandidates = maxCandidates,
    ).sanitized()
}

/** 结果页算法参数的持久化(SharedPreferences;仅 algolab 调用)。 */
object AlgolabLoopSettingsStore {
    private const val PREFS = "algolab_loop_settings"
    private const val KEY_SEAM_ENABLED = "seam_enabled"
    private const val KEY_SEAM_WEIGHT = "seam_weight"
    private const val KEY_CORR_WEIGHT = "corr_weight"
    private const val KEY_RMS_WEIGHT = "rms_weight"
    private const val KEY_FLUX_WEIGHT = "flux_weight"
    private const val KEY_REFINE_ENABLED = "refine_enabled"
    private const val KEY_REFINE_RANGE_MS = "refine_range_ms"
    private const val KEY_MAX_CANDIDATES = "max_candidates"
    private const val KEY_ALGORITHM = "algorithm_version"

    fun load(context: Context): AlgolabLoopSettings {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val defaults = AlgolabLoopSettings()
        return AlgolabLoopSettings(
            seamEnabled = p.getBoolean(KEY_SEAM_ENABLED, defaults.seamEnabled),
            seamWeight = p.getFloat(KEY_SEAM_WEIGHT, defaults.seamWeight.toFloat()).toDouble(),
            corrWeight = p.getFloat(KEY_CORR_WEIGHT, defaults.corrWeight.toFloat()).toDouble(),
            rmsWeight = p.getFloat(KEY_RMS_WEIGHT, defaults.rmsWeight.toFloat()).toDouble(),
            fluxWeight = p.getFloat(KEY_FLUX_WEIGHT, defaults.fluxWeight.toFloat()).toDouble(),
            refineEnabled = p.getBoolean(KEY_REFINE_ENABLED, defaults.refineEnabled),
            refineRangeMs = p.getInt(KEY_REFINE_RANGE_MS, defaults.refineRangeMs),
            maxCandidates = p.getInt(KEY_MAX_CANDIDATES, defaults.maxCandidates),
        ).toLabParams().let { params ->
            // 用 sanitized 后的值回填,避免手工改 prefs 写入越界值。
            AlgolabLoopSettings(
                seamEnabled = params.seamEnabled,
                seamWeight = params.seamWeight,
                corrWeight = params.corrWeight,
                rmsWeight = params.rmsWeight,
                fluxWeight = params.fluxWeight,
                refineEnabled = params.refineEnabled,
                refineRangeMs = params.refineRangeMs,
                maxCandidates = params.maxCandidates,
            )
        }
    }

    fun save(context: Context, settings: AlgolabLoopSettings) {
        val params = settings.toLabParams()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_SEAM_ENABLED, params.seamEnabled)
            .putFloat(KEY_SEAM_WEIGHT, params.seamWeight.toFloat())
            .putFloat(KEY_CORR_WEIGHT, params.corrWeight.toFloat())
            .putFloat(KEY_RMS_WEIGHT, params.rmsWeight.toFloat())
            .putFloat(KEY_FLUX_WEIGHT, params.fluxWeight.toFloat())
            .putBoolean(KEY_REFINE_ENABLED, params.refineEnabled)
            .putInt(KEY_REFINE_RANGE_MS, params.refineRangeMs)
            .putInt(KEY_MAX_CANDIDATES, params.maxCandidates)
            .apply()
    }

    fun loadAlgorithmVersion(context: Context): LoopAlgorithm {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ALGORITHM, null)
        return when (raw) {
            LoopAlgorithm.FUSED.name -> LoopAlgorithm.FUSED
            else -> LoopAlgorithm.LEGACY
        }
    }

    fun saveAlgorithmVersion(context: Context, version: LoopAlgorithm) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_ALGORITHM, version.name)
            .apply()
    }
}

/**
 * Lab 双算法结果的映射(纯函数,便于 JVM 单测)。
 *
 * - 初版行:边界用 [LabCandidate.anchorStartSamples]/[anchorEndSamples](未精修的初版坐标),
 *   分数/排名用 legacy —— 与正式包初版结果一致;
 * - 新版行:边界用 [LabCandidate.loopStartSamples]/[loopEndSamples](含精修),
 *   分数/排名用 fused;
 * - 同一个拍对在两版 top N 里都出现时会生成两行,靠 algorithm 字段区分来源;
 * - seamEnabled=false 时只返回初版行(新版没有意义,也不应显示空列表)。
 */
internal fun mapDualCandidates(
    raw: LabRawResult,
    settings: AlgolabLoopSettings,
): List<LoopCandidateKt> {
    val n = settings.maxCandidates.coerceIn(3, 40)
    val legacy = raw.candidates
        .filter { it.legacyRank >= 0 }
        .sortedBy { it.legacyRank }
        .take(n)
        .map { it.toLoopCandidate(LoopAlgorithm.LEGACY) }
    if (!raw.seamEnabled) return legacy
    val fused = raw.candidates
        .filter { it.fusedRank >= 0 }
        .sortedBy { it.fusedRank }
        .take(n)
        .map { it.toLoopCandidate(LoopAlgorithm.FUSED) }
    return legacy + fused
}

private fun LabCandidate.toLoopCandidate(version: LoopAlgorithm): LoopCandidateKt {
    val legacy = version == LoopAlgorithm.LEGACY
    return LoopCandidateKt(
        startSamples = if (legacy) anchorStartSamples else loopStartSamples,
        endSamples = if (legacy) anchorEndSamples else loopEndSamples,
        score = if (legacy) legacyScore else fusedScore,
        noteDistance = noteDistance,
        loudnessDifference = loudnessDifference,
        seamQuality = if (seamEvaluated) seamQuality else 0.0,
        legacyScore = legacyScore,
        algorithm = version,
        legacyRank = legacyRank,
        fusedRank = fusedRank,
        fusedScore = fusedScore,
    )
}

/**
 * 结果页版本选择/新版置灰的纯判据(便于 JVM 单测;UI 只调用这里)。
 *
 * - 关闭接缝融合时,新版没有意义 → 段选禁用,当前版本强制显示初版;
 * - 当前结果只有初版行(旧数据/接缝关闭)时,即使持久化的是新版也按初版展示,
 *   避免出现「选中新版但列表空」。
 */
object AlgolabAlgorithmAvailability {
    fun fusedSelectable(seamEnabled: Boolean): Boolean = seamEnabled

    fun visibleVersion(selected: LoopAlgorithm, fusedAvailable: Boolean): LoopAlgorithm =
        if (fusedAvailable) selected else LoopAlgorithm.LEGACY
}

/** algolab 的双算法分析实现:一次解码后调用 Lab JNI,同时产出两版候选。 */
object AlgolabDualEngine {

    fun analyze(
        context: Context,
        monoPcm: FloatArray,
        sampleRate: Int,
        sink: ProgressSink?,
    ): AlgoLabDualResult? {
        val settings = AlgolabLoopSettingsStore.load(context)
        val params = settings.toLabParams()
        val flat = LabEngineJni.analyzeLab(
            monoPcm = monoPcm,
            sampleRate = sampleRate,
            maxCandidates = params.maxCandidates,
            seamEnabled = params.seamEnabled,
            seamWeight = params.seamWeight,
            corrWeight = params.corrWeight,
            rmsWeight = params.rmsWeight,
            fluxWeight = params.fluxWeight,
            refineEnabled = params.refineEnabled,
            refineRangeMs = params.refineRangeMs,
            sink = sink,
        )
        val raw = LabResultParser.parse(flat) ?: return null
        val candidates = mapDualCandidates(raw, settings)
        if (candidates.isEmpty()) return null
        return AlgoLabDualResult(candidates = candidates, seamEnabled = raw.seamEnabled)
    }
}
