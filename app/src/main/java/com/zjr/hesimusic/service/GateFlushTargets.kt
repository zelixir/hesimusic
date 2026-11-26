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

    /** debug 端点运行期覆盖;优先级高于 Settings,重启失效。 */
    @Volatile
    var runtimeOverride: Boolean? = null

    private val flushCalls = java.util.concurrent.atomic.AtomicLong(0L)
    private val skipped = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var lastFlushOk: Boolean = false
    @Volatile private var lastFlushOwner: String? = null
    @Volatile private var lastFlushAtMs: Long = 0L
    @Volatile private var lastFlushSinkId: Int = -1

    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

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
            skipped.incrementAndGet()
            runCatching { Log.i(TAG, "claim flush skipped owner=" + owner + " disabled") }
            return false
        }
        val action = Runnable {
            val ok = runCatching { t.flush() }.isSuccess
            flushCalls.incrementAndGet()
            lastFlushOk = ok
            lastFlushOwner = owner
            lastFlushAtMs = System.currentTimeMillis()
            lastFlushSinkId = t.sinkId
            runCatching {
                Log.i(
                    TAG,
                    "claim flush owner=" + owner + " sinkId=" + t.sinkId + " ok=" + ok +
                        " calls=" + flushCalls.get(),
                )
            }
        }
        // flush 必须回到主播放线程(ExoPlayer application looper)执行,不能在音频线程直接动 AudioTrack。
        val onMain = runCatching {
            android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
        }.getOrDefault(true)
        if (onMain) {
            action.run()
            return lastFlushOk
        }
        val posted = mainHandler.post(action)
        return posted
    }

    fun status(context: Context?): Map<String, Any?> = linkedMapOf(
        "flushOnClaim" to enabled(context),
        "runtimeOverride" to runtimeOverride,
        "flushCalls" to flushCalls.get(),
        "skipped" to skipped.get(),
        "lastFlushOk" to lastFlushOk,
        "lastFlushOwner" to lastFlushOwner,
        "lastFlushAtMs" to lastFlushAtMs,
        "lastFlushSinkId" to lastFlushSinkId,
    )

    private fun enabled(context: Context?): Boolean {
        runtimeOverride?.let { return it }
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
        runtimeOverride = null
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
