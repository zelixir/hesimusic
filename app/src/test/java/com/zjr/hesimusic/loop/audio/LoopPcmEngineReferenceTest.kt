package com.zjr.hesimusic.loop.audio

import com.zjr.hesimusic.loop.LoopWindow
import com.zjr.hesimusic.loop.audio.RealAudioReference.Wav
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * P0 契约：**M3′ replay/seam 逐样本一致**（引擎层）。
 *
 * 被测：LoopPcmEngine（纯 JVM 状态机：PASS_THROUGH → CAPTURING → REPLAYING）。
 * 参照：真实 WAV PCM。窗口 A/B 落在 8000Hz 帧边界（A=2000 帧=250ms，B=6000 帧=750ms），
 * 环内容必须逐字节等于 WAV 的 [A,B) 区间，三轮重放必须与一次性解码的对应区间完全相同。
 *
 * 额外不变量：
 * - seam 逐轮 PTS 严格单调且增量 == 输出帧数（零漂移），轮次/环内偏移由帧数反算；
 * - 重放 chunk 被逐帧消费时不得重复/丢样本；
 * - 覆盖不完整时**停止输出并请求降级**，绝不以静音/未覆盖样本补足；
 * - ring 超限降级时输入整段直通（不静默丢样本）。
 */
class LoopPcmEngineReferenceTest {

    private val wav: Wav = RealAudioReference.load()
    private val sampleRate = 8000
    private val bpf = wav.channels * 2

    private val aFrame = 2000L
    private val bFrame = 6000L
    private val loopFrames = bFrame - aFrame
    private val aUs = aFrame * 1_000_000L / sampleRate
    private val bUs = bFrame * 1_000_000L / sampleRate
    private val loopUs = loopFrames * 1_000_000L / sampleRate

    private fun newEngine(): LoopPcmEngine {
        val engine = LoopPcmEngine()
        engine.configure(
            LoopPcmEngine.Format(
                sampleRate = sampleRate,
                channelCount = wav.channels,
                bytesPerFrame = bpf,
                pcmIsFloat = false,
            ),
        )
        engine.setWindow(LoopWindow(songId = 1L, loopStartUs = aUs, loopEndUs = bUs))
        return engine
    }

    private fun bufferAt(startFrame: Long, frames: Int): ByteBuffer =
        ByteBuffer.wrap(wav.bytes(startFrame, frames)).order(ByteOrder.LITTLE_ENDIAN)

    private fun framePts(frame: Long): Long = frame * 1_000_000L / sampleRate

    private fun chunkBytes(engine: LoopPcmEngine, chunk: LoopPcmEngine.ReplayChunk): ByteArray {
        val dst = ByteBuffer.allocate(chunk.byteLength).order(ByteOrder.LITTLE_ENDIAN)
        engine.copyChunk(chunk, dst)
        dst.flip()
        val out = ByteArray(dst.remaining())
        dst.get(out)
        return out
    }

    /**
     * 把真实 WAV 从前奏喂进引擎：从帧 0 到越过 B（帧 6000），每段 [step] 帧，
     * 模拟 delegate 完整消费（onInputDrained）。
     */
    private fun feedPrelude(engine: LoopPcmEngine, step: Int = 257): Int {
        var start = 0L
        var guard = 0
        while (start < bFrame) {
            val frames = minOf(step.toLong(), bFrame + step - start).toInt()
            val safe = minOf(frames, (wav.frames - start).toInt())
            val plan = engine.onBuffer(framePts(start), safe, bufferAt(start, safe))
            assertFalse("前奏阶段不得丢弃源音频: " + plan, plan.discard)
            val expectedForward = (minOf(start + safe, bFrame) - start).toInt()
            assertEquals(
                "前奏转发必须与到 B 为止的真实输入帧数一致(start=" + start + ")",
                expectedForward,
                plan.forwardFrames,
            )
            engine.onInputDrained(plan)
            start += safe
            guard++
            assertTrue("feed 未前进", guard < 100)
        }
        return guard
    }

    // ---------------------------------------------------------------- 三轮逐样本

    @Test
    fun threeLapsAreSampleExactAgainstOneShotDecode() {
        val engine = newEngine()
        val seamSeen = ArrayList<Triple<Long, Long, Long>>()
        engine.onSeam = { iter, outFrames, pts -> seamSeen += Triple(iter, outFrames, pts) }
        feedPrelude(engine)
        assertEquals("越过 B 且 ring 完整必须进入重放", LoopPcmEngine.State.REPLAYING, engine.state)
        assertTrue("ring 必须完整", engine.isRingComplete)

        val expectedLap = wav.bytes(aFrame, loopFrames.toInt())
        val all = ByteArrayOutputStream()
        var total = 0L
        var lastPts = Long.MIN_VALUE
        val chunkFrames = 777
        while (total < 3L * loopFrames) {
            val chunk = engine.pumpChunk(chunkFrames * bpf)
            assertNotNull("累计不足 3L 时必须持续产生 chunk (total=" + total + ")", chunk)
            chunk!!
            assertEquals(
                "chunk 起帧号必须由已输出帧数反算",
                total % loopFrames,
                chunk.frameOffsetInRound,
            )
            assertEquals("chunk 轮次必须由已输出帧数反算", total / loopFrames + 1L, chunk.round)
            assertEquals(
                "chunk PTS 必须 = B + (k-1)L + 环内偏移（零漂移）",
                bUs + total * 1_000_000L / sampleRate,
                chunk.ptsUs,
            )
            assertTrue("重放 PTS 必须严格单调", chunk.ptsUs > lastPts)
            lastPts = chunk.ptsUs

            val bytes = chunkBytes(engine, chunk)
            val startOffset = (total % loopFrames).toInt() * bpf
            val expected = ByteArray(chunk.byteLength)
            System.arraycopy(expectedLap, startOffset, expected, 0, chunk.byteLength)
            RealAudioReference.assertBytesIdentical(
                expected,
                bytes,
                "replay chunk at totalFrames=" + total,
                bpf,
            )
            all.write(bytes)

            // 逐帧消费：每消费 1 帧都不得提前放行下一 chunk。
            var consumed = 0
            while (consumed < chunk.byteLength) {
                engine.onReplayChunkConsumed(bpf)
                consumed += bpf
                if (consumed < chunk.byteLength) {
                    assertNull(
                        "chunk 未完全消费时不得产生下一个 chunk",
                        engine.pumpChunk(chunkFrames * bpf),
                    )
                }
            }
            total += chunk.frames.toLong()
        }

        assertEquals("必须输出严格 3L 帧", 3L * loopFrames, total)
        assertEquals("seamCount 必须等于回绕次数", 3L, engine.seamCount)
        assertEquals("totalReplayFrames 必须等于输出帧数", 3L * loopFrames, engine.totalReplayFrames)
        val out = all.toByteArray()
        for (lap in 0 until 3) {
            RealAudioReference.assertBytesIdentical(
                expectedLap,
                out.copyOfRange(lap * expectedLap.size, (lap + 1) * expectedLap.size),
                "lap " + (lap + 1),
                bpf,
            )
        }
        assertEquals(
            "seam 回调：进入重放(0) + 每轮折返 k*L",
            listOf(0L, 4000L, 8000L, 12000L),
            seamSeen.map { it.second },
        )
    }

    // ---------------------------------------------------------------- flush 后按输入相位续播

    @Test
    fun flushThenSeekIntoInteriorResumesAtExactReferencePhase() {
        val engine = newEngine()
        feedPrelude(engine)
        // 先播半圈，再模拟 seek 触发的 flush。
        var consumed = 0L
        while (consumed < loopFrames / 2) {
            val chunk = engine.pumpChunk(400 * bpf)!!
            engine.onReplayChunkConsumed(chunk.byteLength)
            consumed += chunk.frames
        }
        engine.onFlush()
        assertEquals("flush 后回到捕获", LoopPcmEngine.State.CAPTURING, engine.state)
        assertTrue("flush 保留 ring", engine.isRingComplete)

        // seek 到区间内部：帧 4500（PTS 562500µs）。flush 后首段输入直接决定重放相位。
        val seekFrame = 4500L
        val plan = engine.onBuffer(framePts(seekFrame), 100, bufferAt(seekFrame, 100))
        assertTrue("区间内部输入应丢弃源输入（改由 ring 输出）", plan.discard)
        assertEquals(0, plan.forwardLength)
        assertEquals(LoopPcmEngine.State.REPLAYING, engine.state)

        val chunk = engine.pumpChunk(1000 * bpf)!!
        assertEquals(
            "seek 后的首个重放 PTS 必须等于输入 PTS（round 0 相位）",
            framePts(seekFrame),
            chunk.ptsUs,
        )
        RealAudioReference.assertBytesIdentical(
            wav.bytes(seekFrame, 1000),
            chunkBytes(engine, chunk),
            "post-flush interior replay",
            bpf,
        )
        engine.onRelease()
    }

    // ---------------------------------------------------------------- 覆盖不足不静音

    @Test
    fun incompleteCoverageStopsAndAsksForDegradeInsteadOfEmittingSilence() {
        val engine = newEngine()
        val degradeTargets = ArrayList<Long>()
        engine.onDegrade = { target -> degradeTargets += target }

        // 只预填 ring 前缀 [0,2000) 帧 = WAV 帧 [2000,4000)。
        val prefix = engine.seedRingRange(
            window = LoopWindow(1L, aUs, bUs),
            startFrame = 0L,
            pcm16 = wav.bytes(aFrame, 2000),
            sampleRate = sampleRate,
            channels = wav.channels,
        )
        assertEquals(LoopPcmEngine.SeedStatus.INSTALLED, prefix.status)
        assertFalse("前缀预填不应把 ring 标记完整", engine.isRingComplete)

        // 源输入从帧 2000 起到越过 B；跨 B 的 buffer 起点 < B => 进入重放 cursor=0。
        var start = 2000L
        while (start < bFrame) {
            val frames = minOf(500L, bFrame + 500L - start).toInt()
            val safe = minOf(frames, (wav.frames - start).toInt())
            val plan = engine.onBuffer(framePts(start), safe, bufferAt(start, safe))
            engine.onInputDrained(plan)
            start += safe
        }
        assertEquals("有前缀且跨 B 应进入重放", LoopPcmEngine.State.REPLAYING, engine.state)

        val out = ByteArrayOutputStream()
        var total = 0L
        while (total < 2000L) {
            val chunk = engine.pumpChunk(333 * bpf)
            assertNotNull("已覆盖的前缀必须可播 (total=" + total + ")", chunk)
            chunk!!
            out.write(chunkBytes(engine, chunk))
            engine.onReplayChunkConsumed(chunk.byteLength)
            total += chunk.frames.toLong()
        }
        assertEquals("只能输出已覆盖的 2000 帧", 2000L, total)
        RealAudioReference.assertBytesIdentical(
            wav.bytes(aFrame, 2000),
            out.toByteArray(),
            "partial coverage replay",
            bpf,
        )

        // 覆盖耗尽：必须停止输出并请求一次降级，而不是补静音。
        assertNull("覆盖耗尽后不得继续输出", engine.pumpChunk(333 * bpf))
        assertEquals("必须请求一次降级", 1L, engine.degradeCount)
        assertEquals(
            "降级目标必须是当前播放相位 A+cursor(A=250000us + 2000 帧=250000us)",
            listOf(500_000L),
            degradeTargets,
        )
        assertEquals("未覆盖区间不得产生任何输出字节", (2000 * bpf).toLong(), out.size().toLong())

        // 追加剩余分片后 ring 完整；模拟主机按降级目标 seek 到 500000us 并 flush 后继续。
        val rest = engine.seedRingRange(
            window = LoopWindow(1L, aUs, bUs),
            startFrame = 2000L,
            pcm16 = wav.bytes(4000L, 2000),
            sampleRate = sampleRate,
            channels = wav.channels,
        )
        assertEquals(LoopPcmEngine.SeedStatus.INSTALLED, rest.status)
        assertTrue("追加后 ring 必须完整", engine.isRingComplete)
        engine.onFlush()
        val resume = engine.onBuffer(framePts(4000L), 500, bufferAt(4000L, 500))
        assertTrue("降级 seek 落点输入应丢弃并直接重放", resume.discard)
        assertEquals(LoopPcmEngine.State.REPLAYING, engine.state)
        val chunk = engine.pumpChunk(1000 * bpf)!!
        assertEquals("续播首个 PTS 必须等于降级 seek 目标", 500_000L, chunk.ptsUs)
        RealAudioReference.assertBytesIdentical(
            wav.bytes(4000L, 1000),
            chunkBytes(engine, chunk),
            "replay after coverage resumes",
            bpf,
        )
        engine.onRelease()
    }

    // ---------------------------------------------------------------- 降级不丢样本

    @Test
    fun oversizeWindowDegradesToFullPassThroughWithoutDroppingSamples() {
        val engine = LoopPcmEngine()
        engine.configure(
            LoopPcmEngine.Format(sampleRate = sampleRate, channelCount = wav.channels, bytesPerFrame = bpf, pcmIsFloat = false),
        )
        // 301s > 300s 上限：planRing 必须拒绝并降级为直通。
        engine.setWindow(LoopWindow(1L, 0L, 301_000_000L))
        val data = wav.bytes(0L, 2000)
        val plan = engine.onBuffer(0L, 2000, ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN))
        assertEquals("降级后必须直通", LoopPcmEngine.State.PASS_THROUGH, engine.state)
        assertFalse("直通不得丢弃输入", plan.discard)
        assertEquals("直通必须转发全部输入字节", data.size, plan.forwardLength)
        assertEquals("直通必须转发全部输入帧", 2000, plan.forwardFrames)
        assertNull("直通不应产生重放 chunk", engine.pumpChunk(1024))
        assertEquals("超限窗口必须记账一次降级", 1L, engine.degradeCount)
        engine.onRelease()
    }
}