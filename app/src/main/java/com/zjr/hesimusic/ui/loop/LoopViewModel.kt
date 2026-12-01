package com.zjr.hesimusic.ui.loop

import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zjr.hesimusic.data.dao.SongDao
import com.zjr.hesimusic.data.model.Song
import com.zjr.hesimusic.demo.DemoEntryHooks
import com.zjr.hesimusic.loop.analysis.AnalysisState
import com.zjr.hesimusic.loop.analysis.LoopAnalysisManager
import com.zjr.hesimusic.loop.analysis.LoopCandidateKt
import com.zjr.hesimusic.loop.analysis.Pcm16Segment
import com.zjr.hesimusic.loop.analysis.PcmDecoder
import com.zjr.hesimusic.loop.analysis.RingChunkedSeeder
import com.zjr.hesimusic.loop.analysis.WaveformPeaks
import com.zjr.hesimusic.loop.LoopWindow
import com.zjr.hesimusic.loop.audio.LoopPcmEngine
import com.zjr.hesimusic.loop.audio.source.LoopSourceMode
import com.zjr.hesimusic.loop.audio.source.PcmFileFormatProbe
import com.zjr.hesimusic.loop.audio.source.PcmTrackFormat
import com.zjr.hesimusic.ui.loop.state.AnalysisPhase
import com.zjr.hesimusic.ui.loop.state.DragState
import com.zjr.hesimusic.ui.loop.state.LoopHandle
import com.zjr.hesimusic.ui.loop.state.LoopPageEffect
import com.zjr.hesimusic.ui.loop.state.LoopPageEvent
import com.zjr.hesimusic.ui.loop.state.LoopPageMode
import com.zjr.hesimusic.ui.loop.state.LoopPageReducer
import com.zjr.hesimusic.ui.loop.state.LoopPageState
import com.zjr.hesimusic.ui.loop.state.PlaybackState
import com.zjr.hesimusic.ui.loop.state.PrefillState
import com.zjr.hesimusic.ui.loop.state.window
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import javax.inject.Inject
import kotlin.math.roundToLong

/** Done 结果页的数据(候选 / 波形 / 时长 / 当前行是否最终结果)。 */
data class LoopResult(
    val songId: Long,
    val candidates: List<LoopCandidateKt>,
    val sampleRate: Int,
    /** null = 后台补波形中(UI 以网格降级先渲染,不阻塞首帧)。 */
    val peaks: WaveformPeaks?,
    val durationMs: Long,
    /** 当前 song_loop 行是否 confirmed=1(驱动「取消最终结果」显隐)。 */
    val confirmed: Boolean,
)

/** 旧版粗粒度页面状态。保留给兼容读取;UI 现在直接读 [LoopViewModel.pageState]。 */
sealed interface LoopScreenState {
    data object Skeleton : LoopScreenState

    data class Ready(val result: LoopResult) : LoopScreenState

    data class Failed(val message: String) : LoopScreenState
}

/**
 * 分析/预览页 ViewModel(契约 docs/loop-v3-ui-contract.md §2)。
 *
 * 第二轮:页面唯一事实源 = [pageState](纯 [LoopPageState])。
 * - UI 只 dispatch [LoopPageEvent],状态迁移只发生在 [LoopPageReducer];
 * - 所有副作用由 [LoopPageEffectRunner] 顺序执行;
 * - 旧公开 API(setMode/togglePlay/applyCandidate/...)保留为 thin wrapper,内部转 dispatch,
 *   让 LoopScreen 可以逐步切换而不必一次性大改。
 *
 * 仍然保留的非页面状态:
 * - [_notice]:一次性 Toast;
 * - [_peaks]:波形异步补解码资源;
 * - prefillJob/prefillToken:异步预填任务身份;
 * - anchorMs/anchorElapsedRealtime:60fps 播放头外推锚点。
 */
@HiltViewModel
class LoopViewModel @Inject constructor(
    private val analysisManager: LoopAnalysisManager,
    private val songDao: SongDao,
    private val pcmDecoder: PcmDecoder,
    private val previewPlayer: PreviewPlayer,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    companion object {
        private const val TAG = "LoopViewModel"
        const val ARG_SONG_ID = "songId"

        /** A/B 最小间隔(拖拽/精调下限),与 PreviewPlayer 保持一致。 */
        private const val MIN_LOOP_LENGTH_MS = PreviewPlayer.MIN_LOOP_LENGTH_MS

        /** 分片预填片长:2s(第一片落地即可起播,其余后台补)。 */
        private const val PREFILL_CHUNK_MS = RingChunkedSeeder.DEFAULT_CHUNK_MS

        // 前缀上限/长窗口阈值见 LoopPagePrefillPolicy(可单测)。

        /** 预览侧等待 sink 就绪的重试间隔与上限(约 60s)。 */
        private const val PREVIEW_SEED_RETRY_DELAY_MS = 100L
        private const val PREVIEW_SEED_RETRY_LIMIT = 600

        /**
         * seek 落地等待上限(issue 00033)。
         *
         * 准备期间不接受"seek 前旧位置"的迟到采样;但播放器可能永远不落地(未 prepare/
         * 数据源异常),超过这个时长就解除冻结,让指针回到真实位置 —— 宁可有偏差,
         * 也不能永久卡住指针。
         */
        private const val SEEK_SETTLE_TIMEOUT_MS = 1_500L

        /**
         * SOURCE 首块加载提示的最长等待(issue 00036)。
         *
         * 暂停态 seek 现在会 Play,正常情况下首块 20~300ms 就绪并清掉提示;
         * 若数据源异常/换源失败,必须有出口,不能永远显示"正在准备音轨"。
         */
        private const val FIRST_BLOCK_TIMEOUT_MS = 4_000L
    }

    val songId: Long = savedStateHandle.get<Long>(ARG_SONG_ID) ?: -1L

    private val _song = MutableStateFlow<Song?>(null)
    val song: StateFlow<Song?> = _song.asStateFlow()

    private val _pageState = MutableStateFlow<LoopPageState>(LoopPageState.Loading)

    /** 页面唯一事实源。 */
    val pageState: StateFlow<LoopPageState> = _pageState.asStateFlow()

    private val _peaks = MutableStateFlow<WaveformPeaks?>(null)

    /** 波形峰值(异步补解码;不在页面状态机里)。 */
    val peaks: StateFlow<WaveformPeaks?> = _peaks.asStateFlow()

    private val _notice = MutableStateFlow<String?>(null)

    /** 一次性提示(Toast);UI 消费后调 [clearNotice]。 */
    val notice: StateFlow<String?> = _notice.asStateFlow()

    private val _prefillLimitReason = MutableStateFlow<String?>(null)

    /**
     * 非 null = FULL+A>0 的整窗预填被引擎环缓冲上限挡住(原因 wire:
     * too-long / ring-too-large)。UI 必须明确提示"只能单次回绕",不能静默降级。
     */
    val prefillLimitReason: StateFlow<String?> = _prefillLimitReason.asStateFlow()

    /** 当前歌曲的探测格式(采样率/声道);整窗预填字节数判定用,按歌曲缓存。 */
    private var probedFormatSongId: Long? = null
    /** debug 直析文件用的临时 songId;非空时 Done 判定也接受它。 */
    @Volatile
    private var debugSongId: Long? = null
    private var probedFormat: PcmTrackFormat? = null

    /** 分析管理器状态(兼容旧 UI;新 UI 读 pageState 的 Analyzing)。 */
    val analysisState: StateFlow<AnalysisState> = analysisManager.state

    // ---- 兼容旧 UI 的派生流(不再单独维护;全部来自 pageState) ----
    val aMs: StateFlow<Long> = pageState
        .map { (it as? LoopPageState.Ready)?.aMs ?: 0L }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0L)

    val bMs: StateFlow<Long> = pageState
        .map { (it as? LoopPageState.Ready)?.bMs ?: 0L }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0L)

    val mode: StateFlow<PreviewMode> = pageState
        .map { (it as? LoopPageState.Ready)?.mode?.toPreviewMode() ?: PreviewMode.FULL }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PreviewMode.FULL)

    val selectedCandidate: StateFlow<Int> = pageState
        .map { (it as? LoopPageState.Ready)?.selectedCandidate ?: 0 }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    val durationMs: StateFlow<Long> = pageState
        .map { (it as? LoopPageState.Ready)?.durationMs ?: 0L }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0L)

    val positionMs: StateFlow<Long> = pageState
        .map { (it as? LoopPageState.Ready)?.positionMs ?: 0L }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0L)

    /** UI 播放键图标:Playing / AwaitingPrefill 都显示“暂停”。 */
    val isPlaying: StateFlow<Boolean> = pageState
        .map {
            val playback = (it as? LoopPageState.Ready)?.playback
            playback is PlaybackState.Playing || playback is PlaybackState.AwaitingPrefill
        }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** 环缓冲预填中(含 AwaitingPrefill);UI 显示「正在准备环缓冲…」。 */
    val ringPreparing: StateFlow<Boolean> = pageState
        .map {
            val prefill = (it as? LoopPageState.Ready)?.prefill
            prefill is PrefillState.InProgress || prefill is PrefillState.FirstBlockLoading
        }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** 兼容旧 UI 的粗粒度状态。 */
    val screen: StateFlow<LoopScreenState> = combine(pageState, _peaks) { state, peaks ->
        when (state) {
            LoopPageState.Loading -> LoopScreenState.Skeleton
            is LoopPageState.Analyzing -> LoopScreenState.Skeleton
            is LoopPageState.Failed -> LoopScreenState.Failed(state.message)
            is LoopPageState.Ready -> LoopScreenState.Ready(
                LoopResult(
                    songId = state.songId,
                    candidates = state.candidates,
                    sampleRate = state.sampleRate,
                    peaks = peaks,
                    durationMs = state.durationMs,
                    confirmed = state.confirmed,
                ),
            )
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LoopScreenState.Skeleton)

    // ---- 预览播放器透传(播放器自身的观测,不属于页面状态机) ----
    val buffering: StateFlow<Boolean> = previewPlayer.buffering
    val isReplaying: StateFlow<Boolean> = previewPlayer.isReplaying
    val ringReady: StateFlow<Boolean> = previewPlayer.ringReady

    private val _backRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** effect NavigateBack / 删除成功后的返回请求;LoopScreen collect 后调 onBack()。 */
    val backRequests: SharedFlow<Unit> = _backRequests

    private var prefillJob: Job? = null
    private var prefillToken: Any? = null

    /** 播放器尚未 prepared 时暂存的预填窗口;Play 真正 prepare 后立即补做。 */
    private var deferredPrefillWindow: LoopWindow? = null

    private var onSavedCallback: ((Song) -> Unit)? = null

    /** 上一次 SeekTo 是否已经真正应用到已 prepare 的播放器;用于避免 Play 二次 seek。 */
    private var seekAppliedForNextPlay: Long? = null

    /**
     * 正在等待落地的 seek 代号(issue 00033)。
     *
     * 0 = 没在等;>0 = 本次 play/seek 已经调用了播放器 seek,必须等**落地后**的位置采样,
     * 落地前播放器报出的旧位置(10Hz tick 的迟到采样)不得写回页面,否则就是
     * "指针先跳到目标、几十 ms 后又退回原位"。
     *(只在主线程读写:effect 与采样 collector 都在 Main。)*
     */
    private var awaitingSeekEpoch: Long = 0L

    private var awaitingSeekSinceMs: Long = 0L

    /** SOURCE 首块加载提示的超时看门狗(issue 00036)。 */
    private var firstBlockTimeoutJob: Job? = null

    private val _preparing = MutableStateFlow(false)

    /** true = 已发出播放/seek 意图但播放器还没报告新位置(UI 显示"准备中")。 */
    val preparing: StateFlow<Boolean> = _preparing.asStateFlow()

    // 播放头插值锚点:positionMs 每次 emission 重置锚点,UI 以 60fps 外推
    @Volatile
    private var anchorMs = 0L

    @Volatile
    private var anchorElapsedRealtime = 0L

    /** 确认并保存已成功:退出时不再恢复原播放(由保存路径接管)。 */
    @Volatile
    var savedAndPlayed: Boolean = false
        private set

    private val dispatchLock = Any()

    // ---- 宿主(Activity/composition)生命周期(场景 #45) ----
    // 预览播放器属于本 ViewModel(跨配置变更存活):旋转/分屏/深色/字体缩放重建宿主时
    // 绝不能 release,否则重建后 player 为空、probe 已 detach、页面还是 Ready 不再 prepare。
    // 释放走完整的 releasePreview()(取消预填 + 释放播放器),只在真正离开页面时发生。
    private val previewHost = PreviewHostLifecycle(
        object : PreviewHostTarget {
            override val isPrepared: Boolean get() = previewPlayer.isPrepared
            override val songId: Long? get() = previewPlayer.songId
            override fun attachProbe() = previewPlayer.attachProbe()
            override fun release() = releasePreview()
        },
    )

    /** 本 ViewModel 是否已经被某一任宿主接管过(用于区分"首次进页"与"配置变更重建")。 */
    private var hostEntered = false

    /**
     * 主播放交接（#107 / D11）：只在**真正进入结果页**时暂停主播放并记录进入前状态，
     * 离开时按记录还原；分析期间（Loading/Analyzing）绝不碰主播放。
     */
    private val mainPlaybackHold = PreviewMainPlaybackHold()

    private val effectRunner = LoopPageEffectRunner(object : LoopPageEffectHost {

        override fun play(mode: LoopPageMode, startMs: Long, seek: Boolean) {
            val song = _song.value ?: return
            if (!ensurePreview(song)) return
            val appliedSeek = seekAppliedForNextPlay
            seekAppliedForNextPlay = null
            try {
                val seekEpochBefore = previewPlayer.seekAppliedEpoch
                val previewMode = mode.toPreviewMode()
                // 00023:区外自由试听状态由页面状态机唯一持有,播放层只照做
                // (true = 按文件时间播放;false = 正常循环试听)。
                val freeAudition = (_pageState.value as? LoopPageState.Ready)?.auditionOutside == true
                val usePlayFromCurrent = !(
                    seek || appliedSeek != startMs || !previewPlayer.isPrepared ||
                        freeAudition != (previewPlayer.outsideLoop.value)
                )
                // 模式 chip/播放入口最终走哪条路径,一条日志即可对账(00008/ENDED 回归排查)。
                Log.d(
                    TAG,
                    "effect play mode=" + previewMode + " startMs=" + startMs +
                        " seek=" + seek + " appliedSeek=" + appliedSeek +
                        " prepared=" + previewPlayer.isPrepared +
                        " freeAudition=" + freeAudition +
                        " path=" + (if (usePlayFromCurrent) "playFromCurrent" else "play"),
                )
                if (usePlayFromCurrent) {
                    previewPlayer.playFromCurrent(previewMode, freeAudition)
                } else {
                    previewPlayer.play(previewMode, startMs, freeAudition)
                }
                // issue 00033:如果本次 play 真的落地了 seek,进入"准备中"并等落地后的
                // 位置采样;不再把播放头锚点先指到 startMs(那就是"先跳"的来源)。
                markSeekLanding(seekEpochBefore)

                // 首次起播:预填之前因 sink 未 configure 被推迟;Play 后补做,
                // 成功则加速环回,失败只记日志,不阻塞播放。
                val deferred = deferredPrefillWindow
                if (deferred != null && previewPlayer.isPrepared) {
                    deferredPrefillWindow = null
                    startPrefillInternal(deferred)
                }
            } catch (e: Exception) {
                Log.w(TAG, "preview play failed", e)
                _notice.value = "预览启动失败，请重试"
            }
        }

        override fun pause() {
            seekAppliedForNextPlay = null
            previewPlayer.pause()
        }

        override fun seekTo(positionMs: Long) {
            if (!previewPlayer.isPrepared) {
                seekAppliedForNextPlay = null
                return
            }
            val seekEpochBefore = previewPlayer.seekAppliedEpoch
            previewPlayer.seekToDisplayMs(positionMs)
            seekAppliedForNextPlay = positionMs
            // 指针不先跳到目标:等播放器报告新位置(issue 00033)。
            markSeekLanding(seekEpochBefore)
        }

        /**
         * 停止/回模式起点:**禁止**进入区外自由试听。
         *
         * 真机 #84 回归:旧停止用 SeekTo 回到 LOOP_ONLY 的 A−300ms 预卷,目标落在窗口外,
         * 被 seek 策略判成 FREE_ENTER → 切原生整曲源;暂停后该源仍周期性写空帧,
         * 表现为"停止后 outputFrames 还在涨"。
         */
        override fun rewindTo(positionMs: Long) {
            if (!previewPlayer.isPrepared) {
                seekAppliedForNextPlay = null
                return
            }
            Log.i(TAG, "stop rewind target=" + positionMs + " allowFreeAudition=false")
            val seekEpochBefore = previewPlayer.seekAppliedEpoch
            previewPlayer.seekToDisplayMs(positionMs, allowFreeAudition = false)
            seekAppliedForNextPlay = positionMs
            markSeekLanding(seekEpochBefore)
        }

        override fun startPrefill(window: LoopWindow) {
            val ready = _pageState.value as? LoopPageState.Ready
            if (ready?.sourceMode == true) {
                // SOURCE 不需要 M3′ 预填;顺手清掉上一条"超限只能单次回绕"提示。
                _prefillLimitReason.value = null
                return
            }
            startPrefillInternal(window)
        }

        override fun cancelPrefill() {
            cancelPrefillInternal()
        }

        override fun applyWindow(window: LoopWindow) {
            // 窗口/模式变了:上一轮的超限提示立即失效,由新的 StartPrefill 重新判定。
            _prefillLimitReason.value = null
            val ready = _pageState.value as? LoopPageState.Ready ?: return
            // SOURCE 正常路径:换数据源窗口(新 cache key);
            // 自由试听(00023):只同步窗口记录,PreviewPlayer.updateWindow 内部 defer,不换源、不 seek。
            previewPlayer.updateWindow(
                aMs = window.loopStartUs / 1000L,
                bMs = window.loopEndUs / 1000L,
            )
        }

        override fun persistConfirm(
            songId: Long,
            window: LoopWindow,
            onResult: (Boolean) -> Unit,
        ) {
            val ready = _pageState.value as? LoopPageState.Ready
            if (ready == null || ready.sampleRate <= 0) {
                onResult(false)
                return
            }
            val sr = ready.sampleRate
            val startSamples = (window.loopStartUs * sr / 1_000_000.0).roundToLong()
            val endSamples = (window.loopEndUs * sr / 1_000_000.0).roundToLong()
            val source = ready.candidates.getOrNull(ready.selectedCandidate)
            val candidate = LoopCandidateKt(
                startSamples = startSamples,
                endSamples = endSamples,
                score = source?.score ?: 0.0,
                noteDistance = source?.noteDistance ?: 0.0,
                loudnessDifference = source?.loudnessDifference ?: 0.0,
                seamQuality = source?.seamQuality ?: 0.0,
                legacyScore = source?.legacyScore ?: 0.0,
            )
            viewModelScope.launch {
                val ok = try {
                    // issue 00016:把结果页内存里的完整候选列表一并落库(重进页面才能恢复候选(N))。
                    analysisManager.confirmAndSave(
                        songId = songId,
                        candidate = candidate,
                        sampleRate = sr,
                        durationMs = ready.durationMs,
                        candidates = ready.candidates,
                    )
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "confirmAndSave failed", e)
                    false
                }
                onResult(ok)
            }
        }

        override fun persistDemote(songId: Long, onResult: (Boolean) -> Unit) {
            viewModelScope.launch {
                val ok = try {
                    analysisManager.demoteFinal(songId)
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "demoteFinal failed", e)
                    false
                }
                onResult(ok)
            }
        }

        override fun persistDelete(songId: Long, onResult: (Boolean) -> Unit) {
            viewModelScope.launch {
                val ok = try {
                    analysisManager.deleteResult(songId)
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "deleteResult failed", e)
                    false
                }
                onResult(ok)
            }
        }

        override fun onConfirmSaved() {
            val song = _song.value ?: return
            savedAndPlayed = true
            releasePreview()
            val callback = onSavedCallback
            onSavedCallback = null
            callback?.invoke(song)
        }

        override fun toast(text: String) {
            _notice.value = text
        }

        override fun navigateBack() {
            _backRequests.tryEmit(Unit)
        }

        override fun restartAnalysis() {
            val song = _song.value ?: return
            viewModelScope.launch { runAnalysis(song) }
        }
    })

    init {
        // debug HTTP /debug/candidate + /debug/ui(正式 ViewModel 路径,不伪造点击)。
        LoopUiDebugHooks.selectCandidate = { index ->
            val ready = _pageState.value as? LoopPageState.Ready
            if (ready != null && index in ready.candidates.indices) {
                applyCandidate(index)
                true
            } else {
                false
            }
        }
        LoopUiDebugHooks.uiSnapshot = {
            val state = _pageState.value
            val ready = state as? LoopPageState.Ready
            val selected0 = ready?.selectedCandidate ?: -1
            linkedMapOf<String, Any?>(
                "candidatesCount" to (ready?.candidates?.size ?: 0),
                "selectedIndex" to (if (selected0 >= 0) selected0 + 1 else -1),
                "mode" to ready?.mode?.name,
                "sourceMode" to (ready?.sourceMode ?: false),
                "prepared" to previewPlayer.isPrepared,
                "isPlaying" to previewPlayer.isPlaying.value,
                "positionMs" to (ready?.positionMs ?: 0L),
                "aMs" to (ready?.aMs ?: 0L),
                "bMs" to (ready?.bMs ?: 0L),
            )
        }
        LoopUiDebugHooks.setMode = { name ->
            val mode = PreviewMode.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
            if (mode != null) {
                setMode(mode)
                true
            } else {
                false
            }
        }
        LoopUiDebugHooks.previewPlay = { play ->
            val ready = _pageState.value as? LoopPageState.Ready
            if (ready == null) {
                false
            } else {
                val playingNow = ready.playback is PlaybackState.Playing ||
                    ready.playback is PlaybackState.AwaitingPrefill ||
                    previewPlayer.isPlaying.value
                val want = play ?: !playingNow
                if (want != playingNow) togglePlay()
                true
            }
        }
        LoopUiDebugHooks.previewStop = {
            if (_pageState.value is LoopPageState.Ready) {
                stopPreview()
                true
            } else {
                false
            }
        }
        LoopUiDebugHooks.analyzeFile = { path, durationMs -> analyzeFileDebug(path, durationMs) }
        LoopUiDebugHooks.previewSeek = { positionMs, play ->
            previewPlayer.debugSeekAndPlay(positionMs, play)
        }
        viewModelScope.launch {
            analysisManager.state.collect { state -> handleAnalysisState(state) }
        }
        viewModelScope.launch {
            previewPlayer.positionSample.collect { sample ->
                val now = SystemClock.elapsedRealtime()
                // issue 00033:准备期间只认"seek 已落地之后"的采样。落地前 ticker 还会
                // 吐旧位置(10Hz),直接写回页面就是"先跳目标、再退回原位"的回跳。
                val awaiting = awaitingSeekEpoch
                if (awaiting > 0L) {
                    val settled = sample.appliedSeekEpoch >= awaiting
                    val timedOut = now - awaitingSeekSinceMs >= SEEK_SETTLE_TIMEOUT_MS
                    if (!settled && !timedOut) return@collect
                    clearPreparing()
                }
                val ready = _pageState.value as? LoopPageState.Ready
                if (ready != null && ready.playback is PlaybackState.AwaitingPrefill) {
                    // 00009:等待预填期间冻结展示位置,避免“进度条在动但没声音”。
                    return@collect
                }
                anchorMs = sample.positionMs
                anchorElapsedRealtime = now
                dispatch(LoopPageEvent.Tick(sample.positionMs))
            }
        }
        // issue 00035/00034:主播放抢占/音频焦点丢失把预览停下来时,页面必须**立刻**
        // 同步 Paused,不能停留在"按钮显示暂停、实际没声"的半死态。
        // 用代号 StateFlow:即使事件发生在收集器启动前或页面在后台,也会在收到当前代号后补一次同步。
        viewModelScope.launch {
            previewPlayer.outputPreempted.collect { epoch ->
                if (epoch <= 0L) return@collect
                clearPreparing()
                dispatch(LoopPageEvent.OutputPreempted)
            }
        }
        // issue 00036:"正在准备音轨"(SOURCE 首块)必须有出口 —— 正常首块到达会清掉,
        // 数据源异常时超时一次明确结束准备态并提示,绝不永久挂起。
        viewModelScope.launch {
            _pageState.collect { state ->
                val loading = (state as? LoopPageState.Ready)?.prefill is PrefillState.FirstBlockLoading
                if (!loading) {
                    firstBlockTimeoutJob?.cancel()
                    firstBlockTimeoutJob = null
                    return@collect
                }
                if (firstBlockTimeoutJob?.isActive == true) return@collect
                firstBlockTimeoutJob = viewModelScope.launch {
                    delay(FIRST_BLOCK_TIMEOUT_MS)
                    val ready = _pageState.value as? LoopPageState.Ready ?: return@launch
                    if (ready.prefill !is PrefillState.FirstBlockLoading) return@launch
                    Log.w(TAG, "source first block timeout -> clear preparing hint")
                    dispatch(LoopPageEvent.PrefillFailed("试听音轨加载超时"))
                    if (ready.sourceMode) {
                        _notice.value = "试听音轨加载超时，已按直通播放"
                    }
                }
            }
        }
        viewModelScope.launch {
            previewPlayer.error.collect { err ->
                if (err != null) {
                    _notice.value = err
                    val ready = _pageState.value as? LoopPageState.Ready
                    if (ready?.sourceMode == true) {
                        dispatch(LoopPageEvent.PrefillFailed(err))
                    }
                }
            }
        }
        viewModelScope.launch {
            previewPlayer.sourceFirstBlockEvents.collect {
                val current = _pageState.value as? LoopPageState.Ready ?: return@collect
                if (current.sourceMode && current.prefill is PrefillState.FirstBlockLoading) {
                    dispatch(LoopPageEvent.PrefillReady)
                }
            }
        }
        // demo 自动试听:除了 Ready 时消费一次,也监听“Ready 之后才 arm”的时序,
        // 避免恢复/慢启动导致漏播(正式包该值恒为 null,不影响任何行为)。
        viewModelScope.launch {
            DemoEntryHooks.autoAudition.collect { pending ->
                if (pending != null) maybeStartDemoAutoAudition(pending)
            }
        }
        viewModelScope.launch { resolveEntry() }
    }

    // ------------------------------------------------------------------ 状态机入口

    /** UI/内部唯一状态变更入口:纯 reduce + 顺序执行 effects。 */
    fun dispatch(event: LoopPageEvent) {
        var effects: List<LoopPageEffect> = emptyList()
        synchronized(dispatchLock) {
            val current = _pageState.value
            val (next, produced) = LoopPageReducer.reduce(current, event)
            if (next !== current || produced.isNotEmpty()) {
                _pageState.value = next
                effects = produced
            }
        }
        if (effects.isNotEmpty()) {
            effectRunner.run(effects)
        }
    }

    // ------------------------------------------------------------------ 入口

    private suspend fun resolveEntry() {
        val song = try {
            songDao.getSongsByIds(listOf(songId)).firstOrNull()
        } catch (e: Exception) {
            Log.w(TAG, "load song failed", e)
            null
        }
        _song.value = song
        if (song == null) {
            dispatch(LoopPageEvent.AnalysisFailed("未找到歌曲"))
            return
        }
        if (song.isCue) {
            dispatch(LoopPageEvent.AnalysisFailed("CUE 分轨暂不支持无缝循环"))
            return
        }
        val row = try {
            analysisManager.getResultOnce(songId)
        } catch (e: Exception) {
            Log.w(TAG, "query song_loop failed", e)
            null
        }
        if (row != null) {
            val duration = maxOf(song.duration, row.loopEndMs, MIN_LOOP_LENGTH_MS + 1L)
            _peaks.value = null
            // issue 00016:优先按 candidatesJson 恢复**完整候选列表**,并让 selectedCandidate
            // 指向已确认窗口(匹配 loopStartSamples/loopEndSamples);解析失败/老数据 → 单候选回退。
            // 用户手动拖过 A/B 时保存窗口不在候选里 → 恢复逻辑会把它作为第 0 个合成候选插入,
            // 保证 A/B 仍是用户保存的窗口(用户保存的窗口优先于候选排序)。
            val restored = LoopCandidateRestore.fromRow(row)
            Log.d(
                TAG,
                "restore candidates=" + restored.candidates.size +
                    " selected=" + restored.selectedIndex +
                    " fromStoredList=" + restored.fromStoredList +
                    " splicedSavedWindow=" + restored.splicedSavedWindow +
                    " song=" + song.id,
            )
            dispatch(
                LoopPageEvent.AnalysisDone(
                    songId = song.id,
                    candidates = restored.candidates,
                    sampleRate = row.sampleRate,
                    durationMs = duration,
                    confirmed = row.confirmed,
                    selectedCandidate = restored.selectedIndex,
                    sourceMode = LoopSourceMode.isSource(),
                ),
            )
            maybeStartDemoAutoAudition(song.id)
            refillPeaks(song)
        } else {
            // 无行:Analyzing + RestartAnalysis(由 effect runner 调用 analyze)。
            dispatch(LoopPageEvent.Enter(false))
        }
    }

    /**
     * demo 冷启动自动试听:页面首次进入 Ready 后自动切到「仅循环段」并起播。
     *
     * 只消费 DemoBootstrap 在导航前写入的一次性意图;正式包该值恒为 null,
     * 且重复进入页面 / 旋转不会再次自动播放。SwitchMode 本身会产出 SeekTo+Play,
     * 等价于用户点「仅循环段」按钮(该模式点击即试听)。
     */
    private fun maybeStartDemoAutoAudition(songId: Long) {
        if (songId != this.songId) return
        if (_pageState.value !is LoopPageState.Ready) return
        if (!DemoEntryHooks.consumeAutoAudition(songId)) return
        Log.i(TAG, "demo auto audition -> LOOP_ONLY song=" + songId)
        dispatch(LoopPageEvent.SwitchMode(LoopPageMode.LOOP_ONLY))
    }

    private suspend fun handleAnalysisState(state: AnalysisState) {
        when (state) {
            is AnalysisState.Decoding -> {
                if (_pageState.value is LoopPageState.Analyzing) {
                    dispatch(LoopPageEvent.AnalysisProgress(AnalysisPhase.DECODING, state.progress))
                }
            }

            is AnalysisState.Analyzing -> {
                if (_pageState.value is LoopPageState.Analyzing) {
                    dispatch(LoopPageEvent.AnalysisProgress(AnalysisPhase.ANALYZING, state.progress))
                }
            }

            is AnalysisState.Done -> {
                if (_pageState.value !is LoopPageState.Analyzing) return
                if (state.songId != songId && state.songId != debugSongId) return
                _peaks.value = state.peaks
                val confirmed = runCatching {
                    analysisManager.getResultOnce(songId)?.confirmed ?: false
                }.getOrDefault(false)
                dispatch(
                    LoopPageEvent.AnalysisDone(
                        songId = state.songId,
                        candidates = state.candidates,
                        sampleRate = state.sampleRate,
                        durationMs = state.durationMs,
                        confirmed = confirmed,
                        sourceMode = LoopSourceMode.isSource(),
                    ),
                )
                maybeStartDemoAutoAudition(state.songId)
            }

            is AnalysisState.Failed -> {
                if (_pageState.value is LoopPageState.Analyzing) {
                    dispatch(LoopPageEvent.AnalysisFailed(state.message))
                }
            }

            AnalysisState.Idle -> Unit
        }
    }

    private suspend fun runAnalysis(song: Song) {
        val accepted = try {
            analysisManager.analyze(song)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "analyze failed", e)
            dispatch(LoopPageEvent.AnalysisFailed(e.message ?: "分析失败"))
            return
        }
        if (!accepted) {
            _notice.value = "已有分析进行中"
        }
    }

    /** 波形补解码(契约 §2.1):解码成功前 UI 以网格降级,不阻塞页面。 */
    private fun refillPeaks(song: Song) {
        viewModelScope.launch {
            val peaks = try {
                withContext(Dispatchers.Default) {
                    val mono = pcmDecoder.decodeMono(song.filePath)
                    WaveformPeaks.buildPeaks(mono.data)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "refill peaks failed: " + e.message)
                null
            }
            if (peaks == null) return@launch
            val ready = _pageState.value as? LoopPageState.Ready ?: return@launch
            if (ready.songId != song.id) return@launch
            _peaks.value = peaks
        }
    }

    // ------------------------------------------------------------------ 分片预填

    private fun startPrefillInternal(window: LoopWindow) {
        val song = _song.value ?: return
        val current = _pageState.value as? LoopPageState.Ready ?: return
        if (current.window() != window) return
        if (song.isCue) {
            viewModelScope.launch {
                yield()
                dispatch(LoopPageEvent.PrefillFailed("CUE 分轨暂不支持无缝循环"))
            }
            return
        }

        // 先取消旧 job(新窗口/新候选让旧预填失效)。
        prefillJob?.cancel()
        prefillJob = null
        prefillToken = null

        // 首次起播/换歌后:播放器未 prepared → 先让 Play 把 sink configure 起来,
        // 预填延迟到 Play 之后再做。否则 seed 恒 PENDING,而 Play 又等 seed → 自锁。
        if (LoopPagePrefillPolicy.shouldDeferStart(previewPlayer.hasPlayer)) {
            deferredPrefillWindow = window
            Log.d(
                TAG,
                "ring prefill deferred until playback prepares sink window=" +
                    (window.lengthUs / 1_000_000L) + "s prefixOnly=pending" +
                    " reason=player-not-prepared",
            )
            return
        }
        deferredPrefillWindow = null

        // issue 00032/00035:预填范围由 LoopPagePrefillPolicy 决定(纯函数,可单测)。
        // - FULL/LOOP_ONLY/SEAM:整窗预填,ring 在 B 前/追播中填满 → REPLAYING 可无限 A↔B;
        //   只填 12s 前缀会在每次过 B 时重复开头 12s 再 coverage-resume(SEAM 真机复现);
        // - FREE 或超限窗口:12s 前缀,先保证首声;超限会明确标记给 UI。
        // seederWindow 只影响“解多少”,seed 仍写进完整 A/B 窗口的 ring(起点都是 A,帧号对齐)。
        // 非 FREE 的长窗口都要探测格式做整窗字节判定(SEAM/LOOP_ONLY 也需要整窗);
        // probedFormatFor 按歌曲缓存,同一首歌只探测一次。
        val needsFormat = current.mode != LoopPageMode.FREE &&
            window.lengthUs / 1_000L > LoopPagePrefillPolicy.LONG_WINDOW_MS
        val format = if (needsFormat) probedFormatFor(song) else null
        val plan = LoopPagePrefillPolicy.plan(
            window = window,
            mode = current.mode,
            sampleRate = format?.sampleRate ?: current.sampleRate,
            channels = format?.channels ?: 0,
        )
        val seederWindow = plan.window
        val prefixOnly = plan.prefixOnly
        val totalMs = (seederWindow.lengthUs / 1000L).coerceAtLeast(0L)
        _prefillLimitReason.value = plan.reason.wire.takeIf { plan.reason.needsExplicitWarning }
        Log.i(
            TAG,
            "ring prefill plan window=" + (window.lengthUs / 1_000_000L) + "s" +
                " prefixOnly=" + prefixOnly +
                " reason=" + plan.reason.wire +
                " mode=" + current.mode + " A=" + current.aMs + " B=" + current.bMs +
                " sr=" + (format?.sampleRate ?: current.sampleRate) +
                " ch=" + (format?.channels ?: -1) +
                " seederMs=" + totalMs,
        )

        prefillJob?.cancel()
        val token = Any()
        prefillToken = token

        // 先把**完整**窗口写给音频层,分片 seed 才能通过;不 seek/不播放。
        previewPlayer.applyWindowForPrefill(window)
        dispatch(LoopPageEvent.PrefillStarted)

        if (previewPlayer.isRingReadyFor(window)) {
            // 该窗口已经完整(上一轮预填/捕获):先 yield 再补 Ready。
            // viewModelScope 用 Main.immediate,直接 launch 会在当前 effect 批次里同步执行,
            // 导致 Play 跑到同批 SeekTo 之前;yield 保证外层 runner 先完成。
            viewModelScope.launch {
                yield()
                dispatch(LoopPageEvent.PrefillReady)
            }
            return
        }

        prefillJob = viewModelScope.launch {
            try {
                val seeder = RingChunkedSeeder(PREFILL_CHUNK_MS)
                val result = withContext(Dispatchers.Default) {
                    seeder.run(
                        // 解 seederWindow(整窗或 12s 前缀);seed 仍写完整 A/B 窗口的 ring。
                        window = seederWindow,
                        // 播放捕获/上一轮预填可能已覆盖前缀:从它之后继续追加。
                        startFrame = previewPlayer.ringCoveredFrames,
                        decode = { startUs, endUs ->
                            pcmDecoder.decodePcm16Range(song.filePath, startUs, endUs)
                        },
                        seed = { startFrame, segment ->
                            val seeded = seedPreviewChunk(song, window, startFrame, segment)
                            if (seeded && segment.sampleRate > 0) {
                                val coveredMs = (
                                    (startFrame + segment.frames) * 1000L / segment.sampleRate
                                    ).coerceIn(0L, totalMs)
                                val progress = if (totalMs > 0L) {
                                    coveredMs.toFloat() / totalMs.toFloat()
                                } else {
                                    0f
                                }
                                withContext(Dispatchers.Main) {
                                    dispatch(
                                        LoopPageEvent.PrefillProgress(
                                            progress = progress,
                                            coveredMs = coveredMs,
                                            totalMs = totalMs,
                                        ),
                                    )
                                }
                            }
                            seeded
                        },
                    )
                }
                if (prefillToken !== token) return@launch
                val latest = _pageState.value as? LoopPageState.Ready ?: return@launch
                if (latest.window() != window) return@launch

                Log.d(
                    TAG,
                    "ring prefill complete=" + result.complete +
                        " chunks=" + result.chunks +
                        " frames=" + result.appendedFrames +
                        " prefixOnly=" + prefixOnly +
                        " reason=" + plan.reason.wire +
                        " targetMs=" + totalMs +
                        " covered=" + previewPlayer.ringCoveredFrames +
                        " stop=" + result.stopReason + " window=" + window,
                )
                if (result.complete) {
                    if (prefixOnly) {
                        // 前缀就绪即可起播;不再等整环。
                        dispatch(LoopPageEvent.PrefillPartialReady(totalMs, totalMs))
                    } else {
                        dispatch(LoopPageEvent.PrefillReady)
                    }
                } else if (result.stopReason != null) {
                    dispatch(LoopPageEvent.PrefillFailed(result.stopReason))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (prefillToken === token) {
                    dispatch(LoopPageEvent.PrefillFailed(e.message ?: "环缓冲预填失败"))
                }
            } finally {
                if (prefillToken === token) {
                    prefillToken = null
                    prefillJob = null
                }
            }
        }
    }



    /**
     * 预览侧追加一片。首片可能早于用户按下播放:此时音频层还没有输出格式
     * (PENDING),后台等待重试(取消即退出),不阻塞 UI、不丢数据。
     */
    private suspend fun seedPreviewChunk(
        song: Song,
        window: LoopWindow,
        startFrame: Long,
        segment: Pcm16Segment,
    ): Boolean {
        var attempt = 0
        while (true) {
            val latest = _pageState.value as? LoopPageState.Ready
            if (latest == null || latest.window() != window) return false
            val result = previewPlayer.seedRingRange(
                window,
                startFrame,
                segment.data,
                segment.sampleRate,
                segment.channels,
            )
            if (result.isInstalled) return true
            if (result.status != LoopPcmEngine.SeedStatus.PENDING &&
                result.status != LoopPcmEngine.SeedStatus.REJECTED_WINDOW
            ) {
                // 格式/边界等硬拒绝:重试不会成功,停止追加(走音频层捕获兜底)。
                return false
            }
            attempt += 1
            if (attempt > PREVIEW_SEED_RETRY_LIMIT) {
                Log.d(TAG, "ring prefill gave up: " + result.status + " window=" + window)
                return false
            }
            delay(PREVIEW_SEED_RETRY_DELAY_MS)
        }
    }

    private fun cancelPrefillInternal() {
        prefillJob?.cancel()
        prefillJob = null
        prefillToken = null
        deferredPrefillWindow = null
        _prefillLimitReason.value = null
    }

    /**
     * 预填字节判定需要的文件格式(采样率/声道)。探测失败返回 null → 政策保守退回前缀。
     *
     * 只探测容器头(不解码),按歌曲缓存一次;与 PreviewPlayer 构造 SOURCE 时用的是同一个
     * [PcmFileFormatProbe],两边帧/字节口径一致。
     */
    private fun probedFormatFor(song: Song): PcmTrackFormat? {
        if (probedFormatSongId == song.id) return probedFormat
        val format = try {
            PcmFileFormatProbe.probe(song.filePath)
        } catch (t: Throwable) {
            Log.w(TAG, "prefill format probe failed: " + t.message)
            null
        }
        probedFormatSongId = song.id
        probedFormat = format
        return format
    }

    // ------------------------------------------------------------------ 预览

    /** 按当前 pageState 的 A/B 建立预览(幂等;同歌已 prepare 则复用)。 */
    private fun ensurePreview(song: Song): Boolean {
        if (previewPlayer.isPrepared && previewPlayer.songId == song.id) return true
        val ready = _pageState.value as? LoopPageState.Ready ?: return false
        return try {
            previewPlayer.prepare(song, ready.aMs, ready.bMs)
            true
        } catch (e: Exception) {
            Log.w(TAG, "prepare preview failed", e)
            _notice.value = "预览启动失败，请重试"
            false
        }
    }

    private fun modeStartMs(mode: LoopPageMode, aMs: Long, bMs: Long): Long = when (mode) {
        LoopPageMode.FULL -> 0L
        LoopPageMode.LOOP_ONLY -> (aMs - PreviewPlayer.LOOP_PREROLL_MS).coerceAtLeast(0L)
        // 极短循环段 B−3s < A 时取 A,与 reducer/PreviewPlayer 保持一致。
        LoopPageMode.SEAM -> maxOf(aMs, bMs - PreviewPlayer.SEAM_LEAD_MS)
        LoopPageMode.FREE -> 0L
    }

    // ------------------------------------------------------------------ 旧 API thin wrappers

    /** 四模式试听:同模式重复点击由 reducer 恒等 no-op(00008)。 */
    fun setMode(mode: PreviewMode) {
        dispatch(LoopPageEvent.SwitchMode(mode.toPageMode()))
    }

    fun togglePlay() {
        dispatch(LoopPageEvent.TogglePlay)
    }

    /**
     * 停止:暂停并回到当前模式起点(单次原子迁移,**不允许**任何路径自动恢复播放)。
     *
     * 旧实现是 TogglePlay + Seek 两次 dispatch:
     * - 两次派发之间可能插入迟到的 PrefillReady/首块回调,把 playback 改回 Playing;
     * - Seek 的落点(A−300ms 预卷)在窗口外 → 触发区外自由试听换源 → 暂停态仍写帧。
     * 现在由 reducer 的 [LoopPageEvent.Stop] 一次产出 Pause + CancelPrefill + RewindTo。
     */
    fun stopPreview() {
        if (_pageState.value !is LoopPageState.Ready) return
        dispatch(LoopPageEvent.Stop)
    }

    /** 波形点击 seek(展示口径);不自动开始播放。 */
    fun seekToDisplayMs(ms: Long) {
        dispatch(LoopPageEvent.Seek(ms))
    }

    /** 当前拖动位置 → A(松手语义:立即应用窗口)。 */
    fun setAFromCurrent() {
        val position = currentPositionMs()
        dispatch(LoopPageEvent.DragAStart(position))
        dispatch(LoopPageEvent.DragAEnd)
        dispatch(LoopPageEvent.CommitWindow)
    }

    /** 当前拖动位置 → B(松手语义:立即应用窗口)。 */
    fun setBFromCurrent() {
        val position = currentPositionMs()
        dispatch(LoopPageEvent.DragBStart(position))
        dispatch(LoopPageEvent.DragBEnd)
        dispatch(LoopPageEvent.CommitWindow)
    }

    fun seekToA() {
        val ready = _pageState.value as? LoopPageState.Ready ?: return
        dispatch(LoopPageEvent.Seek(ready.aMs))
    }

    /** 跳到 B−3s(接缝检查起点)。 */
    fun seekToSeam() {
        val ready = _pageState.value as? LoopPageState.Ready ?: return
        dispatch(
            LoopPageEvent.Seek(
                maxOf(ready.aMs, ready.bMs - PreviewPlayer.SEAM_LEAD_MS),
            ),
        )
    }

    /** 候选点击:应用 A/B 并试听当前模式(契约 §2.3)。 */
    fun applyCandidate(index: Int) {
        dispatch(LoopPageEvent.SelectCandidate(index))
    }

    /** 拖动/精调:只改视觉状态(不动预览窗口),松手由 [commitWindow] 应用。 */
    fun dragTo(handleA: Boolean, ms: Long) {
        val ready = _pageState.value as? LoopPageState.Ready ?: return
        val handle = if (handleA) LoopHandle.A else LoopHandle.B
        val dragging = ready.drag as? DragState.Dragging
        when {
            dragging == null -> dispatch(
                if (handleA) LoopPageEvent.DragAStart(ms) else LoopPageEvent.DragBStart(ms),
            )

            dragging.handle == handle -> dispatch(
                if (handleA) LoopPageEvent.DragAMove(ms) else LoopPageEvent.DragBMove(ms),
            )
        }
    }

    /** 松手才调:把当前 A/B 应用给预览播放器(新窗口会让 ring 失效并重新预填)。 */
    fun commitWindow() {
        dispatch(LoopPageEvent.CommitWindow)
    }

    /** 确认并保存 → 落库成功后 release + onSaved(播放该歌 + REPLACE_ONE + pop)。 */
    fun confirmAndSave(onSaved: (Song) -> Unit) {
        onSavedCallback = onSaved
        dispatch(LoopPageEvent.ConfirmAndSave)
    }

    /** 页内「取消最终结果」:confirmed 1→0(行保留),页面留在当前内存预览。 */
    fun demoteFinal() {
        dispatch(LoopPageEvent.Demote)
    }

    /** 页内「删除分析结果」:持久化成功后由 effect runner 发 NavigateBack。 */
    fun deleteResult() {
        dispatch(LoopPageEvent.Delete)
    }

    /** 页内「重新分析」/失败重试。 */
    fun startAnalysis() {
        val managerState = analysisManager.state.value
        if (managerState is AnalysisState.Decoding || managerState is AnalysisState.Analyzing) {
            _notice.value = "已有分析进行中"
            return
        }
        dispatch(LoopPageEvent.ManualReanalyze)
    }

    /**
     * 60fps 播放头插值:锚点 + 时间外推,按当前窗口折返;positionMs 仅作校正。
     *
     * 区外自由试听/自由模式**不折返**(issue 00023):播放头必须按真实媒体时间走,
     * 否则"拖到 0:30 却显示循环区内的位置"会再次制造"seek 被夹回"的错觉。
     */
    fun interpolatedPositionMs(nowElapsedRealtime: Long): Long {
        val ready = _pageState.value as? LoopPageState.Ready ?: return 0L
        // 00022/00033:从点击到首帧出声之间,播放器在 buffering 或本次 seek 还没落地,
        // **真实位置一步都没走** —— 锚点 = 播放器上一次报告的位置(不是目标)。
        // 这时禁止外推:否则指针会先跑到目标前面,落地那一刻再被真实位置拽回来。
        val loading = previewPlayer.buffering.value || awaitingSeekEpoch > 0L
        if (loading) {
            // 每帧刷新锚点时刻:解除冻结后的第一帧只从落点多走一帧,不会因为锚点停在
            // 点击时刻而前冲(那是另一种"跳一下")。
            anchorElapsedRealtime = nowElapsedRealtime
        }
        val playhead = LoopPlayhead.interpolate(
            state = ready,
            anchorMs = anchorMs,
            anchorElapsedRealtime = anchorElapsedRealtime,
            nowElapsedRealtime = nowElapsedRealtime,
            loading = loading,
        )
        LoopPlayheadProbe.note(
            playheadMs = playhead,
            frozen = loading || ready.playback !is PlaybackState.Playing,
        )
        return playhead
    }

    private fun currentPositionMs(): Long =
        (_pageState.value as? LoopPageState.Ready)?.positionMs ?: 0L

    /**
     * 记下本次操作 seek 的落地代号并进入"准备中"(issue 00033)。
     *
     * @param appliedEpochBefore 调用播放器**之前**读到的 [PreviewPlayer.seekAppliedEpoch]。
     *   只有代号真的变了(播放器真的 seek 了)才算"在等落地";没准备播放器/没 seek 时
     *   不能进入准备态,否则指针会白冻住。
     */
    private fun markSeekLanding(appliedEpochBefore: Long) {
        val applied = previewPlayer.seekAppliedEpoch
        if (applied == appliedEpochBefore) return
        awaitingSeekEpoch = applied
        awaitingSeekSinceMs = SystemClock.elapsedRealtime()
        if (!_preparing.value) _preparing.value = true
    }

    /** 结束"准备中":落地后的第一帧采样到达、超时兜底、或页面暂停/释放时调用。 */
    private fun clearPreparing() {
        awaitingSeekEpoch = 0L
        if (_preparing.value) _preparing.value = false
    }

    // ------------------------------------------------------------------ 宿主重建(场景 #45)

    /**
     * 新宿主(Activity/composition)首帧调用;旋转/分屏/深色模式/字体缩放重建后也走这里。
     *
     * 常规路径(播放器还活着)只重新挂探针、**不 seek 不重建** —— 位置连续;
     * 只有播放器在重建中丢过(旧 release 路径/异常)才按页面位置兜底重建。
     *
     * 注意:这里**不暂停主播放**(#107 裁决:分析期间不打断播放)。暂停只发生在真正进入
     * 结果页时(见 [onPageStateChanged]);配置变更重建也不能再 pause —— 主播放的 pause 会
     * 透传到进程级 SOURCE 闸门,把正在播放的预览数据源一起停住(场景 #45)。
     */
    fun onHostCreated() {
        val first = !hostEntered
        hostEntered = true
        val ready = _pageState.value as? LoopPageState.Ready
        val song = _song.value
        val action = previewHost.onHostCreated(
            pageReady = ready != null,
            pageSongId = song?.id,
        )
        Log.i(
            TAG,
            "host created gen=" + previewHost.generation + " action=" + action +
                " first=" + first + " prepared=" + previewPlayer.isPrepared +
                " song=" + song?.id +
                " page=" + (ready?.let { it.mode.name + "@" + it.positionMs }),
        )
        if (action != PreviewHostCreateAction.NONE && ready != null && song != null) {
            restorePreviewAfterHostRecreate(
                ready = ready,
                song = song,
                rebuildPlayer = action == PreviewHostCreateAction.RESTORE_FROM_PAGE_STATE,
            )
        }
    }

    /**
     * 页面状态变化（由 LoopScreen 组合驱动，含配置变更重建后的首帧）。
     *
     * @return true = 调用方应暂停主播放。只有**首次进入结果页**且此前未接管过时才返回 true;
     *   Loading/Analyzing/Failed 恒 false —— 从列表启动分析不打断正在播的歌。
     */
    fun onPageStateChanged(state: LoopPageState, mainPlaying: Boolean): Boolean =
        mainPlaybackHold.onPageStateChanged(state, mainPlaying)

    /**
     * 真正离开页面（配置变更重建不算）时调用。
     *
     * @return true = 进入结果页前主播放正在播,调用方应恢复播放;
     *   false = 进入前本来就是暂停(保持暂停),或分析期间直接返回(从未接管)。
     */
    fun onPageLeft(): Boolean = mainPlaybackHold.onPageLeft()

    /** 当前是否由本页面接管了主播放（诊断/单测可见）。 */
    val isHoldingMainPlayback: Boolean get() = mainPlaybackHold.isHolding

    /**
     * 宿主销毁/组合销毁时调用。
     *
     * 配置变更重建 → [PreviewHostDestroyAction.KEEP_ALIVE]:播放器原样保留,调用方
     * **不要**恢复主播放;真正离开页面 → [PreviewHostDestroyAction.RELEASE_AND_RESUME]:
     * 释放预览,调用方随后按 [onPageLeft] 的记录决定是否恢复主播放。
     */
    fun onHostDestroyed(isChangingConfigurations: Boolean): PreviewHostDestroyAction {
        val preparedBefore = previewPlayer.isPrepared
        val songBefore = previewPlayer.songId
        // 状态机内部落地:重建 → 重挂探针;真正离开 → releasePreview()。
        val action = previewHost.onHostDestroyed(isChangingConfigurations)
        Log.i(
            TAG,
            "host destroyed changingConfigurations=" + isChangingConfigurations +
                " action=" + action + " gen=" + previewHost.generation +
                " prepared(before)=" + preparedBefore + " song(before)=" + songBefore,
        )
        return action
    }

    /**
     * 重建后的预览恢复:
     * - 播放器还活着(REATTACH_ONLY):只对齐展示位置/必要时恢复播放,**不 seek、不重建**;
     * - 播放器丢过(RESTORE_FROM_PAGE_STATE):按页面位置从**页面当前位置**续上,绝不回到 A。
     */
    private fun restorePreviewAfterHostRecreate(
        ready: LoopPageState.Ready,
        song: Song,
        rebuildPlayer: Boolean,
    ) {
        val previewMode = ready.mode.toPreviewMode()
        val restoreMs = PreviewHostLifecyclePolicy.restoreDisplayMs(
            pagePositionMs = ready.positionMs,
            durationMs = ready.durationMs,
        )
        if (rebuildPlayer && !ensurePreview(song)) return
        val playing = ready.playback is PlaybackState.Playing ||
            ready.playback is PlaybackState.AwaitingPrefill
        val ok = previewPlayer.resumeAfterHostRecreate(
            songId = song.id,
            mode = previewMode,
            displayMs = restoreMs,
            playing = playing,
            freeAudition = ready.auditionOutside,
        )
        if (!ok) return
        anchorMs = restoreMs
        anchorElapsedRealtime = SystemClock.elapsedRealtime()
        Log.i(
            TAG,
            "host recreate -> restored preview song=" + song.id + " mode=" + previewMode +
                " pos=" + restoreMs + " playing=" + playing +
                " freeAudition=" + ready.auditionOutside,
        )
    }

    // ------------------------------------------------------------------ 释放 / 提示

    fun releasePreview() {
        cancelPrefillInternal()
        clearPreparing()
        previewPlayer.release()
    }

    fun clearNotice() {
        _notice.value = null
    }

    /**
     * debug-only:绕过曲库直接分析文件。返回后页面进入 Ready,后续
     * /debug/candidate、/debug/mode、/debug/preview-play 与普通歌曲同一路径。
     */
    fun analyzeFileDebug(path: String, durationMs: Long): Map<String, Any?> {
        val id = 9_000_000_000L + (path.hashCode().toLong() and 0x3fffffffL)
        val duration = durationMs.coerceAtLeast(1_000L)
        val song = Song(
            id = id,
            title = "probe:" + java.io.File(path).name,
            artist = "probe",
            album = "probe",
            filePath = path,
            duration = duration,
            mimeType = "audio/wav",
            size = runCatching { java.io.File(path).length() }.getOrDefault(0L),
            dateAdded = System.currentTimeMillis(),
        )
        debugSongId = id
        viewModelScope.launch {
            _song.value = song
            _peaks.value = null
            dispatch(LoopPageEvent.AnalysisProgress(AnalysisPhase.DECODING, 0f))
            runAnalysis(song)
        }

        val deadline = System.currentTimeMillis() + 30_000L
        while (System.currentTimeMillis() < deadline) {
            val ready = _pageState.value as? LoopPageState.Ready
            if (ready != null) {
                val candidates = ready.candidates.mapIndexed { index, c ->
                    linkedMapOf<String, Any?>(
                        "index" to index + 1,
                        "startMs" to c.startSamples * 1000L / ready.sampleRate.coerceAtLeast(1),
                        "endMs" to c.endSamples * 1000L / ready.sampleRate.coerceAtLeast(1),
                    )
                }
                return linkedMapOf(
                    "songId" to id,
                    "candidatesCount" to candidates.size,
                    "candidates" to candidates,
                    "path" to path,
                    "analyzing" to false,
                )
            }
            if (_pageState.value is LoopPageState.Failed) {
                return linkedMapOf(
                    "songId" to id,
                    "candidatesCount" to 0,
                    "error" to "analysis-failed",
                    "path" to path,
                )
            }
            Thread.sleep(100L)
        }
        return linkedMapOf(
            "songId" to id,
            "candidatesCount" to 0,
            "error" to "analysis-timeout",
            "path" to path,
        )
    }

    override fun onCleared() {
        LoopUiDebugHooks.selectCandidate = null
        LoopUiDebugHooks.uiSnapshot = null
        LoopUiDebugHooks.setMode = null
        LoopUiDebugHooks.previewPlay = null
        LoopUiDebugHooks.previewStop = null
        LoopUiDebugHooks.analyzeFile = null
        LoopUiDebugHooks.previewSeek = null
        cancelPrefillInternal()
        clearPreparing()
        previewPlayer.release()
        super.onCleared()
    }
}
