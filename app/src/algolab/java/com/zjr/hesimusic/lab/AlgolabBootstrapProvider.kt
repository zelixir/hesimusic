package com.zjr.hesimusic.lab

import android.app.Activity
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import com.zjr.hesimusic.BuildConfig
import com.zjr.hesimusic.data.model.Song
import com.zjr.hesimusic.loop.analysis.LoopAlgorithm
import com.zjr.hesimusic.loop.analysis.ProgressSink
import com.zjr.hesimusic.ui.common.UiNavigationHooks

/**
 * algolab 的进程启动接线点(仅 algolab 清单注册,prod/demo/v2 不存在)。
 *
 * 用 ContentProvider 的原因与 debug 侧 DebugInitProvider 相同:无需改 main 的
 * HesiMusicApplication/MainActivity;provider 在进程启动早期实例化,把
 * [AlgoLabEntry] 的共享钩子接到 algolab 实现上:
 * - 设置页出现「算法实验室(AlgoLab)」一行;
 * - MainActivity 创建后自动导入原版曲库(带进度);
 * - 歌曲行点击 → 原版 LoopScreen(分析/候选/试听)。
 *
 * 这里只做接线,不碰 Hilt/DB(provider.onCreate 可能早于 Application.onCreate),
 * 真正的依赖在进入 MainActivity 后经 EntryPointAccessors 懒解析。
 */
class AlgolabBootstrapProvider : ContentProvider() {

    override fun onCreate(): Boolean {
        if (!BuildConfig.ALGO_LAB) return true
        val app = context?.applicationContext ?: return true
        AlgoLabEntry.install(
            openLab = { appContext -> openLabActivity(appContext) },
            onHostCreated = { activity -> AlgolabStartup.onHostCreated(activity) },
            onSongTap = { song -> openLoopScreen(song) },
            dualAnalyzer = object : AlgoLabDualAnalyzer {
                override fun analyze(
                    monoPcm: FloatArray,
                    sampleRate: Int,
                    sink: ProgressSink?,
                ): AlgoLabDualResult? =
                    AlgolabDualEngine.analyze(app, monoPcm, sampleRate, sink)
            },
            loadAlgorithmVersion = { AlgolabLoopSettingsStore.loadAlgorithmVersion(app) },
            saveAlgorithmVersion = { version ->
                AlgolabLoopSettingsStore.saveAlgorithmVersion(app, version)
            },
            loopAlgorithmPanel = { viewModel -> AlgolabLoopAlgorithmPanel(viewModel) },
        )
        return true
    }

    private fun openLabActivity(context: Context) {
        val intent = Intent(context, AlgoLabActivity::class.java)
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    private fun openLoopScreen(song: Song): Boolean {
        if (!AlgolabEntryPolicy.shouldInterceptSongTap(song)) return false
        val navigate = UiNavigationHooks.navigate ?: return false
        navigate("loop/" + song.id)
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}
