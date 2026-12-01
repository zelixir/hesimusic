package com.zjr.hesimusic.ui.loop

import com.zjr.hesimusic.ui.loop.state.DragState
import com.zjr.hesimusic.ui.loop.state.LoopPageEffect
import com.zjr.hesimusic.ui.loop.state.LoopPageEvent
import com.zjr.hesimusic.ui.loop.state.LoopPageMode
import com.zjr.hesimusic.ui.loop.state.LoopPageReducer
import com.zjr.hesimusic.ui.loop.state.LoopPageState
import com.zjr.hesimusic.ui.loop.state.PlaybackState
import com.zjr.hesimusic.ui.loop.state.PrefillState
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 接缝检查的**预卷时长**口径:B−3s(3000ms)。
 *
 * 历史:接缝检查曾经从 B−5s 起播(5000ms 预卷),首屏起播更早、也更慢;
 * 现在统一为 3000ms。这里把"唯一常量 + 三处镜像 + 页面 reducer 的实际落点"
 * 一起钉住,避免常量改了、镜像没改(或 UI 仍写 5s)导致漂移。
 *
 * 观测口径:结果页点「接缝检查」后,/debug/preview 的窗口起点(displayMs/positionMs)
 * 必须落在 B−3000ms,而不是 B−5000ms。
 */
class SeamLeadPolicyTest {

    // ------------------------------------------------------------ 常量

    @Test
    fun seamLeadIsThreeSeconds() {
        assertEquals("接缝检查预卷 = 3000ms", 3_000L, PreviewStartPlan.SEAM_LEAD_MS)
        assertEquals("PreviewPlayer 必须镜像 PreviewStartPlan", 3_000L, PreviewPlayer.SEAM_LEAD_MS)
        assertEquals("页面 reducer 必须镜像 PreviewPlayer", 3_000L, LoopPageReducer.SEAM_LEAD_MS)
    }

    @Test
    fun loopOnlyPrerollIsStill300ms() {
        // 回归:改接缝预卷不能顺带改到"仅循环段"的 300ms 预卷。
        assertEquals(300L, PreviewStartPlan.LOOP_PREROLL_MS)
        assertEquals(300L, PreviewPlayer.LOOP_PREROLL_MS)
        assertEquals(300L, LoopPageReducer.LOOP_PREROLL_MS)
    }

    // ------------------------------------------------------------ 展示口径起点

    @Test
    fun seamDisplayStartIsBMinus3000() {
        val aMs = 20_000L
        val bMs = 60_000L
        assertEquals(57_000L, PreviewStartPlan.displayStartMs(PreviewMode.SEAM, aMs, bMs))
        assertEquals(
            "起点 = B − 3000ms(不是 B − 5000ms)",
            bMs - 3_000L,
            PreviewStartPlan.displayStartMs(PreviewMode.SEAM, aMs, bMs),
        )
    }

    @Test
    fun seamDisplayStartClampsToAWhenLoopShorterThanThreeSeconds() {
        // 极短循环段:B−3s < A → 取 A(落点仍在循环区内)。
        assertEquals(30_000L, PreviewStartPlan.displayStartMs(PreviewMode.SEAM, 30_000L, 32_000L))
    }

    // ------------------------------------------------------------ 页面 reducer 落点

    private fun ready(aMs: Long = 20_000L, bMs: Long = 60_000L): LoopPageState.Ready =
        LoopPageState.Ready(
            songId = 7L,
            durationMs = 200_000L,
            sampleRate = 44_100,
            mode = LoopPageMode.FULL,
            aMs = aMs,
            bMs = bMs,
            candidates = emptyList(),
            selectedCandidate = 0,
            confirmed = false,
            prefill = PrefillState.Ready,
            playback = PlaybackState.Playing,
            positionMs = 35_000L,
            drag = DragState.Idle,
            sourceMode = false,
        )

    @Test
    fun switchingToSeamSeeksAndPlaysFromBMinus3000() {
        val (_, effects) = LoopPageReducer.reduce(
            ready(),
            LoopPageEvent.SwitchMode(LoopPageMode.SEAM),
        )
        assertEquals(
            "结果页点「接缝检查」= SeekTo(B−3000ms)",
            listOf(57_000L),
            effects.filterIsInstance<LoopPageEffect.SeekTo>().map { it.positionMs },
        )
        assertEquals(
            "Play 也必须从 B−3000ms 起播(与 seek 同源)",
            listOf(LoopPageEffect.Play(LoopPageMode.SEAM, 57_000L)),
            effects.filterIsInstance<LoopPageEffect.Play>(),
        )
    }
}
