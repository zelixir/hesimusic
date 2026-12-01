package com.zjr.hesimusic.ui.loop.state

import com.zjr.hesimusic.loop.LoopWindow
import com.zjr.hesimusic.loop.analysis.LoopCandidateKt
import kotlin.math.roundToLong

/**
 * 分析/预览页的**纯模型**状态机（第一轮：只做模型与矩阵测试，不接 UI）。
 *
 * 设计目标：把原先散落在 LoopViewModel 多个 `mutableStateOf`/`StateFlow` 字段里的
 * mode / isPlaying / ringPreparing / candidates / selectedCandidate / A-B / dragging /
 * confirmed / prefill / position 收敛成**一个不可变状态**，所有副作用只以
 * [LoopPageEffect] 声明，由 [LoopPageReducer] 纯函数计算。
 *
 * 本文件禁止依赖 Android / 播放器 / DB：只允许 [LoopWindow] 与 [LoopCandidateKt]
 * 这两个纯数据模型。
 */

/** 四种试听模式。与 ui/loop/PreviewPlayer.kt 的 PreviewMode 一一对应（接 UI 时做映射）。 */
enum class LoopPageMode {
    FULL,
    LOOP_ONLY,
    SEAM,
    FREE,
}

/** 拖拽手柄。 */
enum class LoopHandle { A, B }

/** 分析阶段：解码（0→0.5）/ 候选分析（0.5→1.0）。 */
enum class AnalysisPhase { DECODING, ANALYZING }

/**
 * 后台环缓冲预填状态。
 *
 * - [NotStarted]：未开始（无候选 / 刚进入 Ready 且没有窗口）；
 * - [InProgress]：解码预填中；coveredMs/totalMs 供 UI 显示「准备环缓冲 8s/12s」；
 * - [Partial]：**前缀已就绪**（长窗口只填 [A, A+12s)），可起播；后台/整环可能仍未完整；
 * - [Ready]：当前提交窗口的 ring 已完整；
 * - [Failed]：预填失败（UI 保留降级路径，不阻塞试听）。
 */
sealed interface PrefillState {
    data object NotStarted : PrefillState
    data class InProgress(
        val progress: Float = 0f,
        val coveredMs: Long = 0L,
        val totalMs: Long = 0L,
    ) : PrefillState
    data class Partial(
        val coveredMs: Long,
        val totalMs: Long,
    ) : PrefillState
    data object Ready : PrefillState
    data class Failed(val message: String) : PrefillState

    /**
     * SOURCE 模式：首块 PCM 加载中（1 秒块，通常 20~40ms）。
     * 不阻塞播放按钮/拖动；UI 只在超过 300ms 时短暂提示。
     */
    data object FirstBlockLoading : PrefillState
}

/**
 * 播放状态。
 *
 * [AwaitingPrefill] 是 00009 的核心建模：换窗口/换候选后，在预填完成前**不允许**
 * 声称有音频输出；预填就绪（或失败降级）后 **必须** 产生 [LoopPageEffect.Play]。
 * 模型允许 Tick 继续更新位置；当前 UI 在 AwaitingPrefill 时冻结展示位置，
 * 避免出现“进度条在动但没声音”的假象。
 */
sealed interface PlaybackState {
    data object Stopped : PlaybackState
    data object Playing : PlaybackState
    data object Paused : PlaybackState
    data class AwaitingPrefill(
        val resumeMode: LoopPageMode,
        val resumeAtMs: Long,
    ) : PlaybackState
}

/** 拖拽状态。拖动中只改视觉 A/B，松手后的 CommitWindow 才应用窗口。 */
sealed interface DragState {
    data object Idle : DragState
    data class Dragging(val handle: LoopHandle, val ms: Long) : DragState
}

/**
 * 页面顶层状态。
 *
 * 关键不变量（见 LoopPageReducerTest 的矩阵不变量测试）：
 * - [Ready] 中 `0 <= aMs < bMs <= durationMs` 且 `bMs - aMs >= MIN_LOOP_LENGTH_MS`；
 * - `positionMs in [0, durationMs]`；
 * - 有候选时 `selectedCandidate in candidates.indices`，无候选时为 0；
 * - `drag == Dragging(A, ms)` 时 `aMs == ms`，B 同理；
 * - `playback is AwaitingPrefill` 时 `prefill is InProgress`（因此必定有一个后续
 *   PrefillReady/PrefillFailed 会补发 Play，杜绝「位置在动但无输出」）。
 */
sealed interface LoopPageState {
    /** 首帧骨架 / 入口解析中（歌曲查询、song_loop 查询）。 */
    data object Loading : LoopPageState

    /** 解码 / 分析中。进度已 clamp 到 [0,1]。 */
    data class Analyzing(
        val phase: AnalysisPhase,
        val progress: Float,
    ) : LoopPageState

    /** 结果页（可试听、可拖拽、可保存）。 */
    data class Ready(
        val songId: Long,
        val durationMs: Long,
        val sampleRate: Int,
        val mode: LoopPageMode,
        val aMs: Long,
        val bMs: Long,
        val candidates: List<LoopCandidateKt>,
        val selectedCandidate: Int,
        val confirmed: Boolean,
        val prefill: PrefillState,
        val playback: PlaybackState,
        val positionMs: Long,
        val drag: DragState,
        /** true = 当前页由 SOURCE 数据源驱动（预览页专用；M3′ 模式为 false）。 */
        val sourceMode: Boolean = false,
        /**
         * true = 循环区外自由试听(issue 00023)。
         *
         * 用户把播放头拖到 [aMs, bMs) 之外时置 true:循环窗口不生效,按**文件时间**播放,
         * 进度条/播放头都是真实媒体时间(不折返);拖回区间内(或显式点模式/选候选)自动恢复循环。
         *
         * 语义取舍(见 PreviewPlayer.seekToDisplayMs 注释):
         * - 区外 seek **允许且必须落到用户点的位置** —— 分析页的核心动作就是试听别的小节来调 A/B,
         *   把目标折回 [A,B) 等于让"其它段落"无法试听;
         * - 回 [A,B) 内的 seek **自动恢复循环**(同一 A/B/模式),因为这一次 seek 的意图就是
         *   "回到循环区",没有理由再让用户手动点一次模式;
         * - 自然播放(不 seek)穿过 A/B 不会自动恢复循环:自由试听就是要连续听完某一段,
         *   播到区间里突然开始环回会打断试听。
         */
        val auditionOutside: Boolean = false,
        /**
         * 全局引擎开关快照(SOURCE 数据源是否可用)。
         *
         * 与 [sourceMode] 的区别:**这是能力开关,[sourceMode] 是当前模式/窗口的实际结果**。
         * 例如引擎开(SOURCE 可用)但「完整循环」且 A>0 时,SOURCE 时间轴 T=0 恒等于 A,
         * 表达不了 0..A 前奏 → 实际必须走 M3′,所以 sourceMode=false。
         * 旧实现把全局开关直接当 sourceMode,导致页面不启动 M3′ 预填、卡"首块加载中"
         * 并且在 B 点后静音(issue 00032)。
         */
        val sourceEngineEnabled: Boolean = sourceMode,
    ) : LoopPageState

    /** 分析失败 / 入口守卫失败（未找到歌曲、CUE 分轨等）。 */
    data class Failed(val message: String) : LoopPageState
}

/** 页面事件（UI 只派发事件，不直接改状态）。 */
sealed interface LoopPageEvent {
    /**
     * 进入页面。
     *
     * @param hasSavedResult true = 已有 song_loop 行，VM 会加载后派发 [AnalysisDone]；
     *                       false = 无行，reducer 直接进入 Analyzing 并要求 [LoopPageEffect.RestartAnalysis]。
     */
    data class Enter(val hasSavedResult: Boolean) : LoopPageEvent

    data class AnalysisProgress(
        val phase: AnalysisPhase,
        val progress: Float,
    ) : LoopPageEvent

    /**
     * 分析完成 / 从 `song_loop` 行恢复结果页。
     *
     * @param selectedCandidate 恢复时的初始选中下标(issue 00016:重进页面要停在已确认那个候选);
     *   越界自动夹到 `0..size-1`,空列表时为 0。新分析路径不传(默认 0 = score 最优)。
     */
    data class AnalysisDone(
        val songId: Long,
        val candidates: List<LoopCandidateKt>,
        val sampleRate: Int,
        val durationMs: Long,
        val confirmed: Boolean = false,
        val selectedCandidate: Int = 0,
        /** true = 页面使用 SOURCE 数据源（不启动环缓冲预填）。 */
        val sourceMode: Boolean = false,
    ) : LoopPageEvent

    data class AnalysisFailed(val message: String) : LoopPageEvent

    data object Retry : LoopPageEvent

    /** 页内「重新分析」:Loading / Ready / Failed 都可进入 Analyzing;Analyzing 时 no-op。 */
    data object ManualReanalyze : LoopPageEvent

    data class SelectCandidate(val index: Int) : LoopPageEvent

    data class DragAStart(val ms: Long) : LoopPageEvent
    data class DragAMove(val ms: Long) : LoopPageEvent
    data object DragAEnd : LoopPageEvent
    data class DragBStart(val ms: Long) : LoopPageEvent
    data class DragBMove(val ms: Long) : LoopPageEvent
    data object DragBEnd : LoopPageEvent

    /** 松手后应用当前 A/B（拖拽期间只改视觉，不发窗口副作用）。 */
    data object CommitWindow : LoopPageEvent

    data class SwitchMode(val mode: LoopPageMode) : LoopPageEvent

    data object TogglePlay : LoopPageEvent

    /**
     * 停止:暂停并回到当前模式起点(契约:停止后不得自动恢复播放)。
     *
     * 单次原子迁移,替代旧的 TogglePlay+Seek 两步派发 —— 两步之间若插入迟到事件
     * (PrefillReady / 首块 / 旧 A-B 回调),播放状态可能被改回 Playing,用户听到
     * "点停止后自己又播起来"(#84 回归)。同时禁止进入区外自由试听。
     */
    data object Stop : LoopPageEvent

    /** 播放器位置 tick（展示口径）。 */
    data class Tick(val positionMs: Long) : LoopPageEvent

    /**
     * 预览被**另一路开始出声**（主播放起播）抢占,播放器已被强制暂停。
     *
     * issue 00034:页面必须同步为 Paused,不能留下"界面显示在播、实际没声"的半死态。
     */
    data object OutputPreempted : LoopPageEvent

    data object PrefillStarted : LoopPageEvent
    data class PrefillProgress(
        val progress: Float,
        val coveredMs: Long = 0L,
        val totalMs: Long = 0L,
    ) : LoopPageEvent

    /** 长窗口只填前缀时的“可起播”信号；效果与 PrefillReady 一样（Awaiting 时补 Play）。 */
    data class PrefillPartialReady(
        val coveredMs: Long,
        val totalMs: Long,
    ) : LoopPageEvent

    data object PrefillReady : LoopPageEvent
    data class PrefillFailed(val message: String) : LoopPageEvent

    data object ConfirmAndSave : LoopPageEvent
    data object Demote : LoopPageEvent
    data object Delete : LoopPageEvent
    data object Back : LoopPageEvent

    /** 波形点击 / 「◀ A」/「◀ B−3s」等显式 seek（不自动开始播放）。 */
    data class Seek(val positionMs: Long) : LoopPageEvent
}

/** 页面要执行的副作用（由接 UI 层的 effect runner 执行；模型自身不执行）。 */
sealed interface LoopPageEffect {
    /** 按模式从 startMs 起播。 */
    data class Play(val mode: LoopPageMode, val startMs: Long) : LoopPageEffect

    data object Pause : LoopPageEffect

    /** 展示口径 seek。 */
    data class SeekTo(val positionMs: Long) : LoopPageEffect

    /**
     * 停止/回模式起点:暂停后的重定位。
     *
     * 与 [SeekTo] 的唯一区别:**禁止**进入区外自由试听。旧实现里停止回 LOOP_ONLY 的
     * A−300ms 预卷落在窗口外,被 seek 策略判成 FREE_ENTER → 换原生整曲源 → 暂停态
     * sink 仍周期性写帧(#84 回归);停止不应改变试听模式。
     */
    data class RewindTo(val positionMs: Long) : LoopPageEffect

    /** 为 window 启动后台环缓冲预填。 */
    data class StartPrefill(val window: LoopWindow) : LoopPageEffect

    /** 取消正在进行的预填（新窗口/新候选会让旧预填失效）。 */
    data object CancelPrefill : LoopPageEffect

    /** SOURCE 模式：把新 A/B 应用到数据源（新 timeline/cache key，不重建 player）。 */
    data class ApplyWindow(val window: LoopWindow) : LoopPageEffect

    data class PersistConfirm(val songId: Long, val window: LoopWindow) : LoopPageEffect
    data class PersistDemote(val songId: Long) : LoopPageEffect
    data class PersistDelete(val songId: Long) : LoopPageEffect

    data class Toast(val text: String) : LoopPageEffect

    data object NavigateBack : LoopPageEffect

    data object RestartAnalysis : LoopPageEffect
}

/**
 * 页面 reducer：**纯函数**，不碰 Android / 播放器 / DB。
 *
 * 约定：
 * - 非法/重复/过期事件一律返回**同一个 state 实例** + 空 effect（矩阵测试用 assertSame 断言恒等）；
 * - 允许的转换返回新 state + 有序 effect 列表；
 * - [LoopPageEvent.Back] 对所有状态都有效，返回原 state + [LoopPageEffect.NavigateBack]。
 */
object LoopPageReducer {

    /** 与 PreviewPlayer.MIN_LOOP_LENGTH_MS 保持一致。 */
    const val MIN_LOOP_LENGTH_MS = 500L

    /** 与 PreviewPlayer.SEAM_LEAD_MS 保持一致：接缝检查从 B−3s 起播。 */
    const val SEAM_LEAD_MS = 3_000L

    /** 与 PreviewPlayer.LOOP_PREROLL_MS 保持一致。 */
    const val LOOP_PREROLL_MS = 300L

    /** 预填失败降级播放时的提示文案。 */
    const val PREFILL_FALLBACK_TOAST = "环缓冲准备失败，已按直通播放"

    fun reduce(
        state: LoopPageState,
        event: LoopPageEvent,
    ): Pair<LoopPageState, List<LoopPageEffect>> {
        if (event is LoopPageEvent.Back) {
            return state to listOf(LoopPageEffect.NavigateBack)
        }
        if (event is LoopPageEvent.ManualReanalyze) {
            return when (state) {
                is LoopPageState.Analyzing -> noEffects(state)
                is LoopPageState.Ready -> {
                    // 场景 #86:Ready 中重新分析 = 页面切去分析骨架,旧预览必须**立刻停住**,
                    // 否则用户看不见预览页,却能听到它在继续写帧(看不见的预览声)。
                    // Pause 停音频输出并关 SOURCE 闸门;CancelPrefill 停后台预填解码。
                    LoopPageState.Analyzing(AnalysisPhase.DECODING, 0f) to listOf(
                        LoopPageEffect.Pause,
                        LoopPageEffect.CancelPrefill,
                        LoopPageEffect.RestartAnalysis,
                    )
                }
                // Loading/Failed 没有预览可停(从未 Ready 过),保持原行为。
                else -> LoopPageState.Analyzing(AnalysisPhase.DECODING, 0f) to
                    listOf(LoopPageEffect.RestartAnalysis)
            }
        }
        return when (state) {
            is LoopPageState.Loading -> reduceLoading(state, event)
            is LoopPageState.Analyzing -> reduceAnalyzing(state, event)
            is LoopPageState.Ready -> reduceReady(state, event)
            is LoopPageState.Failed -> reduceFailed(state, event)
        }
    }

    // ------------------------------------------------------------------ 非 Ready

    private fun reduceLoading(
        state: LoopPageState.Loading,
        event: LoopPageEvent,
    ): Pair<LoopPageState, List<LoopPageEffect>> = when (event) {
        is LoopPageEvent.Enter -> if (event.hasSavedResult) {
            noEffects(state)
        } else {
            LoopPageState.Analyzing(AnalysisPhase.DECODING, 0f) to listOf(LoopPageEffect.RestartAnalysis)
        }

        is LoopPageEvent.AnalysisProgress ->
            LoopPageState.Analyzing(event.phase, clampProgress(event.progress)) to emptyList()

        is LoopPageEvent.AnalysisDone -> analysisDone(event)

        is LoopPageEvent.AnalysisFailed -> LoopPageState.Failed(event.message) to emptyList()

        else -> noEffects(state)
    }

    private fun reduceAnalyzing(
        state: LoopPageState.Analyzing,
        event: LoopPageEvent,
    ): Pair<LoopPageState, List<LoopPageEffect>> = when (event) {
        is LoopPageEvent.AnalysisProgress ->
            LoopPageState.Analyzing(event.phase, clampProgress(event.progress)) to emptyList()

        is LoopPageEvent.AnalysisDone -> analysisDone(event)

        is LoopPageEvent.AnalysisFailed -> LoopPageState.Failed(event.message) to emptyList()

        else -> noEffects(state)
    }

    private fun reduceFailed(
        state: LoopPageState.Failed,
        event: LoopPageEvent,
    ): Pair<LoopPageState, List<LoopPageEffect>> = when (event) {
        LoopPageEvent.Retry ->
            LoopPageState.Analyzing(AnalysisPhase.DECODING, 0f) to listOf(LoopPageEffect.RestartAnalysis)

        else -> noEffects(state)
    }

    private fun analysisDone(
        event: LoopPageEvent.AnalysisDone,
    ): Pair<LoopPageState, List<LoopPageEffect>> {
        val duration = maxOf(event.durationMs, MIN_LOOP_LENGTH_MS + 1L)
        // issue 00016:恢复路径可能要求"选中已确认那个候选"(而不是 score 最优的第 0 个),
        // 越界一律夹回合法区间;空列表时 selectedCandidate 恒为 0(不变量见 Ready 注释)。
        val selected = event.selectedCandidate
            .coerceIn(0, (event.candidates.size - 1).coerceAtLeast(0))
        val chosen = event.candidates.getOrNull(selected)
        val (aMs, bMs) = if (chosen != null) {
            candidateWindowMs(chosen, event.sampleRate, duration)
        } else {
            0L to duration
        }
        // issue 00032:event.sourceMode 是**引擎开关**,不是"本页实际走 SOURCE"。
        // 完整循环且 A>0 时 SOURCE 表达不了前奏,必须按 M3′ 处理并启动预填。
        val engineEnabled = event.sourceMode
        val sourceMode = LoopPageSourcePolicy.usesSource(
            mode = LoopPageMode.FULL,
            aMs = aMs,
            bMs = bMs,
            engineEnabled = engineEnabled,
        )
        val ready = LoopPageState.Ready(
            songId = event.songId,
            durationMs = duration,
            sampleRate = event.sampleRate,
            mode = LoopPageMode.FULL,
            aMs = aMs,
            bMs = bMs,
            candidates = event.candidates,
            selectedCandidate = selected,
            confirmed = event.confirmed,
            // M3′：预填由 StartPrefill effect 真正启动(播放器未 prepared 时 VM 会推迟)，
            // 因此这里先 NotStarted;PrefillStarted 再进入 InProgress。
            // SOURCE：没有环缓冲预填，首块由数据源按需解码。
            prefill = PrefillState.NotStarted,
            playback = PlaybackState.Stopped,
            positionMs = 0L,
            drag = DragState.Idle,
            sourceMode = sourceMode,
            sourceEngineEnabled = engineEnabled,
        )
        // 场景 #86:重新分析完成后窗口可能变了。必须把新窗口应用到预览播放器,
        // 否则下一次 play 会沿用旧 A/B(页面显示新候选、耳朵却听旧区间)。
        val effects = mutableListOf<LoopPageEffect>(LoopPageEffect.ApplyWindow(ready.window()))
        if (chosen != null && !ready.sourceMode) {
            // FULL+A>0/引擎关闭:M3′ 必须真的预填;否则 ring 前缀为空,越过 B 无法环回
            // → 静音但进度条照走(issue 00032)。
            effects += LoopPageEffect.StartPrefill(ready.window())
        }
        return ready to effects
    }

    // ------------------------------------------------------------------ Ready

    private fun reduceReady(
        state: LoopPageState.Ready,
        event: LoopPageEvent,
    ): Pair<LoopPageState, List<LoopPageEffect>> = when (event) {
        is LoopPageEvent.SelectCandidate -> selectCandidate(state, event.index)

        is LoopPageEvent.DragAStart -> dragStart(state, LoopHandle.A, event.ms)
        is LoopPageEvent.DragAMove -> dragMove(state, LoopHandle.A, event.ms)
        LoopPageEvent.DragAEnd -> dragEnd(state, LoopHandle.A)

        is LoopPageEvent.DragBStart -> dragStart(state, LoopHandle.B, event.ms)
        is LoopPageEvent.DragBMove -> dragMove(state, LoopHandle.B, event.ms)
        LoopPageEvent.DragBEnd -> dragEnd(state, LoopHandle.B)

        LoopPageEvent.CommitWindow -> commitWindow(state)

        is LoopPageEvent.SwitchMode -> switchMode(state, event.mode)

        LoopPageEvent.TogglePlay -> togglePlay(state)

        LoopPageEvent.Stop -> stopPlayback(state)

        is LoopPageEvent.Tick -> tick(state, event.positionMs)

        LoopPageEvent.PrefillStarted -> prefillStarted(state)
        is LoopPageEvent.PrefillProgress ->
            prefillProgress(state, event.progress, event.coveredMs, event.totalMs)

        is LoopPageEvent.PrefillPartialReady ->
            prefillPartialReady(state, event.coveredMs, event.totalMs)

        LoopPageEvent.PrefillReady -> prefillReady(state)
        is LoopPageEvent.PrefillFailed -> prefillFailed(state, event.message)

        LoopPageEvent.ConfirmAndSave -> confirmAndSave(state)

        LoopPageEvent.Demote -> demote(state)
        LoopPageEvent.Delete -> delete(state)

        is LoopPageEvent.Seek -> seek(state, event.positionMs)

        LoopPageEvent.OutputPreempted -> outputPreempted(state)

        else -> noEffects(state)
    }

    private fun selectCandidate(
        state: LoopPageState.Ready,
        index: Int,
    ): Pair<LoopPageState, List<LoopPageEffect>> {
        val candidate = state.candidates.getOrNull(index) ?: return noEffects(state)
        val (aMs, bMs) = candidateWindowMs(candidate, state.sampleRate, state.durationMs)
        val startMs = modeStartMs(state.mode, aMs, bMs)
        val sourceMode = LoopPageSourcePolicy.usesSource(
            mode = state.mode,
            aMs = aMs,
            bMs = bMs,
            engineEnabled = state.sourceEngineEnabled,
        )

        // issue 00034:切候选**只换预览目标,不改播放状态**。
        // - Playing(播放意图)→ 换窗口后继续(SOURCE 走首块事件;M3′ 等新 ring,完成必补 Play);
        // - AwaitingPrefill(已在等 M3′ ring)→ 把等待点挪到新候选起点(仍是播放意图);
        // - Paused / Stopped → **保持暂停/停止**,只把窗口与播放器位置换到新候选起点,绝不自动起播。
        val wantsSound = state.playback is PlaybackState.Playing ||
            state.playback is PlaybackState.AwaitingPrefill
        val playback = when {
            !sourceMode && state.playback is PlaybackState.Playing ->
                PlaybackState.AwaitingPrefill(state.mode, startMs)

            state.playback is PlaybackState.AwaitingPrefill ->
                PlaybackState.AwaitingPrefill(state.mode, startMs)

            else -> state.playback
        }
        val next = state.copy(
            selectedCandidate = index,
            aMs = aMs,
            bMs = bMs,
            // 指针不再先跳到目标:位置只由播放器报告的新采样更新(issue 00033)。
            drag = DragState.Idle,
            sourceMode = sourceMode,
            prefill = when {
                state.mode == LoopPageMode.FREE -> PrefillState.NotStarted
                sourceMode -> if (wantsSound) PrefillState.FirstBlockLoading else PrefillState.NotStarted
                wantsSound -> PrefillState.InProgress(0f)
                // 暂停/停止:M3′ 的 ring 只对新窗口有效;起播时由 Play 重新捕获,
                // 这里不假装"正在准备"(否则会留下永远清不掉的准备提示)。
                else -> PrefillState.NotStarted
            },
            playback = playback,
            // 选候选是明确的循环试听意图:从自由试听回到循环。
            auditionOutside = false,
        )
        val effects = mutableListOf<LoopPageEffect>()
        if (sourceMode || state.mode == LoopPageMode.FREE) {
            // SOURCE:新窗口 = 新 cache key,立即 seek;播放意图时直接续播(首块事件只清提示)。
            // FREE:没有循环窗口,FREE 的播放器窗口恒为 null,不能给它写预填窗口。
            effects += LoopPageEffect.ApplyWindow(next.window())
            effects += LoopPageEffect.SeekTo(startMs)
            if (wantsSound) effects += LoopPageEffect.Play(state.mode, startMs)
        } else {
            // M3′:新窗口使旧 ring 失效,必须先真正预填;Play 由预填完成补发(00009)。
            // 播放中切候选时**先暂停**再准备:若让播放器继续跑旧内容又提前 seek 到新起点,
            // 预填完成后的 Play(start) 会把同一小段再播一遍(issue 00035 的"同一段播两次")。
            // 页面 playback 仍是 Playing/AwaitingPrefill(播放意图),不是 Paused。
            if (wantsSound) effects += LoopPageEffect.Pause
            effects += LoopPageEffect.CancelPrefill
            effects += LoopPageEffect.StartPrefill(next.window())
            effects += LoopPageEffect.SeekTo(startMs)
        }
        return next to effects
    }

    private fun dragStart(
        state: LoopPageState.Ready,
        handle: LoopHandle,
        ms: Long,
    ): Pair<LoopPageState, List<LoopPageEffect>> {
        if (state.drag != DragState.Idle) return noEffects(state)
        return when (handle) {
            LoopHandle.A -> {
                val aMs = clampA(state, ms)
                state.copy(aMs = aMs, drag = DragState.Dragging(LoopHandle.A, aMs)) to emptyList()
            }

            LoopHandle.B -> {
                val bMs = clampB(state, ms)
                state.copy(bMs = bMs, drag = DragState.Dragging(LoopHandle.B, bMs)) to emptyList()
            }
        }
    }

    private fun dragMove(
        state: LoopPageState.Ready,
        handle: LoopHandle,
        ms: Long,
    ): Pair<LoopPageState, List<LoopPageEffect>> {
        val dragging = state.drag as? DragState.Dragging ?: return noEffects(state)
        if (dragging.handle != handle) return noEffects(state)
        return when (handle) {
            LoopHandle.A -> {
                val aMs = clampA(state, ms)
                state.copy(aMs = aMs, drag = DragState.Dragging(LoopHandle.A, aMs)) to emptyList()
            }

            LoopHandle.B -> {
                val bMs = clampB(state, ms)
                state.copy(bMs = bMs, drag = DragState.Dragging(LoopHandle.B, bMs)) to emptyList()
            }
        }
    }

    private fun dragEnd(
        state: LoopPageState.Ready,
        handle: LoopHandle,
    ): Pair<LoopPageState, List<LoopPageEffect>> {
        val dragging = state.drag as? DragState.Dragging ?: return noEffects(state)
        if (dragging.handle != handle) return noEffects(state)
        return state.copy(drag = DragState.Idle) to emptyList()
    }

    private fun commitWindow(
        state: LoopPageState.Ready,
    ): Pair<LoopPageState, List<LoopPageEffect>> {
        val sourceMode = LoopPageSourcePolicy.usesSource(
            mode = state.mode,
            aMs = state.aMs,
            bMs = state.bMs,
            engineEnabled = state.sourceEngineEnabled,
        )
        if (state.auditionOutside) {
            // 自由试听中松手改 A/B:只落窗口(拖拽事件已更新 aMs/bMs),不 seek、不重装源 ——
            // 否则播放头会从"区外试听位置"被拽回 A,等于把用户刚拖到的位置夹掉。
            // ApplyWindow 仅同步窗口记录(播放器在自由试听里 defer 它,不换源),
            // 保证"返回区间"的判定用的是**新的** A/B。
            val next = state.copy(drag = DragState.Idle, sourceMode = sourceMode)
            return next to listOf(LoopPageEffect.ApplyWindow(next.window()))
        }
        val startMs = modeStartMs(state.mode, state.aMs, state.bMs)
        val wantsSound = state.playback is PlaybackState.Playing ||
            state.playback is PlaybackState.AwaitingPrefill

        // 指针不先跳:位置只由播放器报告的新采样更新(issue 00033)。
        val next = state.copy(
            drag = DragState.Idle,
            sourceMode = sourceMode,
            // 播放中/等待预填:开始新预填;暂停/停止:不假装准备,起播时再捕获。
            prefill = when {
                state.mode == LoopPageMode.FREE -> PrefillState.NotStarted
                sourceMode -> if (wantsSound) PrefillState.FirstBlockLoading else PrefillState.NotStarted
                wantsSound -> PrefillState.InProgress(0f)
                else -> PrefillState.NotStarted
            },
            // 00009:新窗口会让旧 ring 失效。M3′ 播放中/已在等预填 → 继续等新预填,
            // 预填完成后补发 Play;暂停/停止态保持原状(只应用窗口,不擅自起播)。
            playback = when {
                !sourceMode && state.playback is PlaybackState.Playing ->
                    PlaybackState.AwaitingPrefill(state.mode, startMs)

                state.playback is PlaybackState.AwaitingPrefill ->
                    PlaybackState.AwaitingPrefill(state.mode, startMs)

                else -> state.playback
            },
        )
        val effects = mutableListOf<LoopPageEffect>()
        if (sourceMode || state.mode == LoopPageMode.FREE) {
            effects += LoopPageEffect.ApplyWindow(next.window())
            effects += LoopPageEffect.SeekTo(startMs)
            if (wantsSound) effects += LoopPageEffect.Play(state.mode, startMs)
        } else {
            // 同 selectCandidate:播放中改窗口先暂停,等新 ring 就绪后一次性 Play,
            // 避免"旧位置播一段 → seek 到新起点 → 预填完成又 seek 回来"的重复片段。
            if (wantsSound) effects += LoopPageEffect.Pause
            effects += LoopPageEffect.CancelPrefill
            effects += LoopPageEffect.StartPrefill(next.window())
            effects += LoopPageEffect.SeekTo(startMs)
        }
        return next to effects
    }

    private fun switchMode(
        state: LoopPageState.Ready,
        mode: LoopPageMode,
    ): Pair<LoopPageState, List<LoopPageEffect>> {
        // 拖拽中的模式点击非法:先松手再切模式,避免丢拖拽状态。
        if (state.drag != DragState.Idle) return noEffects(state)

        // 00008(用户口径):重复点击「接缝检查」必须每次都回到 B−3s 重新起播。
        // 同模式也统一产出 SeekTo + Play;由 effect runner 保证同批 SeekTo 后
        // Play 不再二次 raw seek(只 seekToDisplayMs 一次并继续播放,不 release)。
        val startMs = modeStartMs(mode, state.aMs, state.bMs)
        // issue 00032:引擎开着不代表本模式走 SOURCE —— FULL+A>0 表达不了前奏,必须 M3′。
        val sourceMode = LoopPageSourcePolicy.usesSource(
            mode = mode,
            aMs = state.aMs,
            bMs = state.bMs,
            engineEnabled = state.sourceEngineEnabled,
        )
        val next = state.copy(
            mode = mode,
            playback = PlaybackState.Playing,
            // 指针不再先跳到模式起点:准备期间显示"准备中",位置等播放器新采样(issue 00033)。
            // 点模式 = 明确的循环试听意图:从自由试听回到循环(自由模式本身也不再需要该标记)。
            auditionOutside = false,
            sourceMode = sourceMode,
            prefill = when {
                mode == LoopPageMode.FREE -> PrefillState.NotStarted
                sourceMode -> PrefillState.FirstBlockLoading
                // M3′:新模式可能换窗口/换引擎,旧 ring 不可信,等 StartPrefill 的进度。
                else -> PrefillState.InProgress(0f)
            },
        )
        val effects = mutableListOf<LoopPageEffect>()
        if (!sourceMode && mode != LoopPageMode.FREE) {
            // 旧 ring 属于别的模式/窗口,先取消再按新窗口预填;否则 FULL+A>0 冷启动时
            // ring 前缀为空,越过 B 无法环回 = 静音但进度照走(issue 00032)。
            effects += LoopPageEffect.CancelPrefill
        }
        effects += LoopPageEffect.SeekTo(startMs)
        effects += LoopPageEffect.Play(mode, startMs)
        if (!sourceMode && mode != LoopPageMode.FREE) {
            // Play 先把 sink/播放器准备好,紧接着启动预填(VM 在未 prepare 时会推迟到 Play 之后)。
            effects += LoopPageEffect.StartPrefill(next.window())
        }
        return next to effects
    }

    private fun togglePlay(
        state: LoopPageState.Ready,
    ): Pair<LoopPageState, List<LoopPageEffect>> = when (state.playback) {
        PlaybackState.Playing -> state.copy(playback = PlaybackState.Paused) to listOf(LoopPageEffect.Pause)
        is PlaybackState.AwaitingPrefill -> state.copy(playback = PlaybackState.Paused) to listOf(LoopPageEffect.Pause)
        PlaybackState.Paused, PlaybackState.Stopped -> {
            val sourceMode = LoopPageSourcePolicy.usesSource(
                mode = state.mode,
                aMs = state.aMs,
                bMs = state.bMs,
                engineEnabled = state.sourceEngineEnabled,
            )
            val needsPrefill = !sourceMode && state.mode != LoopPageMode.FREE
            val next = state.copy(
                sourceMode = sourceMode,
                playback = PlaybackState.Playing,
                prefill = when {
                    state.mode == LoopPageMode.FREE -> PrefillState.NotStarted
                    sourceMode -> PrefillState.FirstBlockLoading
                    // issue 00032:从暂停/停止起播同样要有环缓冲;否则从区间中部起播
                    // 前缀为空,越过 B 无法环回(静音但进度条照走)。
                    else -> PrefillState.InProgress(0f)
                },
            )
            val effects = mutableListOf<LoopPageEffect>()
            effects += LoopPageEffect.Play(state.mode, state.positionMs)
            if (needsPrefill) {
                // Play 先把 sink/播放器准备好(VM 在未 prepare 时会推迟预填到 Play 之后)。
                effects += LoopPageEffect.StartPrefill(next.window())
            }
            next to effects
        }
    }

    /**
     * 停止(暂停 + 回模式起点)。
     *
     * 与"TogglePlay(Pause) → Seek"两步派发相比:
     * - **单次原子迁移**:不给"暂停之后、seek 之前"的迟到事件留出把 playback 改回
     *   Playing 的窗口(真机 #84:点停止后 1s 内自己又播起来);
     * - 用 [LoopPageEffect.RewindTo] 而不是 SeekTo:**停止绝不允许进入区外自由试听**。
     *   旧实现的 LOOP_ONLY 落点是 A−300ms 预卷(窗口外)→ 被 seek 策略判成 FREE_ENTER
     *   → 换原生整曲源;暂停态下新源仍会周期性写空帧(#84 回归);
     * - **同时取消预填**,避免停止后 PrefillReady / 首块回调再推动播放。
     */
    private fun stopPlayback(
        state: LoopPageState.Ready,
    ): Pair<LoopPageState, List<LoopPageEffect>> {
        val target = stopStartMs(state.mode, state.aMs, state.bMs)
        val next = state.copy(
            playback = PlaybackState.Paused,
            positionMs = target,
            auditionOutside = false,
            drag = DragState.Idle,
            prefill = PrefillState.NotStarted,
        )
        return next to listOf(
            LoopPageEffect.Pause,
            LoopPageEffect.CancelPrefill,
            LoopPageEffect.RewindTo(target),
        )
    }

    /**
     * 停止的落点:与 [modeStartMs] 的唯一差别是 LOOP_ONLY 取 A 本身,而不是 A−300ms 预卷。
     *
     * 预卷只是**起播**前为了让 ring 覆盖 A 而做的数据准备偏移;停止是"回到循环段起点",
     * 落在 A 才符合用户预期,也避免目标落在窗口外触发"区外自由试听"的换源路径。
     */
    private fun stopStartMs(mode: LoopPageMode, aMs: Long, bMs: Long): Long = when (mode) {
        LoopPageMode.FULL -> 0L
        LoopPageMode.LOOP_ONLY -> aMs
        LoopPageMode.SEAM -> maxOf(aMs, bMs - SEAM_LEAD_MS)
        LoopPageMode.FREE -> 0L
    }

    private fun tick(
        state: LoopPageState.Ready,
        positionMs: Long,
    ): Pair<LoopPageState, List<LoopPageEffect>> =
        state.copy(positionMs = positionMs.coerceIn(0L, state.durationMs)) to emptyList()

    /**
     * 预览被另一路(主播放)抢占出声权:同步为暂停,并取消后台预填。
     *
     * 播放器侧已经 pause 了(见 PreviewPlayer.pauseForOutputExclusivity),这里只负责
     * 页面状态,避免"界面显示在播、实际没声"的半死态(issue 00034)。
     */
    private fun outputPreempted(
        state: LoopPageState.Ready,
    ): Pair<LoopPageState, List<LoopPageEffect>> = when (state.playback) {
        PlaybackState.Playing, is PlaybackState.AwaitingPrefill ->
            state.copy(
                playback = PlaybackState.Paused,
                prefill = PrefillState.NotStarted,
            ) to listOf(LoopPageEffect.CancelPrefill)

        else -> noEffects(state)
    }

    private fun prefillStarted(
        state: LoopPageState.Ready,
    ): Pair<LoopPageState, List<LoopPageEffect>> {
        if (state.sourceMode) return noEffects(state)
        return when (state.prefill) {
        PrefillState.NotStarted, is PrefillState.Failed ->
            state.copy(prefill = PrefillState.InProgress(0f)) to emptyList()

        else -> noEffects(state)
        }
    }

    private fun prefillProgress(
        state: LoopPageState.Ready,
        progress: Float,
        coveredMs: Long,
        totalMs: Long,
    ): Pair<LoopPageState, List<LoopPageEffect>> {
        if (state.sourceMode) return noEffects(state)
        return when (val prefill = state.prefill) {
        PrefillState.Ready -> noEffects(state)

        is PrefillState.Partial ->
            // 前缀已就绪:背景进度继续推进,但绝不改 PlaybackState/不打断播放。
            state.copy(
                prefill = PrefillState.Partial(
                    coveredMs = coveredMs.coerceAtLeast(prefill.coveredMs),
                    totalMs = if (totalMs > 0L) totalMs else prefill.totalMs,
                ),
            ) to emptyList()

        else -> {
            val previous = prefill as? PrefillState.InProgress
            val nextCovered = coveredMs
                .coerceAtLeast(previous?.coveredMs ?: 0L)
                .coerceAtLeast(0L)
            val nextTotal = if (totalMs > 0L) totalMs else previous?.totalMs ?: 0L
            state.copy(
                prefill = PrefillState.InProgress(
                    progress = clampProgress(progress),
                    coveredMs = nextCovered,
                    totalMs = nextTotal,
                ),
            ) to emptyList()
        }
        }
    }

    private fun prefillPartialReady(
        state: LoopPageState.Ready,
        coveredMs: Long,
        totalMs: Long,
    ): Pair<LoopPageState, List<LoopPageEffect>> {
        if (state.sourceMode) return noEffects(state)
        // 整环已完整 / 已经前缀就绪:重复信号不重复 Play。
        if (state.prefill == PrefillState.Ready || state.prefill is PrefillState.Partial) {
            return noEffects(state)
        }
        val partial = PrefillState.Partial(
            coveredMs = coveredMs.coerceAtLeast(0L),
            totalMs = totalMs.coerceAtLeast(0L),
        )
        val awaiting = state.playback as? PlaybackState.AwaitingPrefill
            ?: return state.copy(prefill = partial) to emptyList()

        // 前缀够用即可起播:与 PrefillReady 一样补 Play,不再等整环。
        // 位置不再先写 awaiting.resumeAtMs:等播放器真正落到该位置的采样(issue 00033)。
        val next = state.copy(
            prefill = partial,
            playback = PlaybackState.Playing,
        )
        return next to listOf(LoopPageEffect.Play(awaiting.resumeMode, awaiting.resumeAtMs))
    }

    private fun prefillReady(
        state: LoopPageState.Ready,
    ): Pair<LoopPageState, List<LoopPageEffect>> {
        if (state.sourceMode) {
            // SOURCE 的首块就绪：只清提示，不改播放状态。
            return state.copy(prefill = PrefillState.Ready) to emptyList()
        }
        if (state.prefill == PrefillState.Ready) return noEffects(state)
        // 前缀已就绪(Partial)时补一个“整环完成”不改变播放状态。
        if (state.prefill is PrefillState.Partial) {
            return state.copy(prefill = PrefillState.Ready) to emptyList()
        }
        val awaiting = state.playback as? PlaybackState.AwaitingPrefill
            ?: return state.copy(prefill = PrefillState.Ready) to emptyList()

        // 00009:预填完成必须补发 Play(从 await 起点),否则就是“位置在动但无输出”。
        // 位置不再先写 awaiting.resumeAtMs:等播放器真正落到该位置的采样(issue 00033)。
        val next = state.copy(
            prefill = PrefillState.Ready,
            playback = PlaybackState.Playing,
        )
        return next to listOf(LoopPageEffect.Play(awaiting.resumeMode, awaiting.resumeAtMs))
    }

    private fun prefillFailed(
        state: LoopPageState.Ready,
        message: String,
    ): Pair<LoopPageState, List<LoopPageEffect>> {
        if (state.sourceMode) {
            // SOURCE 的块失败由数据源跳过/上报；页面不进入 AwaitingPrefill。
            return state.copy(prefill = PrefillState.NotStarted) to emptyList()
        }
        if (state.prefill == PrefillState.Ready) return noEffects(state)
        // 前缀已就绪:后续分片失败不影响已可播的前缀,保持 Partial/播放不变。
        if (state.prefill is PrefillState.Partial) return noEffects(state)

        val awaiting = state.playback as? PlaybackState.AwaitingPrefill
            ?: return state.copy(prefill = PrefillState.Failed(message)) to emptyList()

        // 预填失败不能留下静默等待:降级为直通播放并提示用户。
        // 位置不先写 awaiting.resumeAtMs:等播放器真实采样(issue 00033)。
        val next = state.copy(
            prefill = PrefillState.Failed(message),
            playback = PlaybackState.Playing,
        )
        return next to listOf(
            LoopPageEffect.Play(awaiting.resumeMode, awaiting.resumeAtMs),
            LoopPageEffect.Toast(PREFILL_FALLBACK_TOAST),
        )
    }

    private fun confirmAndSave(
        state: LoopPageState.Ready,
    ): Pair<LoopPageState, List<LoopPageEffect>> =
        state.copy(confirmed = true) to
            listOf(LoopPageEffect.PersistConfirm(state.songId, state.window()))

    private fun demote(
        state: LoopPageState.Ready,
    ): Pair<LoopPageState, List<LoopPageEffect>> {
        if (!state.confirmed) return noEffects(state)
        return state.copy(confirmed = false) to listOf(LoopPageEffect.PersistDemote(state.songId))
    }

    private fun delete(
        state: LoopPageState.Ready,
    ): Pair<LoopPageState, List<LoopPageEffect>> {
        if (state.candidates.isEmpty()) return noEffects(state)
        val next = state.copy(
            candidates = emptyList(),
            selectedCandidate = 0,
            confirmed = false,
            drag = DragState.Idle,
            prefill = PrefillState.NotStarted,
            // 取消预填后不能再停留在 AwaitingPrefill(否则永远等不到补发 Play)。
            playback = if (state.playback is PlaybackState.AwaitingPrefill) {
                PlaybackState.Paused
            } else {
                state.playback
            },
        )
        return next to listOf(
            LoopPageEffect.CancelPrefill,
            LoopPageEffect.PersistDelete(state.songId),
        )
    }

    /**
     * 波形点击/时间 seek(issue 00023 + 00036)。
     *
     * 语义:
     * - **暂停态 seek = seek + 播放**(issue 00036):用户点波形/时间条就是"从这里听",
     *   必须产出 Play,不能只 seek 后留在暂停态(也不许卡在"正在准备音轨");
     * - 已在等预填(AwaitingPrefill)时 seek:把播放意图落到新目标并立即 Play,避免
     *   预填完成后又跳回旧的 resumeAtMs;
     * - 循环区外 = 自由试听(按文件时间),区外 seek 不再被折回 [A,B);
     * - 拖回区间内自动恢复循环(同一 A/B/模式);
     * - 指针:暂停/等预填态不先跳(准备期间"准备中",落地采样再更新,issue 00033);
     *   播放中 seek 保持"跟随拖动"的原行为。
     */
    private fun seek(
        state: LoopPageState.Ready,
        positionMs: Long,
    ): Pair<LoopPageState, List<LoopPageEffect>> {
        val target = positionMs.coerceIn(0L, state.durationMs)
        val outside = state.loopArmed() && !state.isInsideLoop(target)
        // 回区间 = 要重新装循环窗口/数据源:给一个"首块加载中"弱提示,READY 事件会清掉;
        // 它不阻塞交互(不冻结位置、不禁用控件)。
        val restoring = state.auditionOutside && !outside

        // issue 00036:暂停态 seek 的意图是 seek + 播放;AwaitingPrefill 也是播放意图。
        val resumeFromPause = state.playback is PlaybackState.Paused
        val awaiting = state.playback is PlaybackState.AwaitingPrefill
        val startPlayback = resumeFromPause || awaiting
        val intentToPlay = startPlayback || state.playback is PlaybackState.Playing

        val prefill = when {
            restoring && state.sourceMode -> PrefillState.FirstBlockLoading
            outside -> PrefillState.NotStarted
            // M3′ 不用首块提示(它走环缓冲预填/Play 后捕获);SOURCE 才需要。
            state.sourceMode && state.mode != LoopPageMode.FREE && intentToPlay ->
                PrefillState.FirstBlockLoading
            else -> state.prefill
        }
        val playback = if (startPlayback) PlaybackState.Playing else state.playback
        val effects = mutableListOf<LoopPageEffect>(LoopPageEffect.SeekTo(target))
        if (startPlayback) {
            // issue 00036:暂停态/等预填态 seek 必须真的起播。同批已有同位置 SeekTo,
            // runner 会把 Play 以 seek=false 执行(不会二次 raw seek)。
            effects += LoopPageEffect.Play(state.mode, target)
            if (!state.sourceMode && state.mode != LoopPageMode.FREE &&
                state.prefill != PrefillState.Ready
            ) {
                // M3′:把剩余窗口继续填满,后续越过 B 才能无限环回;完成/失败只影响提示。
                effects += LoopPageEffect.StartPrefill(state.window())
            }
        }
        return state.copy(
            // 暂停/等预填态:指针等播放器落地采样再动(issue 00033/00036);播放中跟随拖动。
            positionMs = if (startPlayback) state.positionMs else target,
            auditionOutside = outside,
            prefill = prefill,
            playback = playback,
        ) to effects
    }

    // ------------------------------------------------------------------ 纯工具

    private fun noEffects(state: LoopPageState): Pair<LoopPageState, List<LoopPageEffect>> =
        state to emptyList()

    private fun clampProgress(progress: Float): Float = progress.coerceIn(0f, 1f)

    private fun clampA(state: LoopPageState.Ready, ms: Long): Long =
        ms.coerceIn(0L, (state.bMs - MIN_LOOP_LENGTH_MS).coerceAtLeast(0L))

    private fun clampB(state: LoopPageState.Ready, ms: Long): Long {
        val minB = (state.aMs + MIN_LOOP_LENGTH_MS).coerceAtMost(state.durationMs)
        return ms.coerceIn(minB, state.durationMs)
    }

    private fun candidateWindowMs(
        candidate: LoopCandidateKt,
        sampleRate: Int,
        durationMs: Long,
    ): Pair<Long, Long> {
        val sr = sampleRate.takeIf { it > 0 } ?: 44_100
        val maxA = (durationMs - MIN_LOOP_LENGTH_MS).coerceAtLeast(0L)
        val aMs = (candidate.startSamples * 1000.0 / sr).roundToLong().coerceIn(0L, maxA)
        val bMs = (candidate.endSamples * 1000.0 / sr).roundToLong()
            .coerceIn(aMs + MIN_LOOP_LENGTH_MS, durationMs)
        return aMs to bMs
    }

    private fun modeStartMs(mode: LoopPageMode, aMs: Long, bMs: Long): Long = when (mode) {
        LoopPageMode.FULL -> 0L
        LoopPageMode.LOOP_ONLY -> (aMs - LOOP_PREROLL_MS).coerceAtLeast(0L)
        // 极短循环段 B−3s < A 时取 A,保证落点仍在循环区内。
        LoopPageMode.SEAM -> maxOf(aMs, bMs - SEAM_LEAD_MS)
        LoopPageMode.FREE -> 0L
    }

}

/**
 * "当前模式/窗口实际是否由 SOURCE 数据源驱动"的**唯一纯判定**(issue 00032)。
 *
 * 为什么不直接用全局引擎开关:SOURCE 数据源的时间轴 T=0 恒等于 A,表达不了「0..A 前奏」,
 * 所以「完整循环」且 A>0 时即使引擎开着也必须走 M3′。旧实现把全局开关直接当页面的
 * sourceMode,于是页面以为在走 SOURCE:
 * - 永不启动 M3′ 环缓冲预填 → ring 前缀为空,越过 B 无法 replay = 静音;
 * - 却把 prefill 置成 FirstBlockLoading,而清理它的首块事件只有 SOURCE 才发 = 永久"加载中"。
 *
 * 判定与 [com.zjr.hesimusic.ui.loop.PreviewStartPlan] 共用:播放层调用它的 usesSource,
 * reducer 调用这里的 usesSource,两边不会漂移。
 */
object LoopPageSourcePolicy {

    /** 该模式在该窗口下是否有「0..A 前奏」需要表达:只有 FULL 需要;A=0 时前奏为空。 */
    fun hasPrelude(mode: LoopPageMode, aMs: Long, bMs: Long): Boolean =
        mode == LoopPageMode.FULL && aMs > 0L

    /** 该模式能否由 SOURCE 数据源表达(FREE 没有窗口;FULL+A>0 需要前奏)。 */
    fun sourceExpressible(mode: LoopPageMode, aMs: Long, bMs: Long): Boolean =
        mode != LoopPageMode.FREE && !hasPrelude(mode, aMs, bMs)

    /** 实际是否走 SOURCE = 引擎开关开 + 有有效窗口 + 模式可表达。 */
    fun usesSource(
        mode: LoopPageMode,
        aMs: Long,
        bMs: Long,
        engineEnabled: Boolean,
    ): Boolean = engineEnabled && bMs > aMs && sourceExpressible(mode, aMs, bMs)
}

/** [LoopPageState.Ready] 当前 A/B 对应的环形窗口(微秒);UI/effect runner 共用。 */
fun LoopPageState.Ready.window(): LoopWindow =
    LoopWindow(songId, aMs * 1000L, bMs * 1000L)

/** 当前是否真的在"循环试听"(自由模式没有循环窗口,整段直通)。 */
fun LoopPageState.Ready.loopArmed(): Boolean =
    mode != LoopPageMode.FREE && bMs > aMs

/**
 * 展示位置是否落在循环区 [aMs, bMs) 内(右开,与音频层环回边界一致)。
 *
 * issue 00023:区外位置 = 自由试听;判定集中在 reducer / 播放器 / 测试三处共用,避免口径漂移。
 */
fun LoopPageState.Ready.isInsideLoop(positionMs: Long): Boolean =
    positionMs in aMs until bMs
