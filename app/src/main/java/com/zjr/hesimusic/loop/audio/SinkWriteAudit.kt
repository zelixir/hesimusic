package com.zjr.hesimusic.loop.audio

import android.util.Log
import com.zjr.hesimusic.service.AudioOutputGate
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong

/**
 * issue 00035 P0:delegate 写入的统一审计。
 *
 * 以前只有"主 handleBuffer"做计数/重复检测,重放泵与 seam 直写 delegate 的路径绕过了,
 * 造成"主路 fps 恒 0 / PCM 看不到重复"的构造性盲区。现在所有写 delegate 的入口都走
 * [onWrite]:闸门断言 + DuplicateWriteDetector;计数由 sink 的 writeToDelegate 负责。
 */
object SinkWriteAudit {

    private val gateViolations = AtomicLong(0L)
    private val blocked = AtomicLong(0L)

    @Volatile
    private var lastGateSink: String? = null
    @Volatile
    private var lastGateExpected: String? = null
    @Volatile
    private var lastGateActual: String? = null
    @Volatile
    private var lastGateSource: String? = null
    @Volatile
    private var lastGateAtMs: Long = 0L

    /**
     * 声音真正写进 delegate 前调用:断言当前闸门属主 = 本 sink 的属主。
     *
     * @return true = 允许写;false = 属主不符,**调用方必须丢弃本 buffer**并让 sink 侧 pause。
     */
    fun onWrite(
        sink: String,
        expected: AudioOutputGate.Owner?,
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        sampleRate: Int,
        channels: Int,
        bytesPerFrame: Int,
        source: String,
    ): Boolean {
        if (expected != null) {
            val actual = AudioOutputGate.owner
            if (actual != expected) {
                gateViolations.incrementAndGet()
                blocked.incrementAndGet()
                lastGateSink = sink
                lastGateExpected = expected.name
                lastGateActual = actual?.name ?: "null"
                lastGateSource = source
                lastGateAtMs = System.currentTimeMillis()
                runCatching {
                    Log.w(
                        "LoopInvariant",
                        "gate-blocked sink=" + sink + " expected=" + expected.name +
                            " actual=" + lastGateActual + " source=" + source +
                            " pos=" + (presentationTimeUs / 1000L) + "ms",
                    )
                }
                return false
            }
        }
        return true
    }

    /**
     * delegate **实际消费后**再记录重复指纹(只统计真正写出去的区间)。
     * 之前是在 super.handleBuffer 之前按整块 buffer 记录,部分消费时会把"未消费的剩余"
     * 也算成写入,造成同一段被记录两次的假 dup。
     */
    fun onConsumed(
        sink: String,
        buffer: ByteBuffer,
        startOffset: Int,
        consumedBytes: Int,
        presentationTimeUs: Long,
        sampleRate: Int,
        channels: Int,
        bytesPerFrame: Int,
        source: String,
    ) {
        if (consumedBytes <= 0) return
        DuplicateWriteDetector.onBuffer(
            sink = sink,
            buffer = buffer,
            presentationTimeUs = presentationTimeUs,
            sampleRate = sampleRate,
            channels = channels,
            bytesPerFrame = bytesPerFrame,
            source = source,
            startOffset = startOffset,
            length = consumedBytes,
        )
        ProbeLedgerHook.onConsumed?.invoke(
            sink, buffer, startOffset, consumedBytes, presentationTimeUs,
            sampleRate, channels, bytesPerFrame,
        )
    }

    fun snapshot(): Map<String, Any?> = linkedMapOf(
        "gateViolations" to gateViolations.get(),
        "blocked" to blocked.get(),
        "lastGateSink" to lastGateSink,
        "lastGateExpected" to lastGateExpected,
        "lastGateActual" to lastGateActual,
        "lastGateSource" to lastGateSource,
        "lastGateAtMs" to lastGateAtMs,
    )

    fun resetForTest() {
        gateViolations.set(0L)
        blocked.set(0L)
        lastGateSink = null
        lastGateExpected = null
        lastGateActual = null
        lastGateSource = null
        lastGateAtMs = 0L
    }
}
