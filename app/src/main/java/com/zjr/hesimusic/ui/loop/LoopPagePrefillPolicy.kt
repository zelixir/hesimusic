package com.zjr.hesimusic.ui.loop

import com.zjr.hesimusic.loop.LoopWindow
import com.zjr.hesimusic.loop.analysis.RingChunkedSeeder
import com.zjr.hesimusic.loop.audio.LoopPcmEngine
import com.zjr.hesimusic.ui.loop.state.LoopPageMode
import com.zjr.hesimusic.ui.loop.state.LoopPageSourcePolicy

/**
 * 预览页预填策略(纯函数,便于单测)。
 *
 * 背景(issue 00032):
 * - M3′ 的 ring 只有被预填/捕获覆盖过的部分才能重放;**分片前缀预填一旦安装,
 *   `LoopPcmEngine.captureLocked` 就不再覆盖 ring**(见 seedRingRange 注释),
 *   ring 会永远停在 [A, A+12s);
 * - 完整循环(FULL)且 A>0 从**曲首**起播,有 A 秒前奏可用:此时整窗预填能在到达 B
 *   之前把 [A,B) 填满,REPLAYING 才能无限 A↔B;只填 12s 前缀则到 B 播完 12s 就
 *   coverage-resume 到 A+12s,循环断掉(真机 1344)。
 *
 * 规则:
 * - 窗口 <= 30s:整窗(与旧行为一致,30s 内必然在 ring 上限内);
 * - FULL 且 A>0(有前奏):窗口时长 <= [LoopPcmEngine.MAX_LOOP_DURATION_US] 且
 *   ringBytes <= [LoopPcmEngine.MAX_RING_BYTES] → 整窗;超限 → 12s 前缀 + 明确标记;
 * - 其余模式(LOOP_ONLY/SEAM/FREE/A=0 的 FULL):窗口 > 30s 仍只填 12s 前缀,
 *   起播不等整环;恢复由播放捕获/后续 seed 负责。
 */
internal object LoopPagePrefillPolicy {

    const val LONG_WINDOW_MS = 30_000L
    const val PREFIX_MAX_MS = 12_000L

    /** 预填范围决策原因(日志/单测;wire 用于日志字段 reason=...)。 */
    enum class Reason(val wire: String) {
        /** 窗口不超 30s:整窗。 */
        SHORT_WINDOW("short-window"),

        /** FULL+A>0 且整窗在引擎上限内:整窗预填。 */
        FULL_PRELUDE_FITS("fits"),

        /** FULL+A>0 但窗口 > 300s:退回 12s 前缀。 */
        FULL_PRELUDE_TOO_LONG("too-long"),

        /** FULL+A>0 但整窗 PCM > 64MB:退回 12s 前缀。 */
        FULL_PRELUDE_RING_TOO_LARGE("ring-too-large"),

        /** 其它长窗口(LOOP_ONLY/SEAM/FREE 等):12s 前缀即可起播。 */
        PREFIX_ONLY("prefix-only"),

        /** 探测不到采样率/声道:不敢整窗,保守退回前缀。 */
        FORMAT_UNKNOWN("format-unknown"),
        ;

        /** 是否因为 FULL 整窗预填超限而退回前缀(UI 要明确提示"只能单次回绕")。 */
        val isFullPreludeLimit: Boolean
            get() = this == FULL_PRELUDE_TOO_LONG || this == FULL_PRELUDE_RING_TOO_LARGE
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
        val hasPrelude = LoopPageSourcePolicy.hasPrelude(
            mode = mode,
            aMs = window.loopStartUs / 1_000L,
            bMs = window.loopEndUs / 1_000L,
        )
        if (!hasPrelude) {
            // 从 A 起播:前缀先让首声更快;后面的覆盖由播放捕获/后续 seed 补。
            return Plan(prefix(window), prefixOnly = true, reason = Reason.PREFIX_ONLY)
        }
        if (sampleRate <= 0 || channels <= 0) {
            // 不知道格式就不知道 ring 字节数 —— 不能赌整窗,退回前缀(旧行为)。
            return Plan(prefix(window), prefixOnly = true, reason = Reason.FORMAT_UNKNOWN)
        }
        if (window.lengthUs > LoopPcmEngine.MAX_LOOP_DURATION_US) {
            return Plan(prefix(window), prefixOnly = true, reason = Reason.FULL_PRELUDE_TOO_LONG)
        }
        val bytesPerFrame = channels * 2L
        val frames = LoopPcmEngine.usLengthToFrameCeil(window.lengthUs, sampleRate)
        val ringBytes = frames * bytesPerFrame
        if (ringBytes > LoopPcmEngine.MAX_RING_BYTES) {
            return Plan(prefix(window), prefixOnly = true, reason = Reason.FULL_PRELUDE_RING_TOO_LARGE)
        }
        return Plan(window, prefixOnly = false, reason = Reason.FULL_PRELUDE_FITS)
    }

    /** 12s 前缀窗口(起点不变,种子帧号仍与完整 A/B 对齐)。 */
    fun prefix(window: LoopWindow): LoopWindow {
        val endUs = minOf(window.loopEndUs, window.loopStartUs + PREFIX_MAX_MS * 1_000L)
        return LoopWindow(window.songId, window.loopStartUs, endUs)
    }

    /** 目标窗口按片长可切出的片数(向上取整);238s 整窗 -> 119,12s 前缀 -> 6。 */
    fun chunkCount(
        plan: Plan,
        chunkMs: Int = RingChunkedSeeder.DEFAULT_CHUNK_MS,
    ): Int {
        val lengthMs = plan.window.lengthUs / 1_000L
        val chunk = chunkMs.coerceAtLeast(1).toLong()
        return ((lengthMs + chunk - 1L) / chunk).toInt()
    }
}
