package com.zjr.hesimusic.lab

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.os.Build
import android.util.Log
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.zjr.hesimusic.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * 主界面(MainActivity)创建后的 algolab 启动流程:
 * 1. 只读判断来源(原版 JSON 导出 / MediaStore);
 * 2. JSON 可用 → 后台导入,顶部进度对话框显示「已读取 N 首」;
 * 3. 没有 JSON → 已有 READ_MEDIA_AUDIO 则直接 MediaStore 导入,否则只请求这一次权限;
 * 4. 导入失败静默(日志 + 保留现有曲库),不阻塞启动、不弹错误。
 *
 * 导入本身在 [AlgolabLibraryImporter] 的应用级 CoroutineScope 里跑,Activity 重建不中断;
 * 这里的对话框只负责展示。仅 algolab 清单注册 provider 时才会走到本对象。
 */
object AlgolabStartup {

    private const val TAG = "AlgolabStartup"
    private val started = AtomicBoolean(false)

    fun onHostCreated(activity: Activity) {
        if (!BuildConfig.ALGO_LAB) return
        if (!started.compareAndSet(false, true)) return
        val host = activity as? ComponentActivity ?: return
        val importer = runCatching { activity.applicationContext.algolabLibraryImporter() }
            .onFailure { Log.w(TAG, "resolver importer failed", it) }
            .getOrNull() ?: return

        // registerForActivityResult 必须在 onCreate 返回前注册;这里由 MainActivity 在
        // onCreate 末尾调用,满足约束。即使本次不需要权限也只是注册一个空回调。
        val permissionLauncher = host.registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (granted) {
                val job = importer.startMediaStoreImport()
                if (job != null) observe(host, importer, job)
            } else {
                Log.i(TAG, "READ_MEDIA_AUDIO denied; keep current library")
            }
        }

        host.lifecycleScope.launch {
            val plan = withContext(Dispatchers.IO) {
                runCatching { importer.planStartupImport() }
                    .onFailure { Log.w(TAG, "plan startup import failed", it) }
                    .getOrNull()
            } ?: return@launch
            when (plan) {
                AlgolabImportPlan.AlreadyImported -> {
                    Log.i(TAG, "library already imported; nothing to do")
                }
                is AlgolabImportPlan.Json -> {
                    val job = importer.startJsonImport(plan.file, plan.fingerprint)
                    if (job != null) observe(host, importer, job)
                }
                AlgolabImportPlan.MediaStore -> {
                    if (host.hasAudioReadPermission()) {
                        val job = importer.startMediaStoreImport()
                        if (job != null) observe(host, importer, job)
                    } else {
                        permissionLauncher.launch(requiredAudioPermission())
                    }
                }
            }
        }
    }

    private fun observe(host: ComponentActivity, importer: AlgolabLibraryImporter, importJob: Job) {
        val density = host.resources.displayMetrics.density
        val messageView = TextView(host).apply {
            text = "正在导入曲库…"
            setPadding(0, 0, 0, (8 * density).roundToInt())
        }
        val progressBar = ProgressBar(
            host,
            null,
            android.R.attr.progressBarStyleHorizontal,
        ).apply {
            isIndeterminate = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        val container = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            val horizontal = (20 * density).roundToInt()
            setPadding(horizontal, (8 * density).roundToInt(), horizontal, 0)
            addView(
                messageView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(progressBar)
        }
        val dialog = AlertDialog.Builder(host)
            .setTitle("导入原版曲库")
            .setView(container)
            .setCancelable(false)
            .create()
        dialog.show()

        val collectJob = host.lifecycleScope.launch {
            importer.progress.collect { state ->
                when (state) {
                    is AlgolabImportProgress.Running -> {
                        messageView.text = state.message
                        if (state.total > 0) {
                            progressBar.isIndeterminate = false
                            progressBar.max = state.total
                            progressBar.progress = state.done
                        } else {
                            progressBar.isIndeterminate = true
                        }
                    }
                    is AlgolabImportProgress.Done -> {
                        dismissQuietly(dialog)
                        Toast.makeText(host, doneMessage(state.summary), Toast.LENGTH_LONG).show()
                    }
                    is AlgolabImportProgress.Failed -> {
                        dismissQuietly(dialog)
                        Log.w(TAG, "import failed: " + state.message)
                    }
                    AlgolabImportProgress.Idle -> Unit
                }
            }
        }
        host.lifecycleScope.launch {
            importJob.join()
            collectJob.cancel()
            dismissQuietly(dialog)
        }
    }

    private fun doneMessage(summary: AlgolabImportSummary): String = when (summary.source) {
        "json" -> "曲库已导入:" + summary.songs + " 首(含 " + summary.cueSongs + " 首 CUE 分轨)"
        else -> "已从媒体库导入:" + summary.songs + " 首"
    }

    private fun dismissQuietly(dialog: AlertDialog) {
        runCatching { if (dialog.isShowing) dialog.dismiss() }
    }

    private fun requiredAudioPermission(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
}
