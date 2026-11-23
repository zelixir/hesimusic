package com.zjr.hesimusic.ui.loop

import com.zjr.hesimusic.loop.LoopWindow
import com.zjr.hesimusic.ui.loop.state.LoopPageMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * issue 00032:FULL+A>0 的整窗预填决策。
 *
 * 判据:
 * - FULL+A>0 且整窗在引擎上限内(<=300s 且 <=64MB)→ 整窗(否则 ring 只覆盖 12s,
 *   到 B 播完就 coverage-resume 到 A+12s,循环断掉);
 * - 超限 → 12s 前缀,并给出可被 UI 识别的 reason(不能静默降级);
 * - 其它模式(LOOP_ONLY/SEAM/FREE、FULL+A=0)行为不变:>30s 仍只填 12s 前缀。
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

    @Test
    fun unpreparedPlayerDefersPrefillUntilPlaybackStarts() {
        assertTrue("未 prepare 必须先起播", LoopPagePrefillPolicy.shouldDeferStart(isPlayerPrepared = false))
        assertFalse("已 prepare 不应推迟", LoopPagePrefillPolicy.shouldDeferStart(isPlayerPrepared = true))
    }

    // ---------------------------------------------------------------- 旧行为(非 FULL)

    @Test
    fun longLoopOnlyWindowStillOnlyFillsTwelveSecondPrefix() {
        val w = window(269_000L)
        val p = plan(w)
        assertEquals(30_000_000L, p.window.loopStartUs)
        assertEquals(42_000_000L, p.window.loopEndUs)
        assertEquals(12_000L, p.window.lengthUs / 1000L)
        assertTrue(p.prefixOnly)
        assertEquals(LoopPagePrefillPolicy.Reason.PREFIX_ONLY, p.reason)
        assertEquals("269s 前缀 12s -> 6 片", 6, LoopPagePrefillPolicy.chunkCount(p))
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
    fun justOverThirtySecondsStillPrefixesTwelveSeconds() {
        val w = window(31_000L)
        val p = plan(w)
        assertEquals(12_000L, p.window.lengthUs / 1000L)
        assertTrue(p.prefixOnly)
        assertEquals(LoopPagePrefillPolicy.Reason.PREFIX_ONLY, p.reason)
        assertEquals(6, LoopPagePrefillPolicy.chunkCount(p))
    }

    @Test
    fun fullWithoutPreludeKeepsPrefixBehaviour() {
        // A=0:FULL 等同仅循环段,从 A 起播;整窗预填只会拖慢首声,保持 12s 前缀。
        val w = LoopWindow(7L, 0L, 238_000_000L)
        val p = plan(w, mode = LoopPageMode.FULL)
        assertTrue(p.prefixOnly)
        assertEquals(LoopPagePrefillPolicy.Reason.PREFIX_ONLY, p.reason)
    }

    @Test
    fun seamAndFreeKeepPrefixBehaviour() {
        val w = window(238_000L)
        assertTrue(plan(w, mode = LoopPageMode.SEAM).prefixOnly)
        assertTrue(plan(w, mode = LoopPageMode.FREE).prefixOnly)
    }

    // ---------------------------------------------------------------- 00032:整窗

    @Test
    fun fullWithPreludeAndFittingWindowFillsWholeWindow() {
        // 真机 41126:A=23.301s,B=261.457s -> 238s@44.1k/2ch = 42MB < 64MB。
        val w = LoopWindow(7L, 23_301_000L, 261_457_000L)
        val p = plan(w, mode = LoopPageMode.FULL)
        assertEquals(w, p.window)
        assertFalse("必须整窗,否则 B 点只能播 12s 前缀", p.prefixOnly)
        assertEquals(LoopPagePrefillPolicy.Reason.FULL_PRELUDE_FITS, p.reason)
        assertFalse(p.reason.isFullPreludeLimit)
        // 238.156s 整窗 -> ceil(238156/2000) = 120 片
        assertEquals(120, LoopPagePrefillPolicy.chunkCount(p))
    }

    @Test
    fun fullWithPreludeOverThreeHundredSecondsFallsBackToPrefixWithMarker() {
        val w = window(301_000L, startMs = 10_000L)
        val p = plan(w, mode = LoopPageMode.FULL)
        assertTrue(p.prefixOnly)
        assertEquals(12_000L, p.window.lengthUs / 1000L)
        assertEquals(LoopPagePrefillPolicy.Reason.FULL_PRELUDE_TOO_LONG, p.reason)
        assertTrue("UI 必须能识别这是超限降级", p.reason.isFullPreludeLimit)
        assertNotEquals("不能静默用整窗", w, p.window)
    }

    @Test
    fun fullWithPreludeOverRingBytesFallsBackToPrefixWithMarker() {
        // 200s@48k/8ch = 153.6MB > 64MB(时长仍在 300s 内,专测 ring 字节 gate)。
        val w = window(200_000L, startMs = 10_000L)
        val p = plan(w, mode = LoopPageMode.FULL, sampleRate = 48_000, channels = 8)
        assertTrue(p.prefixOnly)
        assertEquals(LoopPagePrefillPolicy.Reason.FULL_PRELUDE_RING_TOO_LARGE, p.reason)
        assertTrue(p.reason.isFullPreludeLimit)
    }

    @Test
    fun unknownFormatCannotClaimFullWindow() {
        val w = LoopWindow(7L, 23_301_000L, 261_457_000L)
        val p = plan(w, mode = LoopPageMode.FULL, sampleRate = 0, channels = 0)
        assertTrue("探测不到格式不敢整窗", p.prefixOnly)
        assertEquals(LoopPagePrefillPolicy.Reason.FORMAT_UNKNOWN, p.reason)
        assertFalse(p.reason.isFullPreludeLimit)
    }

    @Test
    fun exactlyThreeHundredSecondsStillFits() {
        val w = window(300_000L, startMs = 1_000L)
        val p = plan(w, mode = LoopPageMode.FULL)
        assertFalse("300s 正好在 MAX_LOOP_DURATION_US 内", p.prefixOnly)
        assertEquals(LoopPagePrefillPolicy.Reason.FULL_PRELUDE_FITS, p.reason)
    }

    @Test
    fun overRingBytesAtFortyEightKiloTwoChannels() {
        // 300s@48k/2ch = 57.6MB 仍 < 64MB;350s 超时长,先命中 too-long。
        val fits = window(300_000L, startMs = 1_000L)
        assertFalse(plan(fits, mode = LoopPageMode.FULL, sampleRate = 48_000, channels = 2).prefixOnly)
    }
}
