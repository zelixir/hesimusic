package com.zjr.hesimusic.loop.audio

import android.content.Context
import android.provider.Settings
import java.util.concurrent.atomic.AtomicLong

/**
 * Step B:接缝/起播切换的静默守卫(默认关闭)。
 *
 * 只有 hesi_seam_guard_ms > 0 才生效:
 *   冻结位置 -> pause -> 静默 guardMs -> flush -> play
 * 期间 sink 收到的样本按消费处理、直接丢弃,绝不写 delegate。
 * guardMs=0 时 [enter] 返回 false,调用方走原路径,行为与之前逐调用一致。
 */
object SeamTransitionGuard {

    const val SETTING_KEY = "hesi_seam_guard_ms"

    /** 默认 0 = 关闭。 */
    @Volatile
    var guardMs: Int = 0

    /** 单测替换 sleep;null = Thread.sleep。 */
    @Volatile
    var sleepOverride: ((Int) -> Unit)? = null

    private val lock = Any()
    @Volatile private var active = false
    @Volatile private var enteredCount = 0L
    private val skips = AtomicLong(0L)
    @Volatile private var lastGuardAtMs = 0L
    @Volatile private var lastGuardReason: String? = null
    @Volatile private var resumePtsUs = Long.MIN_VALUE

    fun isActive(): Boolean = active

    /** guard 期间 sink 必须丢弃样本(按已消费返回)。 */
    fun shouldDrop(): Boolean = active

    fun noteSkips(frames: Int) {
        if (frames > 0) skips.addAndGet(frames.toLong())
    }

    fun refresh(context: Context?) {
        if (context == null) return
        guardMs = runCatching {
            Settings.Global.getInt(context.contentResolver, SETTING_KEY, 0)
        }.getOrDefault(0).coerceIn(0, 2_000)
    }

    /**
     * 统一入口;guardMs=0 或已处于 guard 中返回 false(调用方执行原逻辑)。
     */
    fun enter(
        reason: String,
        targetPtsUs: Long,
        onFreeze: () -> Unit = {},
        pause: () -> Unit,
        flush: () -> Unit,
        play: () -> Unit = {},
    ): Boolean {
        if (guardMs <= 0) return false
        synchronized(lock) {
            if (active) return false
            active = true
            enteredCount += 1L
            lastGuardAtMs = System.currentTimeMillis()
            lastGuardReason = reason
            resumePtsUs = targetPtsUs
        }
        try {
            onFreeze()
            pause()
            val ms = guardMs
            (sleepOverride ?: { Thread.sleep(it.toLong()) })(ms)
            flush()
            play()
        } finally {
            active = false
        }
        return true
    }

    fun status(): Map<String, Any?> = linkedMapOf(
        "guardMs" to guardMs,
        "guardEntered" to enteredCount,
        "guardSkips" to skips.get(),
        "lastGuardAtMs" to lastGuardAtMs,
        "lastGuardReason" to lastGuardReason,
        "resumePtsUs" to resumePtsUs,
    )

    fun resetForTest() {
        active = false
        guardMs = 0
        sleepOverride = null
        enteredCount = 0L
        skips.set(0L)
        lastGuardAtMs = 0L
        lastGuardReason = null
        resumePtsUs = Long.MIN_VALUE
    }
}
