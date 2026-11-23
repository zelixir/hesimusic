package com.zjr.hesimusic.lab

import android.app.Activity
import android.content.Context
import androidx.compose.runtime.Composable
import com.zjr.hesimusic.data.model.Song
import com.zjr.hesimusic.loop.analysis.LoopAlgorithm
import com.zjr.hesimusic.loop.analysis.LoopCandidateKt
import com.zjr.hesimusic.loop.analysis.ProgressSink
import com.zjr.hesimusic.ui.loop.LoopViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 一次 Lab 双算法分析的产物:每条候选已带来源版本/两套排名。
 *
 * [candidates] = 初版 top N + 新版 top N 的并集(两版各自的行使用各自算法的边界;
 * 同一拍对可能出现两行,靠 [LoopCandidateKt.algorithm] 区分)。
 */
data class AlgoLabDualResult(
    val candidates: List<LoopCandidateKt>,
    val seamEnabled: Boolean,
)

/** algolab 实现的 JNI 双算法分析(仅 algolab provider 安装;prod/v2 为 null)。 */
fun interface AlgoLabDualAnalyzer {
    fun analyze(monoPcm: FloatArray, sampleRate: Int, sink: ProgressSink?): AlgoLabDualResult?
}

/**
 * 正式源集(prod/demo/v2)与 algolab 源集之间的**可选接线点**。
 *
 * 为什么放在 main:
 * - 歌曲列表 / 设置页 / MusicViewModel / 分析页 都是 main 的共享代码,algolab 的入口行、
 *   「点歌进分析页」、结果页的双算法面板必须在共享 UI 里有一个不依赖 algolab 类的钩子;
 * - 这个对象在 prod/demo/v2 里**永远不会被 install**,所有回调/Flow 保持默认:
 *   设置页不渲染 Lab 行、点歌行为与改动前一致、启动不做导入、分析页只有初版且无新入口;
 * - algolab 只在自己的 AndroidManifest 里注册 [com.zjr.hesimusic.lab.AlgolabBootstrapProvider],
 *   provider 在进程启动早期调用 [install] 把真正实现接上。
 */
object AlgoLabEntry {

    @Volatile
    private var openLabAction: ((Context) -> Unit)? = null

    /** 主界面(共享 MainActivity)创建完成后的 algolab 启动钩子(导入曲库/权限)。 */
    @Volatile
    var onHostCreated: ((Activity) -> Unit)? = null
        private set

    /**
     * 歌曲行点击拦截:返回 true 表示 algolab 已接管(导航到分析页),共享列表不再播放。
     *
     * 只有 algolab 安装该回调;prod/demo/v2 恒为 null → 点击仍走原来的播放。
     */
    @Volatile
    var onSongTap: ((Song) -> Boolean)? = null
        private set

    /** 双算法分析实现(algolab 安装;prod/demo/v2 为 null → 生产引擎路径不变)。 */
    @Volatile
    var dualAnalyzer: AlgoLabDualAnalyzer? = null
        private set

    @Volatile
    private var loadAlgorithmVersion: (() -> LoopAlgorithm)? = null

    @Volatile
    private var saveAlgorithmVersion: ((LoopAlgorithm) -> Unit)? = null

    /** 结果页「算法版本 + 参数」面板(algolab 安装;prod/demo/v2 为 null → 不渲染)。 */
    @Volatile
    var loopAlgorithmPanel: (@Composable (LoopViewModel) -> Unit)? = null
        private set

    private val _algorithmVersion = MutableStateFlow(LoopAlgorithm.LEGACY)

    /** 结果页当前选中的候选版本(进程内 + 持久化;prod 恒为 LEGACY)。 */
    val algorithmVersion: StateFlow<LoopAlgorithm> = _algorithmVersion.asStateFlow()

    /** 设置页是否显示「算法实验室」入口(prod/demo/v2 恒为 false)。 */
    val isLabEntryAvailable: Boolean
        get() = openLabAction != null

    fun openLab(context: Context) {
        openLabAction?.invoke(context)
    }

    fun shouldInterceptSongTap(song: Song): Boolean = onSongTap?.invoke(song) == true

    /** 切换结果页候选版本;algolab 同时持久化,下次进入仍是上次选择。 */
    fun selectAlgorithmVersion(version: LoopAlgorithm) {
        if (_algorithmVersion.value == version) return
        _algorithmVersion.value = version
        saveAlgorithmVersion?.invoke(version)
    }

    /** 仅供 algolab 结果页/单测复位(生产代码不调用)。 */
    internal fun clearForTest() {
        openLabAction = null
        onHostCreated = null
        onSongTap = null
        dualAnalyzer = null
        loadAlgorithmVersion = null
        saveAlgorithmVersion = null
        loopAlgorithmPanel = null
        _algorithmVersion.value = LoopAlgorithm.LEGACY
    }

    /** 仅由 algolab 源集的 bootstrap provider 调用。 */
    fun install(
        openLab: (Context) -> Unit,
        onHostCreated: (Activity) -> Unit,
        onSongTap: (Song) -> Boolean,
        dualAnalyzer: AlgoLabDualAnalyzer? = null,
        loadAlgorithmVersion: (() -> LoopAlgorithm)? = null,
        saveAlgorithmVersion: ((LoopAlgorithm) -> Unit)? = null,
        loopAlgorithmPanel: (@Composable (LoopViewModel) -> Unit)? = null,
    ) {
        openLabAction = openLab
        this.onHostCreated = onHostCreated
        this.onSongTap = onSongTap
        this.dualAnalyzer = dualAnalyzer
        this.loadAlgorithmVersion = loadAlgorithmVersion
        this.saveAlgorithmVersion = saveAlgorithmVersion
        this.loopAlgorithmPanel = loopAlgorithmPanel
        _algorithmVersion.value = loadAlgorithmVersion?.invoke() ?: LoopAlgorithm.LEGACY
    }
}
