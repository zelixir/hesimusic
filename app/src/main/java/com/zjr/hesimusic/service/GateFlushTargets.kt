package com.zjr.hesimusic.service

import android.content.Context
import androidx.media3.exoplayer.audio.AudioSink
import android.provider.Settings
import android.util.Log

/**
 * issue 00035:抢占时把被抢占方**已经提交进 AudioTrack** 的音频 flush 掉。
 *
 * 只使用明确指向某一路的 sink 引用:
 * - MAIN 由 MediaModule 在创建主播放 sink 时 setMainSink;
 * - PREVIEW 由 PreviewPlayer 在创建预览 sink 时 setPreviewSink。
 * 不做按 owner/名字的泛化查表,避免把正在播放的另一路也 flush(2.6.50 回归)。
 *
 * 开关 hesi_gate_flush_on_claim 默认开;关闭时完全保持旧行为(只 pause)。
 */
object GateFlushTargets {

    private const val TAG = "LoopGate"
    const val SETTING_KEY = "hesi_gate_flush_on_claim"

    private class Target(val sinkId: Int, val flush: () -> Unit)

    @Volatile
    private var main: Target? = null
    @Volatile
    private var preview: Target? = null

    /** 单测覆盖开关;null = 读 Settings.Global。 */
    @Volatile
    var enabledOverrideForTest: Boolean? = null

    fun setMainSink(sink: AudioSink?) {
        main = sink?.let {
            val id = System.identityHashCode(it)
            Target(id) { it.flush() }
        }
    }

    fun setPreviewSink(sink: AudioSink?) {
        preview = sink?.let {
            val id = System.identityHashCode(it)
            Target(id) { it.flush() }
        }
    }

    fun clearPreviewSink(sink: AudioSink?) {
        if (sink != null && preview?.sinkId == System.identityHashCode(sink)) preview = null
    }

    fun flushMain(context: Context?): Boolean = flush("MAIN", main, context)

    fun flushPreview(context: Context?): Boolean = flush("PREVIEW", preview, context)

    private fun flush(owner: String, target: Target?, context: Context?): Boolean {
        val t = target ?: return false
        if (!enabled(context)) {
            runCatching { Log.i(TAG, "claim flush skipped owner=" + owner + " disabled") }
            return false
        }
        val ok = runCatching { t.flush() }.isSuccess
        runCatching {
            Log.i(
                TAG,
                "claim flush owner=" + owner + " sinkId=" + t.sinkId + " ok=" + ok,
            )
        }
        return ok
    }

    private fun enabled(context: Context?): Boolean {
        enabledOverrideForTest?.let { return it }
        val ctx = context ?: return true
        return runCatching {
            Settings.Global.getInt(ctx.contentResolver, SETTING_KEY, 1) != 0
        }.getOrDefault(true)
    }

    fun resetForTest() {
        main = null
        preview = null
        enabledOverrideForTest = null
    }

    /** 单测:注入两个可计数 target,验证 flush 只作用于指定一路。 */
    fun setTargetsForTest(
        mainSinkId: Int,
        mainFlush: () -> Unit,
        previewSinkId: Int,
        previewFlush: () -> Unit,
    ) {
        main = Target(mainSinkId, mainFlush)
        preview = Target(previewSinkId, previewFlush)
    }
}
