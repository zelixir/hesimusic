package com.zjr.hesimusic.ui.loop

import com.zjr.hesimusic.loop.LoopWindow
import com.zjr.hesimusic.loop.analysis.RingChunkedSeeder
import com.zjr.hesimusic.loop.audio.LoopPcmEngine
import com.zjr.hesimusic.ui.loop.state.LoopPageMode

/**
 * 预览页预填策略(纯函数,便于单测)。
 *
 * 背景:
 * - M3′ 的 ring 只有被预填/捕获覆盖过的部分才能重放;**分片预填一旦安装种子,
 *   `LoopPcmEngine.captureLocked` 就不再覆盖 ring**(见 seedRingRange 注释),
 *   ring 的最终覆盖完全由预填范围决定;
 * - 在 B 点进入 REPLAYING 时,能重放的长度就是预填覆盖长度。只填 12s 前缀时,
 *   越过 B 后播完 A..A+12s 就 coverage-resume 到 A+12s,于是**每次过 B 都把
 *   开头 12s 重复一遍再跳走**(issue 00035 真机 1348 SEAM:chunks=6,12.04s 后
 *   degrade targetUs=A+12s);填满整窗才能无限 A↔B。
 * - 所有会循环 [A,B) 的模式(FULL / LOOP_ONLY / SEAM)都有这个问题,不只是
 *   FULL+A>0;FREE 不环回,不需要整窗。
 *
 * 规则:
 * - 窗口 <= 30s:整窗(必然在引擎上限内);
 * - FREE:12s 前缀(不环回,只保证首声);
 * - 其它模式:格式已知,且整窗 <= [LoopPcmEngine.MAX_LOOP_DURATION_US]、
 *   ringBytes <= [LoopPcmEngine.MAX_RING_BYTES] → 整窗;
 *   超限(或格式未知)→ 12s 前缀,并给 UI 明确提示,不静默降级。
 */
internal object LoopPagePrefillPolicy {

    const val LONG_WINDOW_MS = 30_000L
    const val PREFIX_MAX_MS = 12_000L

    /** 预填范围决策原因(日志/单测;wire 用于日志字段 reason=...)。 */
    enum class Reason(val wire: String) {
        /** 窗口不超 30s:整窗。 */
        SHORT_WINDOW("short-window"),

        /** 非 FREE 且整窗在引擎上限内:整窗预填(FULL/LOOP_ONLY/SEAM 都需要)。 */
        WINDOW_FITS("fits"),

        /** 整窗 > 300s:退回 12s 前缀。 */
        WINDOW_TOO_LONG("too-long"),

        /** 整窗 PCM > 64MB:退回 12s 前缀。 */
        WINDOW_RING_TOO_LARGE("ring-too-large"),

        /** FREE 长窗口:12s 前缀即可起播(不环回)。 */
        PREFIX_ONLY("prefix-only"),

        /** 探测不到采样率/声道:不敢整窗,保守退回前缀。 */
        FORMAT_UNKNOWN("format-unknown"),
        ;

        /** 是否因为整窗预填超限而退回前缀。 */
        val isWindowLimit: Boolean
            get() = this == WINDOW_TOO_LONG || this == WINDOW_RING_TOO_LARGE

        /**
         * UI 是否必须明确提示"只能单次回绕"。
         *
         * 超限和格式未知都意味着 ring 只会覆盖 12s 前缀,越过 B 会重复开头再跳;
         * 不能静默降级(issue 00035)。
         */
        val needsExplicitWarning: Boolean
            get() = isWindowLimit || this == FORMAT_UNKNOWN
    }

    /**
     * 预填计划。
     *
     * @param window 实际解码/seed 的窗口
     * @param prefixOnly true = 只填前缀(起播不等整环);false = 整窗
     * @param reason 决策原因(日志字段 reason=)
     */
    data class Plan(
        val window: LoopWindow,
        val prefixOnly: Boolean,
        val reason: Reason,
    )

    /**
     * 播放器尚未 prepared 时,预填必须先让位给起播:
     * seedRingRange 在 sink 未 configure 时恒 PENDING,而 sink 要 Play 后才 configure;
     * 若此时还进入「等预填→Play」就会自锁。
     */
    fun shouldDeferStart(isPlayerPrepared: Boolean): Boolean = !isPlayerPrepared

    /**
     * 预填范围决策(纯函数)。
     *
     * @param mode 当前试听模式
     * @param sampleRate 文件采样率(探测失败传 <=0)
     * @param channels 文件声道数(探测失败传 <=0;整窗判断需要它,未知时保守前缀)
     */
    fun plan(
        window: LoopWindow,
        mode: LoopPageMode,
        sampleRate: Int,
        channels: Int,
    ): Plan {
        val lengthMs = window.lengthUs / 1_000L
        if (lengthMs <= LONG_WINDOW_MS) {
            return Plan(window, prefixOnly = false, reason = Reason.SHORT_WINDOW)
        }
        if (mode == LoopPageMode.FREE) {
            // 自由模式是整曲直通,不环回 [A,B),不需要整窗。
            return Plan(prefix(window), prefixOnly = true, reason = Reason.PREFIX_ONLY)
        }
        if (sampleRate <= 0 || channels <= 0) {
            // 不知道格式就不知道 ring 字节数 —— 不能赌整窗,退回前缀(旧行为)。
            return Plan(prefix(window), prefixOnly = true, reason = Reason.FORMAT_UNKNOWN)
        }
        if (window.lengthUs > LoopPcmEngine.MAX_LOOP_DURATION_US) {
            return Plan(prefix(window), prefixOnly = true, reason = Reason.WINDOW_TOO_LONG)
        }
        val bytesPerFrame = channels * 2L
        val frames = LoopPcmEngine.usLengthToFrameCeil(window.lengthUs, sampleRate)
        val ringBytes = frames * bytesPerFrame
        if (ringBytes > LoopPcmEngine.MAX_RING_BYTES) {
            return Plan(prefix(window), prefixOnly = true, reason = Reason.WINDOW_RING_TOO_LARGE)
        }
        return Plan(window, prefixOnly = false, reason = Reason.WINDOW_FITS)
    }

    /** 12s 前缀窗口(起点不变,种子帧号仍与完整 A/B 对齐)。 */
    fun prefix(window: LoopWindow): LoopWindow {
        val endUs = minOf(window.loopEndUs, window.loopStartUs + PREFIX_MAX_MS * 1_000L)
        return LoopWindow(window.songId, window.loopStartUs, endUs)
    }

    /** 目标窗口按片长可切出的片数(向上取整);238s 整窗 -> 120,12s 前缀 -> 6。 */
    fun chunkCount(
        plan: Plan,
        chunkMs: Int = RingChunkedSeeder.DEFAULT_CHUNK_MS,
    ): Int {
        val lengthMs = plan.window.lengthUs / 1_000L
        val chunk = chunkMs.coerceAtLeast(1).toLong()
        return ((lengthMs + chunk - 1L) / chunk).toInt()
    }
}
