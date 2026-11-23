package com.zjr.hesimusic.ui.loop

import com.zjr.hesimusic.loop.LoopWindow
import com.zjr.hesimusic.loop.analysis.LoopCandidateKt
import com.zjr.hesimusic.ui.loop.state.DragState
import com.zjr.hesimusic.ui.loop.state.LoopPageEffect
import com.zjr.hesimusic.ui.loop.state.LoopPageEvent
import com.zjr.hesimusic.ui.loop.state.LoopPageMode
import com.zjr.hesimusic.ui.loop.state.LoopPageReducer
import com.zjr.hesimusic.ui.loop.state.LoopPageSourcePolicy
import com.zjr.hesimusic.ui.loop.state.LoopPageState
import com.zjr.hesimusic.ui.loop.state.PlaybackState
import com.zjr.hesimusic.ui.loop.state.PrefillState
import com.zjr.hesimusic.ui.loop.state.window
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 结果页播放语义(issue 00033/00034/00032)的纯模型回归。
 *
 * 1. 切候选不改变播放状态(playing/paused/stopped/awating-prefill 保持);
 * 2. 点模式/切候选/提交窗口不先把指针跳到目标(位置只由播放器采样更新);
 * 3. sourceMode 按"模式 + 窗口 + 引擎开关"计算,FULL+A>0 回 M3′ 且必须预填;
 * 4. 被主播放抢占时页面同步 Paused,不留半死态。
 */
class LoopPagePlaybackSemanticsTest {

    private val songId = 7L
    private val sr = 44_100
    private val durationMs = 200_000L

    private fun candidate(aMs: Long, bMs: Long): LoopCandidateKt = LoopCandidateKt(
        startSamples = aMs * sr / 1000L,
        endSamples = bMs * sr / 1000L,
        score = 0.9,
        noteDistance = 0.1,
        loudnessDifference = 0.1,
    )

    private fun ready(
        mode: LoopPageMode = LoopPageMode.FULL,
        playback: PlaybackState = PlaybackState.Playing,
        aMs: Long = 30_000L,
        bMs: Long = 60_000L,
        positionMs: Long = 35_000L,
        prefill: PrefillState = PrefillState.Ready,
        sourceEngineEnabled: Boolean = false,
        candidates: List<LoopCandidateKt> = listOf(
            candidate(30_000L, 60_000L),
            candidate(10_000L, 50_000L),
        ),
    ): LoopPageState.Ready = LoopPageState.Ready(
        songId = songId,
        durationMs = durationMs,
        sampleRate = sr,
        mode = mode,
        aMs = aMs,
        bMs = bMs,
        candidates = candidates,
        selectedCandidate = 0,
        confirmed = false,
        prefill = prefill,
        playback = playback,
        positionMs = positionMs,
        drag = DragState.Idle,
        sourceMode = LoopPageSourcePolicy.usesSource(mode, aMs, bMs, sourceEngineEnabled),
        sourceEngineEnabled = sourceEngineEnabled,
    )

    // ---------------------------------------------------------------- 00034

    @Test
    fun `switching candidate while paused stays paused and never starts playback`() {
        val state = ready(
            mode = LoopPageMode.LOOP_ONLY,
            playback = PlaybackState.Paused,
            sourceEngineEnabled = true,
        )
        val (next, produced) = LoopPageReducer.reduce(state, LoopPageEvent.SelectCandidate(1))

        val ready = next as LoopPageState.Ready
        assertEquals("暂停态切候选必须还是暂停", PlaybackState.Paused, ready.playback)
        assertTrue("切候选不得产生 Play", produced.none { it is LoopPageEffect.Play })
        assertTrue("窗口必须切到新候选", produced.any { it is LoopPageEffect.ApplyWindow })
        assertTrue("位置必须切到新候选起点", produced.any { it is LoopPageEffect.SeekTo })
        assertEquals("指针不先跳", state.positionMs, ready.positionMs)
    }

    @Test
    fun `switching candidate while stopped stays stopped`() {
        val state = ready(
            playback = PlaybackState.Stopped,
            sourceEngineEnabled = false,
            positionMs = 0L,
        )
        val (next, produced) = LoopPageReducer.reduce(state, LoopPageEvent.SelectCandidate(1))

        val ready = next as LoopPageState.Ready
        assertEquals(PlaybackState.Stopped, ready.playback)
        assertTrue("停止态切候选不得自动起播", produced.none { it is LoopPageEffect.Play })
        assertTrue("M3′ 要为新区间准备环缓冲", produced.any { it is LoopPageEffect.StartPrefill })
    }

    @Test
    fun `switching candidate while playing keeps playing intent and resumes after prefill`() {
        val state = ready(playback = PlaybackState.Playing, sourceEngineEnabled = false)
        val (next, produced) = LoopPageReducer.reduce(state, LoopPageEvent.SelectCandidate(1))

        val ready = next as LoopPageState.Ready
        assertTrue("播放中切候选仍是播放意图(等新 ring),不是 Paused", ready.playback is PlaybackState.AwaitingPrefill)
        assertEquals(
            "先停旧输出、再准备新窗口,避免同一小段被播两次",
            LoopPageEffect.Pause,
            produced.first(),
        )
        // 00009:环缓冲就绪必须补 Play,不能停在"意图是播但没有输出"。
        val (playing, playEffects) = LoopPageReducer.reduce(ready, LoopPageEvent.PrefillReady)
        assertEquals(listOf(LoopPageEffect.Play(LoopPageMode.FULL, 0L)), playEffects)
        assertEquals(PlaybackState.Playing, (playing as LoopPageState.Ready).playback)
    }

    // ---------------------------------------------------------------- 00033

    @Test
    fun `switching mode does not jump the pointer before the player reports a position`() {
        val state = ready(mode = LoopPageMode.FULL, positionMs = 35_000L)
        val (next, produced) = LoopPageReducer.reduce(
            state,
            LoopPageEvent.SwitchMode(LoopPageMode.SEAM),
        )
        val ready = next as LoopPageState.Ready
        assertEquals("点接缝检查后指针仍停在最后报告的位置", 35_000L, ready.positionMs)
        assertEquals("必须请求 seek 到 B−5s", 55_000L, (produced.first { it is LoopPageEffect.SeekTo } as LoopPageEffect.SeekTo).positionMs)
        assertFalse("不得把 55s 当成已实现的播放位置", ready.positionMs == 55_000L)
    }

    @Test
    fun `prefill finishing does not overwrite the position with a cosmetic target`() {
        val awaiting = ready(
            playback = PlaybackState.AwaitingPrefill(LoopPageMode.SEAM, 55_000L),
            mode = LoopPageMode.SEAM,
            positionMs = 41_000L,
            prefill = PrefillState.InProgress(0.5f),
            sourceEngineEnabled = false,
        )
        val (next, produced) = LoopPageReducer.reduce(awaiting, LoopPageEvent.PrefillReady)
        assertEquals(
            "预填完成只补 Play,位置等播放器采样",
            41_000L,
            (next as LoopPageState.Ready).positionMs,
        )
        assertEquals(listOf(LoopPageEffect.Play(LoopPageMode.SEAM, 55_000L)), produced)
    }

    @Test
    fun `preparing freezes the playhead at the last reported position`() {
        val state = ready(positionMs = 35_000L, playback = PlaybackState.Playing)
        // 准备期间:锚点 = 播放器最后报告的位置,loading 禁止外推/折返。
        assertEquals(
            35_000L,
            LoopPlayhead.interpolate(state, 35_000L, 1_000L, 9_000L, loading = true),
        )
        // 解除准备后从该位置继续走(而不是从目标位置开始)。
        assertEquals(
            35_000L + 500L,
            LoopPlayhead.interpolate(state, 35_000L, 1_000L, 1_500L, loading = false),
        )
    }

    // ---------------------------------------------------------------- 00032 sourceMode

    @Test
    fun `source policy treats full with prelude as m3 while engine is on`() {
        assertFalse(
            "FULL+A>0 表达不了前奏,必须 M3′",
            LoopPageSourcePolicy.usesSource(LoopPageMode.FULL, 12_000L, 200_000L, true),
        )
        assertTrue(
            "FULL+A=0 可以由 SOURCE 表达",
            LoopPageSourcePolicy.usesSource(LoopPageMode.FULL, 0L, 200_000L, true),
        )
        assertTrue(
            "LOOP_ONLY 可由 SOURCE 表达",
            LoopPageSourcePolicy.usesSource(LoopPageMode.LOOP_ONLY, 12_000L, 200_000L, true),
        )
        assertFalse(
            "FREE 没有循环窗口",
            LoopPageSourcePolicy.usesSource(LoopPageMode.FREE, 0L, 200_000L, true),
        )
        assertFalse(
            "引擎关闭一律 M3′",
            LoopPageSourcePolicy.usesSource(LoopPageMode.LOOP_ONLY, 12_000L, 200_000L, false),
        )
    }

    @Test
    fun `page and player share one source decision`() {
        val window = LoopWindow(songId, 12_000_000L, 200_000_000L)
        for (mode in PreviewMode.values()) {
            assertEquals(
                "页面与播放层必须同源判定 mode=" + mode,
                PreviewStartPlan.usesSource(mode, window, true),
                LoopPageSourcePolicy.usesSource(
                    mode.toPageMode(),
                    window.loopStartUs / 1_000L,
                    window.loopEndUs / 1_000L,
                    true,
                ),
            )
        }
    }

    @Test
    fun `switching to full with prelude recomputes sourceMode and starts prefill`() {
        val loopOnly = ready(mode = LoopPageMode.LOOP_ONLY, sourceEngineEnabled = true)
        assertTrue("LOOP_ONLY 起播应走 SOURCE", loopOnly.sourceMode)

        val (next, produced) = LoopPageReducer.reduce(
            loopOnly,
            LoopPageEvent.SwitchMode(LoopPageMode.FULL),
        )
        val ready = next as LoopPageState.Ready
        assertFalse("FULL+A>0 必须回 M3′", ready.sourceMode)
        assertTrue(
            "M3′ 必须真正启动预填(否则越过 B 静音)",
            produced.any { it is LoopPageEffect.StartPrefill },
        )
        assertTrue("旧 ring 失效,先取消旧预填", produced.any { it is LoopPageEffect.CancelPrefill })
        assertTrue("仍然要起播", produced.any { it is LoopPageEffect.Play })
    }

    @Test
    fun `candidate switch on full with prelude goes m3 even while engine is on`() {
        // 默认引擎(SOURCE 可用)下点候选:只要当前模式是 FULL 且 A>0,就必须按 M3′
        // 换窗口 + 真预填;否则旧实现会把它当 SOURCE,既不预填也清不掉"首块加载中"。
        val state = ready(
            mode = LoopPageMode.FULL,
            aMs = 12_000L,
            bMs = 120_000L,
            playback = PlaybackState.Playing,
            positionMs = 40_000L,
            sourceEngineEnabled = true,
        )
        assertFalse("FULL+A>0 起始就不是 SOURCE", state.sourceMode)
        val (next, produced) = LoopPageReducer.reduce(state, LoopPageEvent.SelectCandidate(1))
        val ready = next as LoopPageState.Ready
        assertFalse(ready.sourceMode)
        assertTrue(ready.playback is PlaybackState.AwaitingPrefill)
        assertEquals("播放中切候选先停旧输出", LoopPageEffect.Pause, produced.first())
        assertTrue(produced.any { it is LoopPageEffect.StartPrefill })
        assertTrue(produced.none { it is LoopPageEffect.ApplyWindow })
        assertEquals("指针仍停在播放器最后报告的位置", 40_000L, ready.positionMs)
    }

    @Test
    fun `switching to loop only stays on source without m3 prefill`() {
        val full = ready(
            mode = LoopPageMode.FULL,
            aMs = 0L,
            bMs = 60_000L,
            sourceEngineEnabled = true,
        )
        val (next, produced) = LoopPageReducer.reduce(
            full,
            LoopPageEvent.SwitchMode(LoopPageMode.LOOP_ONLY),
        )
        val ready = next as LoopPageState.Ready
        assertTrue("LOOP_ONLY 可由 SOURCE 表达", ready.sourceMode)
        assertTrue(produced.none { it is LoopPageEffect.StartPrefill })
        assertTrue(produced.none { it is LoopPageEffect.CancelPrefill })
        assertEquals(PrefillState.FirstBlockLoading, ready.prefill)
    }

    // ---------------------------------------------------------------- 抢占

    @Test
    fun `output preempted syncs playback to paused and cancels prefill`() {
        val state = ready(playback = PlaybackState.Playing)
        val (next, produced) = LoopPageReducer.reduce(state, LoopPageEvent.OutputPreempted)
        val ready = next as LoopPageState.Ready
        assertEquals("主播放抢占后页面必须显示暂停(不能半死态)", PlaybackState.Paused, ready.playback)
        assertEquals(PrefillState.NotStarted, ready.prefill)
        assertEquals(listOf(LoopPageEffect.CancelPrefill), produced)
    }

    @Test
    fun `page play button intent turns off immediately after preemption`() {
        // 结果页图标口径(ResultContent.playingIntent)= Playing || AwaitingPrefill。
        // 主播放抢占后它必须立刻变 false(显示"播放"而不是"暂停"),不能等用户再点一下。
        val playing = ready(playback = PlaybackState.Playing)
        val (paused, _) = LoopPageReducer.reduce(playing, LoopPageEvent.OutputPreempted)
        val ready = paused as LoopPageState.Ready
        val playingIntent = ready.playback is PlaybackState.Playing ||
            ready.playback is PlaybackState.AwaitingPrefill
        assertFalse("抢占后按钮必须显示「播放」", playingIntent)

        // 迟到的位置 tick / 首块事件不得把它弹回"在播"。
        val (ticked, tickEffects) = LoopPageReducer.reduce(ready, LoopPageEvent.Tick(12_345L))
        assertTrue(tickEffects.isEmpty())
        assertEquals(PlaybackState.Paused, (ticked as LoopPageState.Ready).playback)
        val (afterReady, readyEffects) = LoopPageReducer.reduce(ticked, LoopPageEvent.PrefillReady)
        assertTrue("暂停态的首块事件不得补 Play", readyEffects.none { it is LoopPageEffect.Play })
        assertEquals(PlaybackState.Paused, (afterReady as LoopPageState.Ready).playback)
    }

    @Test
    fun `output preempted while awaiting prefill also lands on paused`() {
        // 真机时序:主播放抢音频焦点时预览可能已先被焦点暂停(playWhenReady=false),
        // 但页面状态仍停在 AwaitingPrefill(播放意图) —— 也必须立刻显示 Paused。
        val awaiting = ready(
            mode = LoopPageMode.SEAM,
            playback = PlaybackState.AwaitingPrefill(LoopPageMode.SEAM, 55_000L),
            positionMs = 41_000L,
            prefill = PrefillState.InProgress(0.4f),
            sourceEngineEnabled = false,
        )
        val (next, produced) = LoopPageReducer.reduce(awaiting, LoopPageEvent.OutputPreempted)
        val ready = next as LoopPageState.Ready
        assertEquals(PlaybackState.Paused, ready.playback)
        assertEquals(PrefillState.NotStarted, ready.prefill)
        assertEquals(listOf(LoopPageEffect.CancelPrefill), produced)
        assertEquals("指针仍停在最后报告的位置", 41_000L, ready.positionMs)
    }

    @Test
    fun `repeated output preempted events keep the page paused`() {
        // StateFlow 代号可能重复驱动同一个事件:第一次 Playing→Paused,之后必须恒等 no-op,
        // 不能来回弹成 Playing/AwaitingPrefill。
        val playing = ready(playback = PlaybackState.Playing)
        val (paused, _) = LoopPageReducer.reduce(playing, LoopPageEvent.OutputPreempted)
        assertSame(
            "已经 Paused 后重复收到抢占事件必须恒等",
            paused,
            LoopPageReducer.reduce(paused, LoopPageEvent.OutputPreempted).first,
        )
    }

    @Test
    fun `output preempted while already paused is a no-op`() {
        val paused = ready(playback = PlaybackState.Paused)
        val (next, produced) = LoopPageReducer.reduce(paused, LoopPageEvent.OutputPreempted)
        assertSame(paused, next)
        assertTrue(produced.isEmpty())
    }

    @Test
    fun `free mode candidate switch never writes a prefill window`() {
        val state = ready(
            mode = LoopPageMode.FREE,
            aMs = 10_000L,
            bMs = 40_000L,
            playback = PlaybackState.Paused,
            sourceEngineEnabled = true,
        )
        val (next, produced) = LoopPageReducer.reduce(state, LoopPageEvent.SelectCandidate(1))
        val ready = next as LoopPageState.Ready
        assertEquals(PlaybackState.Paused, ready.playback)
        assertFalse("FREE 没有循环窗口", ready.sourceMode)
        assertTrue("FREE 不需要环缓冲预填", produced.none { it is LoopPageEffect.StartPrefill })
        assertTrue(produced.none { it is LoopPageEffect.CancelPrefill })
        assertTrue("FREE 也必须是新窗口(窗口记录)而不是旧 A/B", produced.any { it is LoopPageEffect.ApplyWindow })
        assertEquals("不会把窗口换成不存在的预填窗口", LoopPageMode.FREE, ready.mode)
        assertEquals(LoopPageSourcePolicy.usesSource(LoopPageMode.FREE, ready.aMs, ready.bMs, true), ready.sourceMode)
    }

    @Test
    fun `m3 resume from paused starts prefill so a mid-loop resume can loop at b`() {
        val paused = ready(
            playback = PlaybackState.Paused,
            prefill = PrefillState.NotStarted,
            sourceEngineEnabled = false,
        )
        val (next, produced) = LoopPageReducer.reduce(paused, LoopPageEvent.TogglePlay)
        val ready = next as LoopPageState.Ready
        assertEquals(PlaybackState.Playing, ready.playback)
        assertEquals(listOf(LoopPageEffect.Play(LoopPageMode.FULL, paused.positionMs), LoopPageEffect.StartPrefill(ready.window())), produced)
    }
}
