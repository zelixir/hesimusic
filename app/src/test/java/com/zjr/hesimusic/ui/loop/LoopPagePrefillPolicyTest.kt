package com.zjr.hesimusic.ui.loop

import com.zjr.hesimusic.loop.LoopWindow
import com.zjr.hesimusic.ui.loop.state.LoopPageMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * issue 00032 / 00035:整窗预填决策。
 *
 * 判据:
 * - 任何会循环 [A,B) 的模式(FULL / LOOP_ONLY / SEAM)在整窗 <=300s 且 <=64MB 时
 *   都必须整窗预填;只填 12s 前缀时,越过 B 播完开头 12s 就会 coverage-resume 到
 *   A+12s(每次过 B 重复开头一段)——SEAM 接缝检查真机复现;
 * - FREE 不环回,仍只填 12s 前缀;
 * - 超限或格式未知 → 12s 前缀,并给出可被 UI 识别的 reason(不能静默降级)。
 */
class LoopPagePrefillPolicyTest {

    private fun window(lengthMs: Long, startMs: Long = 30_000L): LoopWindow =
        LoopWindow(7L, startMs * 1000L, (startMs + lengthMs) * 1000L)

    private fun plan(
        w: LoopWindow,
        mode: LoopPageMode = LoopPageMode.LOOP_ONLY,
        sampleRate: Int = 44_100,
        channels: Int = 2,
    ) = LoopPagePrefillPolicy.plan(w, mode, sampleRate, channels)

    /** 整窗计划:窗口不变,且按片长能覆盖完整 [A,B)(不是只覆盖开头)。 */
    private fun assertFullCoverage(w: LoopWindow, p: LoopPagePrefillPolicy.Plan) {
        assertFalse("必须整窗,不能只填前缀", p.prefixOnly)
        assertEquals("seed 窗口必须等于完整 A/B 窗口", w, p.window)
        val coveredMs = LoopPagePrefillPolicy.chunkCount(p).toLong() *
            com.zjr.hesimusic.loop.analysis.RingChunkedSeeder.DEFAULT_CHUNK_MS
        assertTrue(
            "分片必须覆盖完整窗口: covered=" + coveredMs + "ms length=" + (w.lengthUs / 1000) + "ms",
            coveredMs >= w.lengthUs / 1000L,
        )
    }

    @Test
    fun unpreparedPlayerDefersPrefillUntilPlaybackStarts() {
        assertTrue("未 prepare 必须先起播", LoopPagePrefillPolicy.shouldDeferStart(isPlayerPrepared = false))
        assertFalse("已 prepare 不应推迟", LoopPagePrefillPolicy.shouldDeferStart(isPlayerPrepared = true))
    }

    // ---------------------------------------------------------------- 所有循环模式都要整窗

    @Test
    fun longLoopOnlyWindowFillsWholeWindowWhenItFits() {
        // 269s@44.1k/2ch = 47.5MB < 64MB:仅循环段也必须整窗,否则每次过 B 重复开头 12s。
        val w = window(269_000L)
        val p = plan(w)
        assertFullCoverage(w, p)
        assertEquals(LoopPagePrefillPolicy.Reason.WINDOW_FITS, p.reason)
        assertEquals("269s 整窗 -> ceil(269000/2000) = 135 片", 135, LoopPagePrefillPolicy.chunkCount(p))
    }

    @Test
    fun seamCheckFillsWholeWindowWhenItFits() {
        // 真机 41017 候选#3:A=12.748s,B=270.640s -> 257.892s@44.1k/2ch ≈ 45.5MB。
        // 旧策略只填 12s(chunks=6),12.04s 后 degrade targetUs=A+12000 = 重复开头再跳;
        // 接缝检查必须覆盖整窗才能跨 B 后继续 A↔B。
        val w = LoopWindow(41_017L, 12_748_000L, 270_640_000L)
        val p = plan(w, mode = LoopPageMode.SEAM)
        assertFullCoverage(w, p)
        assertEquals(LoopPagePrefillPolicy.Reason.WINDOW_FITS, p.reason)
        assertEquals("ceil(257892/2000) = 129 片", 129, LoopPagePrefillPolicy.chunkCount(p))
        assertFalse("整窗可用时不得给用户超限提示", p.reason.needsExplicitWarning)
    }

    @Test
    fun fullWithoutPreludeAlsoFillsWholeWindow() {
        // A=0 时 ring 仍从 A 开始;只填前缀同样会在 B 后重复开头 12s。
        val w = LoopWindow(7L, 0L, 238_000_000L)
        val p = plan(w, mode = LoopPageMode.FULL)
        assertFullCoverage(w, p)
        assertEquals(LoopPagePrefillPolicy.Reason.WINDOW_FITS, p.reason)
    }

    @Test
    fun freeModeNeverPrefillsWholeFile() {
        // 自由模式整曲直通,不环回,不需要整窗。
        val w = window(238_000L)
        val p = plan(w, mode = LoopPageMode.FREE)
        assertTrue(p.prefixOnly)
        assertEquals(12_000L, p.window.lengthUs / 1000L)
        assertEquals(LoopPagePrefillPolicy.Reason.PREFIX_ONLY, p.reason)
        assertEquals(6, LoopPagePrefillPolicy.chunkCount(p))
        assertFalse("FREE 的前缀是正常路径,不是超限降级", p.reason.needsExplicitWarning)
    }

    @Test
    fun thirtySecondWindowStillFillsWholeWindow() {
        val w = window(30_000L)
        val p = plan(w)
        assertEquals(w, p.window)
        assertFalse(p.prefixOnly)
        assertEquals(LoopPagePrefillPolicy.Reason.SHORT_WINDOW, p.reason)
        assertEquals("30s 窗口 15 片", 15, LoopPagePrefillPolicy.chunkCount(p))
    }

    @Test
    fun shortWindowFillsWholeWindow() {
        val w = window(20_000L)
        val p = plan(w)
        assertEquals(w, p.window)
        assertFalse(p.prefixOnly)
        assertEquals(10, LoopPagePrefillPolicy.chunkCount(p))
    }

    @Test
    fun justOverThirtySecondsFillsWholeWindow() {
        val w = window(31_000L)
        val p = plan(w)
        assertFullCoverage(w, p)
        assertEquals(LoopPagePrefillPolicy.Reason.WINDOW_FITS, p.reason)
        assertEquals("ceil(31000/2000) = 16 片", 16, LoopPagePrefillPolicy.chunkCount(p))
    }

    // ---------------------------------------------------------------- 超限:前缀 + 明确标记

    @Test
    fun fullWithPreludeAndFittingWindowFillsWholeWindow() {
        // 真机 41126:A=23.301s,B=261.457s -> 238s@44.1k/2ch = 42MB < 64MB。
        val w = LoopWindow(7L, 23_301_000L, 261_457_000L)
        val p = plan(w, mode = LoopPageMode.FULL)
        assertFullCoverage(w, p)
        assertEquals(LoopPagePrefillPolicy.Reason.WINDOW_FITS, p.reason)
        assertFalse(p.reason.needsExplicitWarning)
        // 238.156s 整窗 -> ceil(238156/2000) = 120 片
        assertEquals(120, LoopPagePrefillPolicy.chunkCount(p))
    }

    @Test
    fun overThreeHundredSecondsFallsBackToPrefixWithMarker() {
        val w = window(301_000L, startMs = 10_000L)
        val p = plan(w, mode = LoopPageMode.FULL)
        assertTrue(p.prefixOnly)
        assertEquals(12_000L, p.window.lengthUs / 1000L)
        assertEquals(LoopPagePrefillPolicy.Reason.WINDOW_TOO_LONG, p.reason)
        assertTrue("UI 必须能识别这是超限降级", p.reason.isWindowLimit)
        assertTrue(p.reason.needsExplicitWarning)
        assertNotEquals("不能静默用整窗", w, p.window)
    }

    @Test
    fun seamOverLimitAlsoFallsBackWithExplicitMarker() {
        // 接缝检查超限时同样必须明确提示,不能静默只填 12s。
        val w = window(301_000L, startMs = 10_000L)
        val p = plan(w, mode = LoopPageMode.SEAM)
        assertTrue(p.prefixOnly)
        assertEquals(LoopPagePrefillPolicy.Reason.WINDOW_TOO_LONG, p.reason)
        assertTrue(p.reason.needsExplicitWarning)
    }

    @Test
    fun overRingBytesFallsBackToPrefixWithMarker() {
        // 200s@48k/8ch = 153.6MB > 64MB(时长仍在 300s 内,专测 ring 字节 gate)。
        val w = window(200_000L, startMs = 10_000L)
        val p = plan(w, mode = LoopPageMode.FULL, sampleRate = 48_000, channels = 8)
        assertTrue(p.prefixOnly)
        assertEquals(LoopPagePrefillPolicy.Reason.WINDOW_RING_TOO_LARGE, p.reason)
        assertTrue(p.reason.isWindowLimit)
        assertTrue(p.reason.needsExplicitWarning)
    }

    @Test
    fun unknownFormatCannotClaimFullWindowButMustWarn() {
        val w = LoopWindow(7L, 23_301_000L, 261_457_000L)
        val p = plan(w, mode = LoopPageMode.SEAM, sampleRate = 0, channels = 0)
        assertTrue("探测不到格式不敢整窗", p.prefixOnly)
        assertEquals(LoopPagePrefillPolicy.Reason.FORMAT_UNKNOWN, p.reason)
        assertFalse(p.reason.isWindowLimit)
        assertTrue("格式未知同样只能单次回绕,必须提示用户", p.reason.needsExplicitWarning)
    }

    @Test
    fun exactlyThreeHundredSecondsStillFits() {
        val w = window(300_000L, startMs = 1_000L)
        val p = plan(w, mode = LoopPageMode.FULL)
        assertFalse("300s 正好在 MAX_LOOP_DURATION_US 内", p.prefixOnly)
        assertEquals(LoopPagePrefillPolicy.Reason.WINDOW_FITS, p.reason)
    }

    @Test
    fun overRingBytesAtFortyEightKiloTwoChannels() {
        // 300s@48k/2ch = 57.6MB 仍 < 64MB。
        val fits = window(300_000L, startMs = 1_000L)
        assertFalse(plan(fits, mode = LoopPageMode.FULL, sampleRate = 48_000, channels = 2).prefixOnly)
    }
}
