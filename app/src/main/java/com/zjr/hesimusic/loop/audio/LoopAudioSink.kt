package com.zjr.hesimusic.loop.audio

import android.media.AudioFormat
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import com.zjr.hesimusic.core.invariants.LoopInvariantProbes
import com.zjr.hesimusic.loop.LoopWindow
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 生产版 M3' sink：包住 delegate（DefaultAudioSink），在 PCM 层完成无缝环回。
 *
 * 探针已验证的硬约束全部保留：
 * - 重放用的 direct ByteBuffer 必须 LITTLE_ENDIAN；
 * - delegate 没吃完时必须复用**同一个** ByteBuffer 实例重试；
 * - release 后置 disabled，防止收尾期被再次泵入（探针曾在 stop 后多打一个 seam）；
 * - 重放期不调用 delegate.playToEndOfStream() / 不进入 ended 态（AudioTrack 不 stop）。
 *
 * 时间域约定（生产实现的核心不变量）：
 * - engine 内部：capture/plan/currentPosition/replay chunk 全部是**媒体时间**（0 起）；
 * - delegate：handleBuffer PTS = 引擎媒体时间 + 当前 outputStreamOffsetUs；
 * - controller.positionUs：媒体时间（getCurrentPositionUs 已归一化）；
 * - outputStreamOffsetUs 可能先于 configure 被 ExoPlayer 设置（探针实测 1e12），
 *   所以 configure 绝不能重置它，只能在 setOutputStreamOffsetUs 回调里更新。
 *
 * 本类不 import 任何 android.* 运行时 API（只用 media3 的 Format/C），因此可以在
 * JVM 单测里配 FakeAudioSink 直接跑。
 */
@UnstableApi
class LoopAudioSink(
    private val controller: LoopAudioController,
    delegate: AudioSink,
    private val gateOwner: com.zjr.hesimusic.service.AudioOutputGate.Owner? = null,
) : ForwardingAudioSink(delegate), com.zjr.hesimusic.loop.audio.DebugAudioSink {

    private val engine: LoopPcmEngine
        get() = controller.engine

    @Volatile
    private var sampleRate: Int = 0

    @Volatile
    private var channelCount: Int = 0

    @Volatile
    private var bytesPerFrame: Int = 0

    /** issue 00035:该 sink 累计消费/写出的帧数(两路同时 >0 = 双路发声)。 */
    private val totalWrittenFrames = java.util.concurrent.atomic.AtomicLong(0L)

    /** 最近一次 writeToDelegate 是否因闸门不符被丢弃(调用方据此跳过 tap)。 */
    private var lastWriteBlocked: Boolean = false

    @Volatile
    private var pcmIsFloat: Boolean = false

    @Volatile
    private var configured: Boolean = false

    @Volatile
    private var outputStreamOffsetUs: Long = 0L

    /** release 之后禁止再启动重放。 */
    @Volatile
    private var released: Boolean = false

    @Volatile
    private var disabled: Boolean = false

    private var pendingInput: PendingInput? = null
    private var pendingReplay: PendingReplay? = null

    /** ring 预分配未完成时的背压重试计数。 */
    private var preallocRetries: Int = 0

    // ---- LoopPerf 诊断计数（1Hz Log.d） ----
    private var pumpCalls: Long = 0L
    private var pumpWriteFrames: Long = 0L
    private var lastPumpWrote: Long = 0L
    private var playToEndCalls: Long = 0L
    private var isEndedCalls: Long = 0L
    private var lastDelegateEnded: Boolean = false
    private var positionPumpCalls: Long = 0L
    private var lastPerfLogNanos: Long = 0L

    // 活性看门狗：pendingReplay 长时间零消费时自愈，绝不永久卡 REPLAYING。
    private var stuckReplayAttempts: Int = 0
    private var stuckReplaySinceNanos: Long = 0L

    /**
     * 00032 真机：重放零消费判定必须按**墙钟**，不能按调用次数。
     *
     * 重放泵由 getCurrentPositionUs/handleBuffer 以 ~200Hz 驱动，AudioTrack 满时
     * 连续 20 次「0 消费」只要几十~100ms —— 这是正常背压，不是卡死。旧实现 20 次即自愈，
     * 会在健康播放中突然放弃重放并丢掉 delegate 仍持有的输入 buffer，下一段源输入
     * 触发 DefaultAudioSink 的 checkArgument(inputBuffer == buffer) -> ExoPlaybackException。
     *
     * 默认 250ms（远大于一次 AudioTrack 排空），测试可通过 internal var 缩短。
     */
    internal var stuckReplayTimeoutNanos: Long = STUCK_REPLAY_TIMEOUT_NANOS
    internal var maxStuckReplayWrites: Int = MAX_STUCK_REPLAY_WRITES

    /** 最近一次成功交给 delegate 的起始媒体 PTS（含 offset 域）；用于拒绝倒退重放。 */
    private var lastDelegatePtsUs: Long = Long.MIN_VALUE

    /** issue 00035 接缝层指标:上一块写入来源(input/source/replay),用来定位重放第一块。 */
    private var lastMeterSource: String? = null

    /** 同一次写入的**媒体域** PTS；A-055 比较 configure 前后连续性时不受 offset 变化影响。 */
    private var lastDelegateMediaPtsUs: Long = Long.MIN_VALUE

    /** 最近一次输入 buffer 的媒体 PTS；用于自动识别 seek 大跳变。 */
    private var lastInputPtsUs: Long = Long.MIN_VALUE

    /** A-049：renderer 是否处于 play 态（空 buffer 只在重放/暂停态合法）。 */
    @Volatile
    private var sinkPlaying: Boolean = false

    /** A-055：configure 后首帧 PTS 与 configure 前最后一段的连续性。 */
    private var flushSeq: Long = 0L
    private var configureFlushSeq: Long = 0L
    private var preConfigureLastMediaPtsUs: Long = Long.MIN_VALUE
    private var configureSongId: Long? = null
    private var firstPtsAfterConfigure: Boolean = false

    /** 上一次同步给引擎的窗口；窗口变化时丢弃旧窗口的 pending 重放 chunk。 */
    private var observedWindow: LoopWindow? = null

    private class PendingInput(
        val buffer: ByteBuffer,
        /** 这段输入第一个样本的媒体时间 PTS（已归一化，不含 output offset）。 */
        val baseMediaPtsUs: Long,
        /** plan 的转发起点（绝对 buffer 偏移）。 */
        val forwardStartOffset: Int,
        /** plan 的转发终点（绝对 buffer 偏移，= B 截断点）。 */
        val forwardEndOffset: Int,
        val plan: LoopPcmEngine.BufferPlan,
    )

    private class PendingReplay(
        val chunk: LoopPcmEngine.ReplayChunk,
        val buffer: ByteBuffer,
        /** 剩余数据第一个样本的**媒体时间** PTS；写 delegate 时再加当前 output offset。 */
        var ptsUs: Long,
    )

    private enum class SeamRouteState { NORMAL, SEAM, WAIT_SOURCE, FALLBACK }

    private class PendingSeam(
        val data: ByteArray,
        var offset: Int,
        val ptsUs: Long,
        val source: Boolean,
    )

    private var seamBuffer: LoopSeamSpliceBuffer? = null
    private var seamState = SeamRouteState.NORMAL
    private var seamPrepared = false
    private var seamSeekIssued = false
    private var seamBypass = false
    /** 每完成一次 S→源环回累加一个 L；所有 delegate PTS 都加它，位置查询再减回。 */
    private var seamPtsBiasUs = 0L
    private var pendingSeam: PendingSeam? = null
    private val seamQueue = ArrayDeque<PendingSeam>()
    private var seamDiscontinuityCount = 0L
    private var seamSwitchCount = 0L
    private var seamDeferCount = 0L
    private var seamVerifyFailCount = 0L
    private var seamMaxGapFrames = 0L

    // ------------------------------------------------------------------ AudioSink

    private var lastConfiguredFormat: Format? = null
    private var lastConfiguredBufferSize: Int = -1
    private var lastConfiguredChannelConfig: IntArray? = null

    override fun configure(format: Format, bufferSize: Int, audioTrackChannelConfig: IntArray?) {
        if (!SeamTransitionGuard.enter(
                reason = "configure",
                targetPtsUs = lastDelegateMediaPtsUs,
                pause = { runCatching { super.pause() } },
                flush = { configureInternal(format, bufferSize, audioTrackChannelConfig) },
                play = { runCatching { super.play() } },
            )
        ) {
            configureInternal(format, bufferSize, audioTrackChannelConfig)
        }
    }

    private fun configureInternal(
        format: Format,
        bufferSize: Int,
        audioTrackChannelConfig: IntArray?,
    ) {
        val bpf = bytesPerFrameOf(format)
        val sameFormat = configured &&
            lastConfiguredFormat == format &&
            lastConfiguredBufferSize == bufferSize &&
            ((lastConfiguredChannelConfig == null && audioTrackChannelConfig == null) ||
                (lastConfiguredChannelConfig != null && audioTrackChannelConfig != null &&
                    lastConfiguredChannelConfig!!.contentEquals(audioTrackChannelConfig)))
        sampleRate = format.sampleRate.coerceAtLeast(1)
        channelCount = format.channelCount.coerceAtLeast(1)
        bytesPerFrame = bpf
        pcmIsFloat = format.pcmEncoding == C.ENCODING_PCM_FLOAT
        configured = sampleRate > 0 && channelCount > 0 && bpf > 0
        if (sameFormat) {
            // 1s 分块路径每块都会上报同一个 Format:只刷新 window,不再重建 AudioTrack。
            observedWindow = controller.window
            engine.setWindow(controller.window)
            runCatching {
                Log.d(
                    "LoopSinkConfigure",
                    "LoopSinkConfigure sr=" + sampleRate + " ch=" + channelCount +
                        " fmt=" + format.pcmEncoding + " forwarded=false",
                )
            }
            return
        }
        released = false
        disabled = false
        // 注意：不要在这里重置 outputStreamOffsetUs。
        // ExoPlayer 会在 configure 之前先调 setOutputStreamOffsetUs（探针实测 1e12），
        // 重置会把 sink 时间轴打回媒体时间，导致 PTS 与 A/B 不同域、捕获永不命中。
        // A-055 / A-NEW-09：先记录 configure 前的事实，再清 pending（顺序不能反）。
        preConfigureLastMediaPtsUs = lastDelegateMediaPtsUs
        configureSongId = controller.window?.songId
        configureFlushSeq = flushSeq
        firstPtsAfterConfigure = false
        LoopInvariantProbes.onSinkConfigure(hadPendingReplay = pendingReplay != null)

        pendingInput = null
        pendingReplay = null
        stuckReplayAttempts = 0
        stuckReplaySinceNanos = 0L
        lastDelegatePtsUs = Long.MIN_VALUE
        lastDelegateMediaPtsUs = Long.MIN_VALUE
        lastInputPtsUs = Long.MIN_VALUE

        controller.onFormatConfigured(sampleRate, channelCount, bpf, pcmIsFloat)
        observedWindow = controller.window
        engine.setWindow(controller.window)
        lastConfiguredFormat = format
        lastConfiguredBufferSize = bufferSize
        lastConfiguredChannelConfig = audioTrackChannelConfig?.copyOf()
        runCatching {
            Log.d(
                "LoopSinkConfigure",
                "LoopSinkConfigure sr=" + sampleRate + " ch=" + channelCount +
                    " fmt=" + format.pcmEncoding + " forwarded=true",
            )
        }
        super.configure(format, bufferSize, audioTrackChannelConfig)
    }

    override fun handleBuffer(
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int,
    ): Boolean {
        if (SeamTransitionGuard.shouldDrop()) {
            SeamTransitionGuard.noteSkips(
                if (bytesPerFrame > 0) buffer.remaining() / bytesPerFrame else 0,
            )
            buffer.position(buffer.limit())
            return true
        }
        val allowed = SinkWriteAudit.onWrite(
            sink = "M3",
            expected = gateOwner,
            buffer = buffer,
            presentationTimeUs = presentationTimeUs,
            sampleRate = sampleRate,
            channels = channelCount,
            bytesPerFrame = bytesPerFrame,
            source = "input",
        )
        if (!allowed) {
            // 闸门不符:丢弃本 buffer(标记消费),并让 sink 侧立刻停住。
            buffer.position(buffer.limit())
            runCatching { pause() }
            return true
        }
        val before = buffer.position()
        val result = handleBufferInner(buffer, presentationTimeUs, encodedAccessUnitCount)
        val bytes = (buffer.position() - before).coerceAtLeast(0)
        if (bytesPerFrame > 0 && bytes > 0) {
            totalWrittenFrames.addAndGet(bytes.toLong() / bytesPerFrame)
        }
        return result
    }

    override fun debugWrittenFrames(): Long = totalWrittenFrames.get()

    override fun debugGateOwner(): String? = gateOwner?.name

    override fun debugFlush() {
        runCatching { flush() }
    }

    /**
     * issue 00035 P0:所有直写 delegate 的路径(输入/重放/seam)统一走这里,
     * 保证计数 + 闸门断言 + 重复检测不遗漏。
     */
    private fun writeToDelegate(
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        source: String,
    ): Boolean {
        lastWriteBlocked = false
        // issue 00035 接缝层指标:重放第一块 = B→A 跳变(M3′)。只读 buffer、只写进程内环形缓冲。
        val replaySeam = source == "replay" && lastMeterSource != "replay"
        lastMeterSource = source
        SeamJumpMeter.onBuffer(
            key = this,
            buffer = buffer,
            sampleRate = sampleRate,
            channels = channelCount,
            bytesPerFrame = bytesPerFrame,
            ptsUs = presentationTimeUs,
            source = source,
            expectedJumpUs = -(controller.window?.lengthUs ?: 0L),
            seamAtStart = replaySeam,
            seamAtEnd = false,
        )
        runCatching {
            Log.d(
                "LoopDupTrace",
                "delegate sink=M3 source=" + source + " ptsUs=" + presentationTimeUs +
                    " frames=" + (if (bytesPerFrame > 0) buffer.remaining() / bytesPerFrame else 0) +
                    " pos=" + buffer.position() + "/" + buffer.limit(),
            )
        }
        val allowed = SinkWriteAudit.onWrite(
            sink = "M3",
            expected = gateOwner,
            buffer = buffer,
            presentationTimeUs = presentationTimeUs,
            sampleRate = sampleRate,
            channels = channelCount,
            bytesPerFrame = bytesPerFrame,
            source = source,
        )
        if (!allowed) {
            lastWriteBlocked = true
            buffer.position(buffer.limit())
            runCatching { pause() }
            return true
        }
        val before = buffer.position()
        val accepted = super.handleBuffer(buffer, presentationTimeUs, 1)
        val written = (buffer.position() - before).coerceAtLeast(0)
        if (written > 0 && bytesPerFrame > 0) {
            totalWrittenFrames.addAndGet(written.toLong() / bytesPerFrame)
            SinkWriteAudit.onConsumed(
                sink = "M3",
                buffer = buffer,
                startOffset = before,
                consumedBytes = written,
                presentationTimeUs = presentationTimeUs,
                sampleRate = sampleRate,
                channels = channelCount,
                bytesPerFrame = bytesPerFrame,
                source = source,
            )
        }
        return accepted
    }

    private fun handleBufferInner(
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int,
    ): Boolean {
        if (released || disabled) {
            buffer.position(buffer.limit())
            return true
        }
        if (!configured || bytesPerFrame <= 0) {
            return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        }

        syncWindow()

        if (seamRouteActive()) {
            val handled = handleSeamBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
            if (seamState != SeamRouteState.FALLBACK) return handled
            // 失败回退：buffer 未被消费时落到 M3′ 正常路径。
            if (buffer.position() >= buffer.limit()) return false
        }

        // ring 预分配未完成：对 delegate 施加背压（不消费本 buffer），
        // 避免音频线程自己分配 64MB，也避免丢数据。超时后降级为直通。
        if (engine.isPreallocationPending()) {
            if (preallocRetries++ < MAX_PREALLOC_RETRIES) {
                return false
            }
            preallocRetries = 0
            engine.abandonPreallocation()
        } else {
            preallocRetries = 0
        }

        // 背压重试：delegate 没吃完的输入必须用同一个 ByteBuffer 继续。
        val pending = pendingInput
        if (pending != null) {
            if (pending.buffer === buffer) {
                return continuePendingInput(buffer)
            }
            // 正常不会发生（renderer 必须重传同一个 buffer）。真发生了说明 delegate
            // 还持有旧 buffer：先 flush 释放，避免下一笔 handleBuffer 撞断言。
            dropPendingInputSafely()
        }

        val frames = buffer.remaining() / bytesPerFrame
        if (frames <= 0) {
            // A-049：正常播放态出现的空 buffer 是异常（源侧短读/丢帧），不能静默吞掉。
            LoopInvariantProbes.onSinkEmptyBuffer(
                replaying = engine.state == LoopPcmEngine.State.REPLAYING,
                playing = sinkPlaying,
            )
            // 空 buffer 在重放态也要消费掉，避免 renderer 因 false 反复重试空 buffer。
            if (engine.state == LoopPcmEngine.State.REPLAYING) {
                pump()
                buffer.position(buffer.limit())
                return true
            }
            return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        }

        // 引擎只看媒体时间（0 起）；delegate 仍看“媒体时间 + 当前 output offset”。
        val mediaPts = presentationTimeUs - outputStreamOffsetUs
        if (!firstPtsAfterConfigure) {
            firstPtsAfterConfigure = true
            // 跨 flush/seek 不比较（A-054）；只有 configure 未伴随 flush 时才要求 PTS 连续。
            if (flushSeq == configureFlushSeq &&
                preConfigureLastMediaPtsUs != Long.MIN_VALUE &&
                controller.window?.songId == configureSongId
            ) {
                LoopInvariantProbes.onSinkFirstPtsAfterConfigure(
                    kotlin.math.abs(mediaPts - preConfigureLastMediaPtsUs),
                )
            }
        }
        val stateBefore = engine.state
        val prevInputPts = lastInputPtsUs
        lastInputPtsUs = mediaPts
        if (prevInputPts != Long.MIN_VALUE &&
            kotlin.math.abs(mediaPts - prevInputPts) > INPUT_PTS_JUMP_US
        ) {
            // ExoPlayer 偶尔不在 seek 后调 handleDiscontinuity；输入 PTS 大跳变
            // 等价于时间戳不连续，主动重置 delegate 基线，否则后续重放 PTS 会被拒收。
            lastDelegatePtsUs = Long.MIN_VALUE
            try {
                super.handleDiscontinuity()
                Log.w(
                    "LoopPerf",
                    "input pts jump " + prevInputPts + "->" + mediaPts +
                        " -> delegate discontinuity",
                )
            } catch (_: Throwable) {
            }
        }
        if (engine.isPostFlushPhasePending()) {
            try {
                Log.d(
                    "LoopPerf",
                    "input pendingPhase rawPts=" + presentationTimeUs +
                        " offset=" + outputStreamOffsetUs +
                        " mediaPts=" + mediaPts +
                        " " + engine.debugStateString(),
                )
            } catch (_: Throwable) {
            }
        }

        // 重放态节流：只有 pump() 真的写出 >0 帧，才消费/丢弃这个输入 buffer。
        // 否则返回 false 让 renderer 重试（重试即再次泵），解码器不会被喂到 EOS。
        if (engine.state == LoopPcmEngine.State.REPLAYING) {
            // 不变量：重放态收到 PTS < A 的输入（降级 seek 把播放头拉到前奏）时，
            // 必须立刻退出重放转 CAPTURING，否则 pump 无有效帧会永久卡死。
            val w = controller.window
            if (w != null && mediaPts < w.loopStartUs && engine.onPreludeInput(mediaPts)) {
                dropPendingReplaySafely()
                try {
                    Log.w("LoopPerf", "replay->capture prelude mediaPtsUs=" + mediaPts + " A=" + w.loopStartUs)
                } catch (_: Throwable) {
                }
            }
            if (engine.state == LoopPcmEngine.State.REPLAYING) {
                // discontinuity 未伴随 flush 时，用第一段新输入 PTS 重新定位相位。
                if (engine.isPostFlushPhasePending() && engine.tryRephaseFromInput(mediaPts)) {
                    buffer.position(buffer.limit())
                    pump()
                    return true
                }
                if (engine.state != LoopPcmEngine.State.REPLAYING) {
                    dropPendingReplaySafely()
                }
                logInputState("rephase", mediaPts, stateBefore)
                if (engine.state == LoopPcmEngine.State.REPLAYING) {
                    val written = pump()
                    if (written > 0L) {
                        buffer.position(buffer.limit())
                        return true
                    }
                    return false
                }
                // tryRephaseFromInput 把状态切回 CAPTURING（seek 到前奏）：落到下面正常处理。
            }
        }

        val plan = engine.onBuffer(mediaPts, frames, buffer)
        logInputState("onBuffer", mediaPts, stateBefore)
        if (plan.discard || plan.forwardLength <= 0) {
            buffer.position(buffer.limit())
            engine.onInputDrained(plan)
            logInputState("onDrained", mediaPts, stateBefore)
            if (plan.enterReplayWhenDrained) {
                pump()
            } else if (engine.state == LoopPcmEngine.State.REPLAYING) {
                pump()
            }
            return true
        }

        val start = plan.forwardOffset
        val end = start + plan.forwardLength
        buffer.position(start)
        buffer.limit(end)
        val before = buffer.position()
        val accepted = super.handleBuffer(
            buffer,
            mediaPts + outputStreamOffsetUs,
            1,
        )
        val after = buffer.position()
        if (after > before) {
            lastDelegatePtsUs = mediaPts + outputStreamOffsetUs
            lastDelegateMediaPtsUs = mediaPts
            controller.tapPcm(buffer, before, after - before)
        }

        if (after >= end) {
            pendingInput = null
            engine.onInputDrained(plan)
            logInputState("onDrained", mediaPts, stateBefore)
            if (plan.enterReplayWhenDrained) {
                pump()
            }
            return true
        }

        pendingInput = PendingInput(
            buffer = buffer,
            baseMediaPtsUs = mediaPts,
            forwardStartOffset = start,
            forwardEndOffset = end,
            plan = plan,
        )
        return false
    }

    private fun handleSeamBuffer(
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int,
    ): Boolean {
        val seam = seamBuffer ?: return false
        val originalLimit = buffer.limit()
        val inputStart = buffer.position()
        val frames = buffer.remaining() / bytesPerFrame
        if (frames <= 0) {
            pumpSeam()
            return pendingSeam == null
        }
        val mediaPts = presentationTimeUs - outputStreamOffsetUs
        if (seamBypass) {
            buffer.position(inputStart)
            return writeSourceSlice(buffer, mediaPts, buffer.remaining(), originalLimit)
        }

        // 先写掉 delegate 没吃完的 S/源片段，背压优先。
        if (pendingSeam != null) {
            if (!writePendingSeam()) return false
        }

        if (seamState == SeamRouteState.SEAM) {
            buffer.position(originalLimit)
            pumpSeam()
            return pendingSeam == null
        }

        if (seamState == SeamRouteState.WAIT_SOURCE) {
            val targetUs = frameToUsCeil(seam.resumeFrame())
            if (kotlin.math.abs(mediaPts - targetUs) <= 10_000L) {
                switchSeamToSource()
                // 落到下面，用同一个 buffer 正常写源。
            } else {
                // 源还没 seek 到 A+Δ：丢弃输入，必要时顺延一个 Δ，绝不静音卡死。
                buffer.position(originalLimit)
                if (pendingSeam == null && seam.seamDeferCount < 2L) {
                    val deferred = seam.deferSeam()
                    if (deferred != null) {
                        seamDeferCount += 1L
                        queueSeam(
                            deferred,
                            frameToUsCeil(seam.windowEndFrame + seam.seamDeferCount * seam.deltaFrames),
                        )
                        pumpSeam()
                    }
                }
                return true
            }
        }

        // NORMAL：只放行到 B-Δ；跨过边界就切 S。
        // 判定统一用 media µs：bDeltaUs = B - Δ（不从帧号反推，避免帧量化/口径差）。
        val currentWindow = controller.window
        val bDeltaUs = if (currentWindow != null) {
            (currentWindow.loopEndUs - controller.seamDeltaUs)
                .coerceAtLeast(currentWindow.loopStartUs)
        } else {
            frameToUsCeil(seam.windowEndFrame - seam.deltaFrames)
        }
        val bDeltaFrame = usToFrameCeil(bDeltaUs)
        val startFrame = usToFrameFloor(mediaPts)
        if (mediaPts >= bDeltaUs - 500_000L) {
            seamLog(
                "check mediaPts=" + mediaPts + " startFrame=" + startFrame +
                    " bFrame=" + seam.windowEndFrame + " bDeltaFrame=" + bDeltaFrame +
                    " bDeltaUs=" + bDeltaUs + " prefix=" + seam.isPrefixReady +
                    " suffix=" + seam.isSuffixReady +
                    " decision=" + if (seam.isPrefixReady && seam.isSuffixReady) "ROUTE" else "SKIP_PREPARE",
            )
        }
        if (mediaPts >= bDeltaUs) {
            if (!seam.isPrefixReady || !seam.isSuffixReady) {
                buffer.position(inputStart)
                buffer.limit(originalLimit)
                seamState = SeamRouteState.FALLBACK
                seamLog("skip reason=PREPARE mediaPts=" + mediaPts)
                return false
            }
            if (!tryBeginSeam(seam, buffer, 0, minOf(frames.toLong(), seam.deltaFrames).toInt())) {
                buffer.position(inputStart)
                buffer.limit(originalLimit)
                seamState = SeamRouteState.FALLBACK
                return false
            }
            buffer.position(originalLimit)
            pumpSeam()
            if (seamBypass) {
                buffer.position(inputStart)
                buffer.limit(originalLimit)
                return writeSourceSlice(buffer, mediaPts, buffer.remaining(), originalLimit)
            }
            return pendingSeam == null
        }

        val framesToBoundary = bDeltaFrame - startFrame
        if (frames.toLong() <= framesToBoundary) {
            val ok = writeSourceSlice(buffer, mediaPts, buffer.remaining(), originalLimit)
            return ok
        }

        // 先校验（此时 buffer 里仍有边界样本），再只转发到边界。
        if (!seamPrepared) {
            seamPrepared = seam.prepareSeamPrefix() && seam.prepareSeamSuffix()
        }
        if (!seamPrepared) {
            buffer.position(inputStart)
            buffer.limit(originalLimit)
            seamState = SeamRouteState.FALLBACK
            Log.w("LoopPerf", "seam prepare unavailable -> fallback M3'")
            return false
        }
        val liveBytes = minOf(
            (frames - framesToBoundary).toInt() * bytesPerFrame,
            (seam.deltaFrames * bytesPerFrame).toInt(),
        )
        if (!tryBeginSeam(seam, buffer, framesToBoundary.toInt() * bytesPerFrame, liveBytes / bytesPerFrame)) {
            buffer.position(inputStart)
            buffer.limit(originalLimit)
            seamState = SeamRouteState.FALLBACK
            Log.w("LoopPerf", "seam verify failed -> fallback M3'")
            return false
        }
        // 只写边界前源音频。
        val before = buffer.position()
        val srcStart = buffer.position()
        buffer.limit(srcStart + framesToBoundary.toInt() * bytesPerFrame)
        val sourceOk = writeSourceSlice(buffer, mediaPts, framesToBoundary.toInt() * bytesPerFrame, buffer.limit())
        if (!sourceOk) {
            buffer.position(originalLimit)
            return false
        }
        buffer.position(originalLimit)
        pumpSeam()
        return pendingSeam == null
    }

    private fun tryBeginSeam(
        seam: LoopSeamSpliceBuffer,
        buffer: ByteBuffer,
        liveOffsetBytes: Int,
        liveFrames: Int,
    ): Boolean {
        if (!seamPrepared) {
            seamPrepared = seam.prepareSeamPrefix() && seam.prepareSeamSuffix()
        }
        if (!seamPrepared) {
            seamLog("skip reason=PREPARE x=" + seam.isPrefixReady + " y=" + seam.isSuffixReady)
            return false
        }
        val live = ByteArray(maxOf(0, liveFrames) * bytesPerFrame)
        if (live.isNotEmpty()) {
            val dup = buffer.duplicate()
            dup.position(buffer.position() + liveOffsetBytes)
            dup.get(live, 0, live.size)
        }
        if (!seam.verifyLivePrefix(live, liveFrames)) {
            seamVerifyFailCount += 1L
            seamLog("skip reason=VERIFY liveFrames=" + liveFrames)
            return false
        }
        if (!seam.beginSeam()) {
            seamLog("skip reason=BEGIN x=" + seam.isPrefixReady + " y=" + seam.isSuffixReady)
            return false
        }
        resetDelegateForSeam("enter")
        seamState = SeamRouteState.SEAM
        seamSwitchCount += 1L
        seamSeekIssued = false
        if (!seamSeekIssued) {
            seamSeekIssued = true
            controller.seamSeekRequested?.invoke(
                frameToUsCeil(seam.windowStartFrame + seam.deltaFrames),
            )
        }
        val xPts = frameToUsCeil(seam.windowEndFrame - seam.deltaFrames)
        val yPts = frameToUsCeil(seam.windowEndFrame)
        seamLog("begin pts=" + xPts + " bytes=" + seam.seamPrefixBytes().size + "+" + seam.seamSuffixBytes().size)
        queueSeam(seam.seamPrefixBytes(), xPts)
        queueSeam(seam.seamSuffixBytes(), yPts)
        seamLog("route switch=" + seamSwitchCount + " seek=" + (seam.windowStartFrame + seam.deltaFrames))
        return true
    }

    private fun resetDelegateForSeam(reason: String) {
        try {
            super.handleDiscontinuity()
        } catch (_: Throwable) {
        }
        lastDelegatePtsUs = Long.MIN_VALUE
        lastDelegateMediaPtsUs = Long.MIN_VALUE
        lastInputPtsUs = Long.MIN_VALUE
        seamDiscontinuityCount += 1L
        seamLog("discontinuity reason=" + reason + " count=" + seamDiscontinuityCount)
    }

    private fun switchSeamToSource() {
        // S 的 Y 结束在 B+Δ，而源要从 raw A+Δ 继续：这是跨轮回跳。
        // 先 flush 清掉 delegate 里旧时间轴/残留，再重置时间戳基线。
        try {
            super.flush()
        } catch (_: Throwable) {
        }
        resetDelegateForSeam("resume")
        seamState = SeamRouteState.NORMAL
        seamSeekIssued = false
        seamPtsBiasUs += (controller.window?.lengthUs ?: 0L)
        seamLog("bias=" + seamPtsBiasUs)
        seamLog("switch to source resumeFrame=" + (seamBuffer?.resumeFrame() ?: -1L))
    }

    private fun queueSeam(data: ByteArray, ptsUs: Long) {
        if (data.isEmpty()) return
        seamQueue.addLast(PendingSeam(data, 0, ptsUs, source = false))
    }

    private fun writePendingSeam(): Boolean {
        val pending = pendingSeam ?: return true
        val remaining = pending.data.size - pending.offset
        if (remaining <= 0) {
            pendingSeam = null
            return true
        }
        val slice = ByteBuffer.wrap(pending.data, pending.offset, remaining)
        val before = slice.position()
        val consumedFrames = pending.offset / bytesPerFrame
        val pts = pending.ptsUs + consumedFrames * 1_000_000L / sampleRate
        val accepted = try {
            writeToDelegate(slice, pts + outputStreamOffsetUs + seamPtsBiasUs, "seam")
        } catch (t: Throwable) {
            try {
                Log.w("LoopPerf", "seam write failed pts=" + pts, t)
            } catch (_: Throwable) {
            }
            pendingSeam = null
            seamQueue.clear()
            seamBypass = true
            seamState = SeamRouteState.NORMAL
            seamLog("fallback reason=WRITE_FAIL pts=" + pts)
            return false
        }
        val consumed = slice.position() - before
        if (consumed > 0) {
            if (!lastWriteBlocked) {
                controller.tapPcm(slice, before, consumed)
                seamBuffer?.noteOutput(
                    usToFrameFloor(pts),
                    (consumed / bytesPerFrame).toLong(),
                )
            }
            lastDelegatePtsUs = pts + outputStreamOffsetUs + seamPtsBiasUs
            lastDelegateMediaPtsUs = pts
            pending.offset += consumed
        }
        if (pending.offset >= pending.data.size) {
            pendingSeam = null
            return true
        }
        return accepted
    }

    private fun pumpSeam(): Boolean {
        while (pendingSeam != null || seamQueue.isNotEmpty()) {
            if (pendingSeam == null) pendingSeam = seamQueue.removeFirst()
            if (!writePendingSeam()) return false
        }
        val seam = seamBuffer ?: return true
        if (seamState != SeamRouteState.SEAM) return true
        val resume = seam.finishSeam()
        seamState = SeamRouteState.WAIT_SOURCE
        try {
            Log.d("LoopPerf", "seam done resumeFrame=" + resume + " defer=" + seamDeferCount)
        } catch (_: Throwable) {
        }
        return true
    }

    private fun writeSourceSlice(
        buffer: ByteBuffer,
        mediaPtsUs: Long,
        bytes: Int,
        restoreLimit: Int,
    ): Boolean {
        val start = buffer.position()
        val end = minOf(start + bytes, restoreLimit)
        if (mediaPtsUs >= (controller.window?.loopEndUs ?: Long.MAX_VALUE) - 3_000_000L ||
            seamState != SeamRouteState.NORMAL || seamBypass
        ) {
            seamLog(
                "source write pts=" + mediaPtsUs + " start=" + start + " end=" + end +
                    " limit=" + restoreLimit + " state=" + seamState + " bypass=" + seamBypass,
            )
        }
        buffer.limit(end)
        val before = buffer.position()
        val accept: () -> Boolean = {
            buffer.position(start)
            buffer.limit(end)
            writeToDelegate(buffer, mediaPtsUs + outputStreamOffsetUs + seamPtsBiasUs, "source")
        }
        seamLog(
            "source write attempt=1 pts=" + mediaPtsUs + " bias=" + seamPtsBiasUs +
                " start=" + start + " end=" + end,
        )
        var accepted = try {
            accept()
        } catch (t: Throwable) {
            try {
                Log.w(
                    "LoopPerf",
                    "seam source write failed pts=" + mediaPtsUs +
                        " start=" + start + " end=" + end +
                        " pos=" + buffer.position() + " limit=" + buffer.limit() +
                        " state=" + seamState +
                        " ex=" + t.javaClass.simpleName + ":" + t.message +
                        " stack=" + t.stackTrace.take(3).joinToString(" <- "),
                    t,
                )
            } catch (_: Throwable) {
            }
            // 切回源的 PTS 从 B+Δ 回到 A+Δ：delegate 可能仍按旧时间轴拒收。
            // 先重新通知 discontinuity，再原位置重试一次；成功则继续，不降级。
            try {
                super.handleDiscontinuity()
            } catch (_: Throwable) {
            }
            lastDelegatePtsUs = Long.MIN_VALUE
            lastDelegateMediaPtsUs = Long.MIN_VALUE
            lastInputPtsUs = Long.MIN_VALUE
            seamLog(
                "source write attempt=2 pts=" + mediaPtsUs + " bias=" + seamPtsBiasUs +
                    " start=" + start + " end=" + end,
            )
            try {
                accept()
            } catch (t2: Throwable) {
                try {
                    Log.w(
                        "LoopPerf",
                        "seam source write failed again pts=" + mediaPtsUs +
                            " start=" + start + " end=" + end,
                        t2,
                    )
                } catch (_: Throwable) {
                }
                seamBypass = true
                seamState = SeamRouteState.NORMAL
                seamLog(
                    "fallback reason=SOURCE_WRITE_FAIL pts=" + mediaPtsUs +
                        " dropFrames=" + ((end - start) / bytesPerFrame),
                )
                // 同一 PTS 再写只会继续触发断言：丢弃本段源输入，下一段 PTS 继续。
                buffer.position(end)
                buffer.limit(restoreLimit)
                return true
            }
        }
        val after = buffer.position()
        if (after > before) {
            lastDelegatePtsUs = mediaPtsUs + outputStreamOffsetUs + seamPtsBiasUs
            lastDelegateMediaPtsUs = mediaPtsUs
            if (!lastWriteBlocked) {
                controller.tapPcm(buffer, before, after - before)
                seamBuffer?.noteOutput(
                    usToFrameFloor(mediaPtsUs),
                    ((after - before) / bytesPerFrame).toLong(),
                )
            }
        }
        if (after < end) {
            val remain = ByteArray(end - after)
            buffer.get(remain)
            pendingSeam = PendingSeam(remain, 0, mediaPtsUs + (after - start) * 1_000_000L / sampleRate, source = true)
            buffer.limit(restoreLimit)
            return false
        }
        buffer.limit(restoreLimit)
        return true
    }

    private fun usToFrameFloor(us: Long): Long {
        val sr = sampleRate.toLong()
        return (us * sr) / 1_000_000L
    }

    override fun play() {
        sinkPlaying = true
        super.play()
    }

    override fun pause() {
        sinkPlaying = false
        super.pause()
    }

    override fun playToEndOfStream() {
        playToEndCalls += 1L
        if (seamRouteActive()) {
            if (seamState == SeamRouteState.WAIT_SOURCE && pendingSeam == null) {
                val seam = seamBuffer
                if (seam != null && seam.seamDeferCount < 2L) {
                    val deferred = seam.deferSeam()
                    if (deferred != null) {
                        seamDeferCount += 1L
                        queueSeam(
                            deferred,
                            frameToUsCeil(seam.windowEndFrame + seam.seamDeferCount * seam.deltaFrames),
                        )
                    }
                }
            }
            pumpSeam()
            return
        }
        if (loopEngaged()) {
            // seek/flush 后还没看到新输入：等待 handleBuffer 决定相位，不能先按 0 进重放。
            if (engine.state == LoopPcmEngine.State.CAPTURING &&
                (engine.isPostFlushPhasePending() ||
                    (engine.isRingPrefilled && !engine.isRingComplete))
            ) {
                return
            }
            // 源端 EOS 兜底：最后一个 buffer 可能恰好停在 B 前一帧，没触发 crossedB。
            if (engine.state == LoopPcmEngine.State.CAPTURING && !engine.onInputEnded()) {
                // ring 不完整 -> 已降级为直通，交还 delegate。
                super.playToEndOfStream()
                return
            }
            // 关键：循环态只泵，不调用 delegate 同名方法（delegate 永不进入 ended）。
            pump()
            return
        }
        super.playToEndOfStream()
    }

    override fun isEnded(): Boolean {
        isEndedCalls += 1L
        if (seamRouteActive()) {
            pumpSeam()
            return false
        }
        if (loopEngaged()) {
            pump()
            return false
        }
        val ended = super.isEnded()
        lastDelegateEnded = ended
        return ended
    }

    override fun getCurrentPositionUs(forceDiscontinuityPosition: Boolean): Long {
        // EOS 兜底：若 renderer 不再调 playToEndOfStream/isEnded，位置查询仍可驱动泵。
        if (!released && !disabled && engine.state == LoopPcmEngine.State.REPLAYING) {
            positionPumpCalls += 1L
            pump()
        }
        val raw = super.getCurrentPositionUs(forceDiscontinuityPosition)
        var result = raw
        if (!released) {
            if (raw != AudioSink.CURRENT_POSITION_NOT_SET) {
                // 优先用 delegate 的原生位置（AudioTrack playhead），只做坐标归一化。
                val media = toMediaPositionUs(raw)
                controller.updatePositionUs(media)
                if (seamPtsBiasUs != 0L) {
                    // 对外仍给“output offset 域”，但去掉 seam bias，保证媒体时间不漂移。
                    val hadOffset = outputStreamOffsetUs > 0L && raw >= outputStreamOffsetUs
                    result = media + if (hadOffset) outputStreamOffsetUs else 0L
                }
            } else if (engine.state == LoopPcmEngine.State.REPLAYING) {
                // delegate 未给出位置时，回落到引擎帧游标。
                val enginePos = engine.currentPositionUs()
                if (enginePos >= 0L) controller.updatePositionUs(enginePos)
            }
        }
        LoopInvariantProbes.onSinkPosition(
            offsetUs = outputStreamOffsetUs,
            lastDelegatePtsUs = lastDelegatePtsUs,
            rawPositionUs = raw,
            returnedPositionUs = result,
        )
        return result
    }

    /**
     * delegate 位置 -> 媒体位置。正常路径下 delegate 位置 = outputOffset + media；
     * 少数内部 reset 情况下可能已经是 media，因此 raw < offset 时不再减。
     */
    private fun toMediaPositionUs(rawUs: Long): Long {
        val offset = outputStreamOffsetUs
        val withoutOffset = if (offset > 0L && rawUs >= offset) rawUs - offset else rawUs
        return writtenPtsToMediaUs(withoutOffset, seamPtsBiasUs)
    }

    /** 纯函数：写 delegate 的 PTS 去掉 seam bias 后回到媒体时间。 */
    internal fun writtenPtsToMediaUs(writtenPtsUs: Long, biasUs: Long): Long =
        writtenPtsUs - biasUs

    override fun handleDiscontinuity() {
        if (!SeamTransitionGuard.enter(
                reason = "handleDiscontinuity",
                targetPtsUs = lastDelegateMediaPtsUs,
                pause = { runCatching { super.pause() } },
                flush = { performDiscontinuity() },
                play = { runCatching { super.play() } },
            )
        ) {
            performDiscontinuity()
        }
    }

    override fun setOutputStreamOffsetUs(offsetUs: Long) {
        outputStreamOffsetUs = offsetUs
        super.setOutputStreamOffsetUs(offsetUs)
    }

    /** RESET 语义:必须同步转发 delegate,并清 delegate PTS 基线;guard 不能吞掉。 */
    private fun performDiscontinuity() {
        // delegate 已被告知时间戳不连续：允许后续重放从更早的位置重新开始。
        lastDelegatePtsUs = Long.MIN_VALUE
        lastDelegateMediaPtsUs = Long.MIN_VALUE
        lastInputPtsUs = Long.MIN_VALUE
        engine.onInputDiscontinuity()
        super.handleDiscontinuity()
    }

    override fun flush() {
        if (!SeamTransitionGuard.enter(
                reason = "flush",
                targetPtsUs = lastDelegateMediaPtsUs,
                pause = { runCatching { super.pause() } },
                flush = { flushInternal() },
                play = { runCatching { super.play() } },
            )
        ) {
            flushInternal()
        }
    }

    private fun flushInternal() {
        flushSeq += 1L
        pendingInput = null
        pendingReplay = null
        pendingSeam = null
        seamQueue.clear()
        // 自己的 S 内 seek 需要保留 bias；其它 seek 一律清掉旧 bias/bypass。
        val preserveBias = seamSeekIssued && seamState == SeamRouteState.SEAM
        if (!preserveBias) {
            seamPtsBiasUs = 0L
            seamBypass = false
            if (seamBuffer != null) seamState = SeamRouteState.NORMAL
        }
        if (!seamSeekIssued) {
            seamBuffer?.cancel()
            seamBuffer = null
            seamState = SeamRouteState.FALLBACK
        }
        seamLog(
            "flush preserveBias=" + preserveBias + " bias=" + seamPtsBiasUs +
                " bypass=" + seamBypass + " state=" + seamState,
        )
        stuckReplayAttempts = 0
        stuckReplaySinceNanos = 0L
        lastDelegatePtsUs = Long.MIN_VALUE
        lastDelegateMediaPtsUs = Long.MIN_VALUE
        lastInputPtsUs = Long.MIN_VALUE
        preallocRetries = 0
        engine.onFlush()
        controller.onSinkFlush()
        super.flush()
    }

    override fun reset() {
        sinkPlaying = false
        pendingInput = null
        pendingReplay = null
        pendingSeam = null
        seamQueue.clear()
        seamPtsBiasUs = 0L
        seamBypass = false
        seamBuffer?.cancel()
        seamBuffer = null
        seamState = SeamRouteState.FALLBACK
        seamSeekIssued = false
        stuckReplayAttempts = 0
        stuckReplaySinceNanos = 0L
        lastDelegatePtsUs = Long.MIN_VALUE
        lastDelegateMediaPtsUs = Long.MIN_VALUE
        lastInputPtsUs = Long.MIN_VALUE
        preallocRetries = 0
        engine.onReset()
        controller.onSinkReset()
        super.reset()
    }

    override fun release() {
        // 幂等:播放器释放后 AudioSinkRegistry 兜底还会再调一次,避免二次释放 delegate。
        if (released) return
        sinkPlaying = false
        released = true
        disabled = true
        pendingInput = null
        pendingReplay = null
        pendingSeam = null
        seamQueue.clear()
        seamBuffer?.cancel()
        seamBuffer = null
        seamState = SeamRouteState.FALLBACK
        seamSeekIssued = false
        seamPtsBiasUs = 0L
        seamBypass = false
        stuckReplayAttempts = 0
        stuckReplaySinceNanos = 0L
        lastDelegatePtsUs = Long.MIN_VALUE
        lastDelegateMediaPtsUs = Long.MIN_VALUE
        lastInputPtsUs = Long.MIN_VALUE
        preallocRetries = 0
        engine.onRelease()
        controller.onSinkRelease()
        super.release()
    }

    /** 单测/诊断用：接缝路由计数。 */
    internal fun seamDebugStats(): String =
        "switch=" + seamSwitchCount +
            " defer=" + seamDeferCount +
            " verifyFail=" + seamVerifyFailCount +
            " gap=" + seamMaxGapFrames +
            " bytes=" + (seamBuffer?.seamBufferBytes ?: 0L) +
            " bDeltaUs=" + (seamBuffer?.let { frameToUsCeil(it.windowEndFrame - it.deltaFrames) } ?: 0L) +
            " bias=" + seamPtsBiasUs +
            " bypass=" + seamBypass

    // ------------------------------------------------------------------ 内部

    private fun loopEngaged(): Boolean {
        if (released || disabled || !configured) return false
        syncWindow()
        return engine.isLoopConfigured()
    }

    private fun syncWindow() {
        val window = controller.window
        if (window != observedWindow) {
            observedWindow = window
            // 旧窗口的 ring/游标已失效，旧 chunk 不能再喂给 delegate。
            pendingReplay = null
            preallocRetries = 0
        }
        engine.setWindow(window)
        refreshSeamRoute(window)
    }

    private fun seamRouteActive(): Boolean =
        controller.seamActiveForWindow &&
            seamBuffer != null &&
            seamState != SeamRouteState.FALLBACK

    private fun seamLog(message: String) {
        if (controller.seamBufferMode != SeamBufferMode.ON ||
            !controller.seamSinkRouteEnabled
        ) {
            return
        }
        try {
            Log.d("LoopPerf", "seam " + message)
        } catch (_: Throwable) {
        }
    }

    private fun refreshSeamRoute(window: com.zjr.hesimusic.loop.LoopWindow?) {
        if (!controller.seamActiveForWindow || window == null || sampleRate <= 0 ||
            bytesPerFrame < 2
        ) {
            seamLog(
                "skip refresh active=" + controller.seamActiveForWindow +
                    " window=" + (window != null) + " sr=" + sampleRate +
                    " bpf=" + bytesPerFrame,
            )
            seamBuffer = null
            pendingSeam = null
            seamQueue.clear()
            seamBypass = false
            seamState = SeamRouteState.FALLBACK
            return
        }
        val existing = seamBuffer
        if (existing != null &&
            existing.windowStartFrame == usToFrameCeil(window.loopStartUs) &&
            existing.windowEndFrame == usToFrameCeil(window.loopEndUs)
        ) {
            return
        }
        val a = usToFrameCeil(window.loopStartUs)
        val b = usToFrameCeil(window.loopEndUs)
        val loop = b - a
        val delta = (controller.seamDeltaUs * sampleRate / 1_000_000L)
            .coerceIn(1L, maxOf(1L, loop / 4L))
        if (loop < delta * 2L) {
            seamBuffer = null
            seamState = SeamRouteState.FALLBACK
            return
        }
        seamQueue.clear()
        seamBypass = false
        val buffer = LoopSeamSpliceBuffer(
            sampleRate = sampleRate,
            bytesPerFrame = bytesPerFrame,
            windowStartFrame = a,
            windowEndFrame = b,
            deltaFrames = delta,
            decodeRange = { s, e -> controller.seamDecodeRange?.invoke(s, e) },
        )
        buffer.beginCapture()
        seamPrepared = buffer.prepareSeamPrefix() && buffer.prepareSeamSuffix()
        seamLog(
            "refresh a=" + a + " b=" + b + " d=" + delta +
                " prefix=" + buffer.isPrefixReady + " suffix=" + buffer.isSuffixReady +
                " prepared=" + seamPrepared,
        )
        seamBuffer = buffer
        pendingSeam = null
        seamSeekIssued = false
        seamBypass = false
        seamPtsBiasUs = 0L
        seamState = SeamRouteState.NORMAL
        seamSwitchCount = 0L
        seamDeferCount = 0L
        seamVerifyFailCount = 0L
        seamMaxGapFrames = 0L
        seamDiscontinuityCount = 0L
    }

    private fun usToFrameCeil(us: Long): Long {
        val sr = sampleRate.toLong()
        return (us * sr + 999_999L) / 1_000_000L
    }

    private fun frameToUsCeil(frame: Long): Long {
        val sr = sampleRate.toLong()
        return (frame * 1_000_000L + sr - 1L) / sr
    }

    private fun continuePendingInput(buffer: ByteBuffer): Boolean {
        val p = pendingInput ?: return false
        if (p.buffer !== buffer) return false

        val consumedFrames = (
            (buffer.position() - p.forwardStartOffset).coerceAtLeast(0) / bytesPerFrame
            ).toLong()
        val mediaPtsUs = p.baseMediaPtsUs + consumedFrames * 1_000_000L / sampleRate
        buffer.limit(p.forwardEndOffset)

        val before = buffer.position()
        val accepted = super.handleBuffer(
            buffer,
            mediaPtsUs + outputStreamOffsetUs,
            1,
        )
        val after = buffer.position()
        if (after > before) {
            lastDelegatePtsUs = mediaPtsUs + outputStreamOffsetUs
            controller.tapPcm(buffer, before, after - before)
        }

        if (after >= p.forwardEndOffset) {
            pendingInput = null
            engine.onInputDrained(p.plan)
            if (p.plan.enterReplayWhenDrained) {
                pump()
            }
            return true
        }
        return false
    }

    /**
     * renderer 的 ~100Hz 轮询驱动的泵：把 ring 经 delegate 继续喂回去。
     *
     * @return 本次实际写进 delegate 的帧数。0 表示 delegate 满/不可写。
     */
    private fun pump(): Long {
        val before = engine.totalReplayFrames
        pumpCalls += 1L
        pumpBody()
        val written = engine.totalReplayFrames - before
        lastPumpWrote = written
        pumpWriteFrames += written
        maybeLogPerf()
        return written
    }

    private fun pumpBody() {
        if (released || disabled) return
        if (engine.state != LoopPcmEngine.State.REPLAYING) {
            dropPendingReplaySafely()
            return
        }
        // 00032 残留：预填线程（seedRingRange）可以在音频线程还**持有**一段源输入
        // （pendingInput，delegate 没吃完）时把引擎切到 REPLAYING。此时若 pump 把重放
        // chunk 写进 delegate，DefaultAudioSink 会因 inputBuffer 不是同一个而抛
        // IllegalArgumentException（真机 writeFail=1）。源输入必须先在
        // continuePendingInput 里吃完，之后才允许写重放。
        if (pendingInput != null || pendingSeam != null) return
        var guard = 0
        while (guard++ < MAX_CHUNKS_PER_PUMP) {
            if (engine.state != LoopPcmEngine.State.REPLAYING) {
                dropPendingReplaySafely()
                return
            }
            val pending = pendingReplay
            if (pending != null) {
                if (!writePendingReplay(pending)) return
                pendingReplay = null
                continue
            }

            val chunk = engine.pumpChunk(replayChunkBytes()) ?: break
            val bb = ByteBuffer.allocateDirect(chunk.byteLength).order(ByteOrder.LITTLE_ENDIAN)
            engine.copyChunk(chunk, bb)
            bb.flip()
            pendingReplay = PendingReplay(chunk, bb, chunk.ptsUs)
        }
    }

    /**
     * 放弃重放前，让 delegate 释放它可能仍持有的输入 ByteBuffer。
     *
     * DefaultAudioSink 的契约：上次 handleBuffer 没吃完的实例必须继续传同一个，直到吃完；
     * 否则 Assertions.checkArgument(inputBuffer == buffer) 直接抛 IllegalArgumentException
     * （真机表现为 ExoPlaybackException / ERROR_CODE_FAILED_RUNTIME_CHECK，00032）。
     * 唯一能合法「换 buffer」的入口就是 delegate.flush()：它清掉 inputBuffer 并重置
     * startMediaTimeUs。flush 后要把播放意图还回去（sinkPlaying），否则直通数据只进不出。
     */
    private fun releaseDelegateForReplayRecovery() {
        pendingInput = null
        lastDelegatePtsUs = Long.MIN_VALUE
        lastDelegateMediaPtsUs = Long.MIN_VALUE
        lastInputPtsUs = Long.MIN_VALUE
        try {
            super.flush()
        } catch (_: Throwable) {
        }
        if (sinkPlaying) {
            try {
                super.play()
            } catch (_: Throwable) {
            }
        }
    }

    /** 丢弃 pendingReplay 前先安全释放 delegate 持有权；没有 pending 时是 no-op。 */
    private fun dropPendingReplaySafely() {
        if (pendingReplay == null) return
        pendingReplay = null
        releaseDelegateForReplayRecovery()
    }

    /** 丢弃未喂完的源输入前先让 delegate 释放它；没有 pending 时是 no-op。 */
    private fun dropPendingInputSafely() {
        if (pendingInput == null) return
        pendingInput = null
        releaseDelegateForReplayRecovery()
    }

    /** @return true = 这个 chunk 已全部喂给 delegate。 */
    private fun writePendingReplay(pending: PendingReplay): Boolean {
        val bb = pending.buffer
        val before = bb.position()
        val delegatePtsUs = pending.ptsUs + outputStreamOffsetUs
        val oneFrameUs = 1_000_000L / sampleRate.coerceAtLeast(1)
        if (lastDelegatePtsUs != Long.MIN_VALUE &&
            delegatePtsUs < lastDelegatePtsUs - oneFrameUs
        ) {
            try {
                Log.w(
                    "LoopPerf",
                    "replay timestamp backward pts=" + delegatePtsUs +
                        " last=" + lastDelegatePtsUs +
                        " " + engine.debugStateString(),
                )
            } catch (_: Throwable) {
            }
            engine.onReplayTimestampBackward()
            dropPendingReplaySafely()
            return false
        }
        try {
            // pending.ptsUs 是引擎媒体时间；delegate 必须看到同一 offset 域。
            writeToDelegate(bb, delegatePtsUs, "replay")
        } catch (t: Throwable) {
            try {
                Log.w("LoopPerf", "replay write failed pts=" + delegatePtsUs + " " + engine.debugStateString(), t)
            } catch (_: Throwable) {
            }
            engine.onReplayFailure()
            // 写异常时 delegate 也可能仍持有这个 ByteBuffer：先 flush 释放再直通。
            dropPendingReplaySafely()
            // 不把重放写异常抛给 renderer：退出重放后让下一段源输入继续，
            // 避免一次坏 PTS 把整个音频 renderer 打死。
            return false
        }
        val consumed = bb.position() - before
        if (consumed > 0) {
            lastDelegatePtsUs = delegatePtsUs
            stuckReplayAttempts = 0
            stuckReplaySinceNanos = 0L
            if (!lastWriteBlocked) {
                controller.tapPcm(bb, before, consumed)
            }
            // 逐次上报已消费字节，让引擎位置/接缝打点与 delegate 实际进度一致。
            engine.onReplayChunkConsumed(consumed)
        }
        if (bb.hasRemaining()) {
            if (consumed <= 0) {
                val now = System.nanoTime()
                if (stuckReplaySinceNanos == 0L) stuckReplaySinceNanos = now
                stuckReplayAttempts += 1
                if (stuckReplayAttempts >= maxStuckReplayWrites ||
                    now - stuckReplaySinceNanos >= stuckReplayTimeoutNanos
                ) {
                    try {
                        Log.w(
                            "LoopPerf",
                            "replay stalled recovery attempts=" + stuckReplayAttempts +
                                " stalledMs=" + ((now - stuckReplaySinceNanos) / 1_000_000L) +
                                " ptsUs=" + pending.ptsUs +
                                " remaining=" + bb.remaining() +
                                " sinkPlaying=" + sinkPlaying +
                                " delegatePending=" + runCatching { super.hasPendingData() }.getOrNull() +
                                " " + engine.debugStateString(),
                        )
                    } catch (_: Throwable) {
                    }
                    // 1) 引擎退出重放并请求降级 seek（主机会回到本轮起点重新捕获）；
                    // 2) delegate 可能仍持有这个只喂了一部分的 ByteBuffer，必须先 flush 释放，
                    //    否则下一段源输入会撞 DefaultAudioSink 的 inputBuffer 断言（真机 00032 崩溃）。
                    engine.onReplayStuck()
                    releaseDelegateForReplayRecovery()
                    pendingReplay = null
                    stuckReplayAttempts = 0
                    stuckReplaySinceNanos = 0L
                    return false
                }
            } else {
                stuckReplayAttempts = 0
                stuckReplaySinceNanos = 0L
            }
            val frames = consumed / bytesPerFrame
            if (frames > 0) {
                pending.ptsUs += frames.toLong() * 1_000_000L / sampleRate
            }
            return false
        }
        stuckReplayAttempts = 0
        stuckReplaySinceNanos = 0L
        return true
    }

    /** 1Hz 低频诊断：确认 EOS 后 renderer 是否还在调 playToEndOfStream/isEnded。 */
    private fun logInputState(tag: String, mediaPts: Long, before: LoopPcmEngine.State) {
        if (before == engine.state) return
        try {
            Log.d(
                "LoopPerf",
                "input " + tag + " mediaPts=" + mediaPts +
                    " state " + before + "->" + engine.state +
                    " " + engine.debugStateString(),
            )
        } catch (_: Throwable) {
        }
    }

    private fun maybeLogPerf() {
        val now = System.nanoTime()
        if (now - lastPerfLogNanos < PERF_LOG_INTERVAL_NANOS) return
        lastPerfLogNanos = now
        val message = "state=" + engine.state +
            " pumpWrites=" + pumpWriteFrames +
            " pumpCalls=" + pumpCalls +
            " lastPump=" + lastPumpWrote +
            " pendingReplay=" + (pendingReplay != null) +
            " pendingInput=" + (pendingInput != null) +
            " playToEnd=" + playToEndCalls +
            " isEndedCalls=" + isEndedCalls +
            " lastDelegateEnded=" + lastDelegateEnded +
            " posPumps=" + positionPumpCalls +
            " stallCount=" + engine.stallCount +
            " covered=" + engine.coveredFrames +
            " cursor=" + engine.currentCursorFrames() +
            " pendingInputBytes=" + (pendingInput?.buffer?.remaining() ?: 0) +
            " pendingReplayBytes=" + (pendingReplay?.buffer?.remaining() ?: 0) +
            " selfHeal=" + engine.replaySelfHealCount +
            " replayReject=" + engine.replayRejectCount +
            " writeFail=" + engine.replayFailureCount +
            " seamSwitch=" + seamSwitchCount +
            " seamDefer=" + seamDeferCount +
            " seamVerifyFail=" + seamVerifyFailCount +
            " seamDiscontinuity=" + seamDiscontinuityCount +
            " seamGap=" + seamMaxGapFrames +
            " seamBytes=" + (seamBuffer?.seamBufferBytes ?: 0L) +
            " seamBiasUs=" + seamPtsBiasUs +
            " seamBDeltaUs=" + (seamBuffer?.let { frameToUsCeil(it.windowEndFrame - it.deltaFrames) } ?: 0L) +
            " seamBypass=" + seamBypass
        try {
            Log.d("LoopPerf", message)
        } catch (t: Throwable) {
            // JVM 单测的 android.jar 是 stub；生产环境不会走到这里。
        }
    }

    private fun replayChunkBytes(): Int {
        val chunkMs = LoopPcmEngine.REPLAY_CHUNK_MS.coerceAtLeast(1)
        val frames = maxOf(1, sampleRate / (1000 / chunkMs))
        return maxOf(bytesPerFrame, frames * bytesPerFrame)
    }

    private fun bytesPerFrameOf(format: Format): Int {
        val bitsPerSample = when (format.pcmEncoding) {
            C.ENCODING_PCM_8BIT -> 8
            C.ENCODING_PCM_16BIT -> 16
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 24
            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 32
            else -> 16
        }
        val channels = if (format.channelCount > 0) format.channelCount else 2
        return maxOf(1, bitsPerSample / 8 * channels)
    }

    private companion object {
        const val MAX_CHUNKS_PER_PUMP = 128

        /** 预分配背压上限：约 2s（renderer ~100Hz 轮询）。 */
        const val MAX_PREALLOC_RETRIES = 200

        /** 输入 PTS 跳变超过 0.5s 视为 seek/discontinuity。 */
        const val INPUT_PTS_JUMP_US: Long = 500_000L

        /**
         * pendingReplay 零消费的兜底调用次数上限（防御性，正常由墙钟触顶）。
         *
         * 00032 真机：旧值 20 在 ~200Hz 泵下只要几十~100ms 就触发，等于把正常背压当卡死。
         */
        const val MAX_STUCK_REPLAY_WRITES: Int = 1_500

        /**
         * pendingReplay 零消费持续多久判定为真卡死（按墙钟）。
         *
         * 250ms：远大于一次 10ms 块在 AudioTrack（320ms 缓冲）里腾出空间的正常背压，
         * 又足够短，用户最多听 250ms 空隙就能进入「flush delegate -> 直通 + 降级 seek」恢复。
         * 旧实现是「20 次调用 OR 200ms」：~200Hz 泵下 20 次只要 ~40ms，正常背压也会被误判。
         */
        const val STUCK_REPLAY_TIMEOUT_NANOS: Long = 250_000_000L

        /** LoopPerf 诊断日志间隔。 */
        const val PERF_LOG_INTERVAL_NANOS = 1_000_000_000L
    }
}
