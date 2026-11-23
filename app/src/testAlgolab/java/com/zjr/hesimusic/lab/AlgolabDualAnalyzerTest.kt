package com.zjr.hesimusic.lab

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.zjr.hesimusic.loop.analysis.LoopAlgorithm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AlgolabDualAnalyzerTest {

    @Test
    fun `maps legacy and fused rows with their own boundaries scores and ranks`() {
        val raw = LabRawResult(
            version = 1,
            seamStageMs = 12.0,
            scoredPairs = 100,
            evaluatedPool = 3,
            seamEnabled = true,
            seamEvaluatedCount = 3,
            candidates = listOf(
                labCandidate(legacyRank = 0, fusedRank = 1, legacy = 0.90, fused = 0.70),
                labCandidate(legacyRank = 1, fusedRank = 0, legacy = 0.85, fused = 0.95),
                labCandidate(legacyRank = 2, fusedRank = 2, legacy = 0.80, fused = 0.60),
                labCandidate(legacyRank = 3, fusedRank = 3, legacy = 0.70, fused = 0.50),
            ),
        )
        // N=3:两版各取前 3(第 4 条被截断),共 6 行。
        val mapped = mapDualCandidates(raw, AlgolabLoopSettings(maxCandidates = 3))

        assertEquals(6, mapped.size)
        val legacyRows = mapped.filter { it.algorithm == LoopAlgorithm.LEGACY }
        val fusedRows = mapped.filter { it.algorithm == LoopAlgorithm.FUSED }
        assertEquals(3, legacyRows.size)
        assertEquals(3, fusedRows.size)

        // 初版:按 legacyRank 排序,边界用 anchor,分数用 legacyScore。
        assertEquals(0, legacyRows[0].legacyRank)
        assertEquals(100L, legacyRows[0].startSamples)
        assertEquals(200L, legacyRows[0].endSamples)
        assertEquals(0.90, legacyRows[0].score, 0.0)
        assertEquals(0.90, legacyRows[0].legacyScore, 0.0)

        // 新版:按 fusedRank 排序,边界用 loopStart/End(含精修),分数用 fusedScore。
        assertEquals(0, fusedRows[0].fusedRank)
        assertEquals(1, fusedRows[0].legacyRank)
        assertEquals(310L, fusedRows[0].startSamples)
        assertEquals(410L, fusedRows[0].endSamples)
        assertEquals(0.95, fusedRows[0].score, 0.0)
        assertEquals(0.95, fusedRows[0].fusedScore, 0.0)
    }

    @Test
    fun `seam disabled yields only the legacy list`() {
        val raw = LabRawResult(
            version = 1,
            seamStageMs = 0.0,
            scoredPairs = 10,
            evaluatedPool = 0,
            seamEnabled = false,
            seamEvaluatedCount = 0,
            candidates = listOf(
                labCandidate(legacyRank = 0, fusedRank = 0, legacy = 0.90, fused = 0.90)
                    .copy(seamEvaluated = false),
            ),
        )
        val mapped = mapDualCandidates(raw, AlgolabLoopSettings(maxCandidates = 10))
        assertEquals(1, mapped.size)
        assertEquals(LoopAlgorithm.LEGACY, mapped.single().algorithm)
        assertEquals(100L, mapped.single().startSamples)
    }

    @Test
    fun `settings persist and version round trips`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val settings = AlgolabLoopSettings(
            seamEnabled = true,
            seamWeight = 0.75,
            corrWeight = 0.6,
            rmsWeight = 0.3,
            fluxWeight = 0.1,
            refineEnabled = false,
            refineRangeMs = 20,
            maxCandidates = 20,
        )
        AlgolabLoopSettingsStore.save(context, settings)
        val loaded = AlgolabLoopSettingsStore.load(context)
        assertEquals(0.75, loaded.seamWeight, 0.0)
        assertEquals(20, loaded.maxCandidates)
        assertEquals(false, loaded.refineEnabled)
        assertEquals(20, loaded.refineRangeMs)

        AlgolabLoopSettingsStore.saveAlgorithmVersion(context, LoopAlgorithm.FUSED)
        assertEquals(LoopAlgorithm.FUSED, AlgolabLoopSettingsStore.loadAlgorithmVersion(context))
        AlgolabLoopSettingsStore.saveAlgorithmVersion(context, LoopAlgorithm.LEGACY)
        assertEquals(LoopAlgorithm.LEGACY, AlgolabLoopSettingsStore.loadAlgorithmVersion(context))
    }

    @Test
    fun `fresh install without old settings loads documented defaults`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences("algolab_loop_settings", 0).edit().clear().commit()

        val loaded = AlgolabLoopSettingsStore.load(context)
        // 数值以 Float 存储,用 1e-6 容差比较;关键语义字段必须等于文档默认值。
        assertEquals(true, loaded.seamEnabled)
        assertEquals(0.50, loaded.seamWeight, 1e-6)
        assertEquals(0.30, loaded.rmsWeight, 1e-6)
        assertEquals(10, loaded.maxCandidates)
        assertEquals(30, loaded.refineRangeMs)
        assertEquals(LoopAlgorithm.LEGACY, AlgolabLoopSettingsStore.loadAlgorithmVersion(context))
        // 首次安装直接映射默认参数不应崩溃,且两版默认都可用。
        val raw = LabRawResult(
            version = 1,
            seamStageMs = 1.0,
            scoredPairs = 1,
            evaluatedPool = 1,
            seamEnabled = true,
            seamEvaluatedCount = 1,
            candidates = listOf(
                labCandidate(legacyRank = 0, fusedRank = 0, legacy = 0.9, fused = 0.9),
            ),
        )
        val mapped = mapDualCandidates(raw, loaded)
        assertEquals(2, mapped.size)
    }

    @Test
    fun `seam off disables the fused version selector and forces legacy display`() {
        assertEquals(false, AlgolabAlgorithmAvailability.fusedSelectable(seamEnabled = false))
        assertEquals(true, AlgolabAlgorithmAvailability.fusedSelectable(seamEnabled = true))
        assertEquals(
            LoopAlgorithm.LEGACY,
            AlgolabAlgorithmAvailability.visibleVersion(LoopAlgorithm.FUSED, fusedAvailable = false),
        )
        assertEquals(
            LoopAlgorithm.FUSED,
            AlgolabAlgorithmAvailability.visibleVersion(LoopAlgorithm.FUSED, fusedAvailable = true),
        )
        assertEquals(
            LoopAlgorithm.LEGACY,
            AlgolabAlgorithmAvailability.visibleVersion(LoopAlgorithm.LEGACY, fusedAvailable = true),
        )
    }

    @Test
    fun `settings are sanitized before reaching the engine`() {
        val params = AlgolabLoopSettings(
            seamWeight = 5.0,
            corrWeight = -1.0,
            rmsWeight = 2.0,
            fluxWeight = 0.0,
            refineRangeMs = 999,
            maxCandidates = 999,
        ).toLabParams()
        assertTrue(params.seamWeight in 0.0..1.0)
        assertTrue(params.maxCandidates in 3..40)
        assertTrue(params.refineRangeMs in 0..100)
    }

    private fun labCandidate(
        legacyRank: Int,
        fusedRank: Int,
        legacy: Double,
        fused: Double,
    ): LabCandidate = LabCandidate(
        loopStartSamples = 100L + legacyRank * 210,
        loopEndSamples = 200L + legacyRank * 210,
        anchorStartSamples = 100L + legacyRank * 200,
        anchorEndSamples = 200L + legacyRank * 200,
        legacyScore = legacy,
        fusedScore = fused,
        legacyRank = legacyRank,
        fusedRank = fusedRank,
        seamQuality = 0.7,
        correlation = 0.8,
        rmsJumpDb = 1.0,
        fluxRatio = 1.1,
        corrScore = 0.8,
        energyScore = 0.7,
        timbreScore = 0.6,
        noteDistance = 0.1,
        loudnessDifference = 0.2,
        seamEvaluated = true,
    )
}
