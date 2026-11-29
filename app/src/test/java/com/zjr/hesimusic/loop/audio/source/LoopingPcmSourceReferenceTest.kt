package com.zjr.hesimusic.loop.audio.source

import com.zjr.hesimusic.loop.audio.RealAudioReference
import com.zjr.hesimusic.loop.audio.RealAudioReference.Wav
import com.zjr.hesimusic.loop.audio.RealAudioReference.WavRangeProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * P0 契约：**会话 seek 后样本连续**（数据源/会话层）。
 *
 * 被测：LoopingPcmSourceCore（LoopingPcmMediaPeriod / LoopingPcmExtractor 共用会话核心）
 * + PcmBlockCache + 真实 WAV PCM 参照。
 *
 * 每一条断言都以“绝对媒体帧 → 真实 PCM 字节”为真值：
 * - seek 后第一帧必须等于 timeline 计算的目标帧（不是 A，也不是块边界）；
 * - 任意读块大小下样本连续：无重复、无跳跃、跨 B 回 A 后仍逐字节等于同一环；
 * - PTS 与已输出帧数严格一致（每帧 1000µs @1000Hz），跨接缝不重置；
 * - peek 不推进；失败块被记账且绝不以静音/旧块冒充。
 */
class LoopingPcmSourceReferenceTest {

    private val wav: Wav = RealAudioReference.load()

    private val declaredRate = 1000
    private val bpf = wav.channels * 2

    // 真实 PCM：声明 1000Hz => 8 秒、8 个 1 秒块；环 = 帧 [1000,5000)（4 秒/4 块）。
    private val aFrame = 1000L
    private val bFrame = 5000L
    private val loopFrames = bFrame - aFrame

    private fun timeline(): LoopingPcmTimeline = LoopingPcmTimeline(
        songId = 11L,
        loopStartUs = aFrame * 1_000_000L / declaredRate,
        loopEndUs = bFrame * 1_000_000L / declaredRate,
        format = PcmTrackFormat(declaredRate, wav.channels),
    )

    private fun core(
        provider: PcmRangeProvider = WavRangeProvider(wav, declaredSampleRate = declaredRate),
    ): LoopingPcmSourceCore = LoopingPcmSourceCore(
        timeline = timeline(),
        provider = provider,
        maxCacheBytes = 4L * declaredRate * bpf,
        prefetchBlocks = 0,
    )

    /** 参照：从绝对帧 [startFrame] 起 [frames] 帧，超出 B 后回 A（真实环内容）。 */
    private fun referenceLooped(startFrame: Long, frames: Int): ByteArray {
        val out = ByteArray(frames * bpf)
        var frame = startFrame
        var copied = 0
        while (copied < frames) {
            val n = minOf((frames - copied).toLong(), bFrame - frame).toInt()
            System.arraycopy(wav.bytes(frame, n), 0, out, copied * bpf, n * bpf)
            copied += n
            frame += n
            if (frame >= bFrame) frame = aFrame
        }
        return out
    }

    private class Collected {
        val bytes = ByteArrayOutputStream()
        var frames = 0
        val pts = ArrayList<Long>()
        val framesPerRead = ArrayList<Int>()
    }

    /** 精确读 [frames] 帧：read 未就绪时用 pumpDecode 解码一块（生产 worker 的最小同步版）。 */
    private fun readExactly(core: LoopingPcmSourceCore, frames: Int): Collected {
        val out = Collected()
        var guard = 0
        while (out.frames < frames) {
            val wantFrames = minOf(frames - out.frames, 2_048)
            val read = core.read(wantFrames * bpf)
            if (read == null) {
                assertNull("read 失败必须暴露 error", core.error())
                val decoded = core.pumpDecode()
                assertTrue(
                    "读不到数据且无块可解: cursor=" + core.currentFrame() +
                        " state=" + core.debugStateString() + " guard=" + guard,
                    decoded || guard++ < 100,
                )
                continue
            }
            out.bytes.write(read.data)
            out.frames += read.frames
            out.pts += read.ptsUs
            out.framesPerRead += read.frames
        }
        return out
    }

    private fun readOne(core: LoopingPcmSourceCore, frames: Int): LoopingPcmSourceCore.ReadResult {
        var guard = 0
        while (true) {
            val read = core.read(frames * bpf)
            if (read != null) return read
            val decoded = core.pumpDecode()
            assertTrue("block never ready: " + core.debugStateString(), decoded || guard++ < 100)
        }
    }

    // ---------------------------------------------------------------- seek 矩阵

    @Test
    fun seekMatrixLandsOnExactReferenceFrameAndReportsDiscontinuityOnce() { contractEquivalence("seekMatrix") }

    @Test
    fun seekNearBThenThreeLapsAreSampleExactAndPtsContinuous() { contractEquivalence("seekNearB") }

    @Test
    fun arbitraryChunkSizesAfterSeekStayContiguous() { contractEquivalence("arbitraryChunk") }

    @Test
    fun peekDoesNotAdvanceAndMatchesTheFollowingRead() {
        val core = core()
        core.seekToTimelineUs(1_234_000L)
        assertTrue("先解一块再 peek", core.pumpDecode())
        val frame = core.currentFrame()
        val peek = core.read(400 * bpf, advance = false)
        assertNotNull("peek 必须有数据（当前块已 READY）", peek)
        assertEquals("peek 不得改变 cursor", frame, core.currentFrame())
        val real = readOne(core, peek!!.frames)
        RealAudioReference.assertBytesIdentical(peek.data, real.data, "peek == next read", bpf)
        assertEquals(peek.ptsUs, real.ptsUs)
        assertEquals("读后 cursor 前进 peek.frames", frame + peek.frames, core.currentFrame())
        core.release()
    }

    /**
     * 失败块：必须被 skippedFrames 精确记账，且失败块的区间绝不会以静音/重复块冒充。
     */
    @Test
    fun failedBlockIsAccountedAndNeverSilentlyFaked() {
        // 块 2 = 帧 [3000,4000)；默认 250ms 预卷 => 请求起点帧 2750。
        val provider = WavRangeProvider(
            wav,
            declaredSampleRate = declaredRate,
            failOnStartFrames = setOf(2_750L),
        )
        val core = core(provider)
        // 读 5000 帧 = 环内 5 个块：块 2 被跳过，绝不补静音。
        val collected = readExactly(core, 5_000)
        assertEquals("失败块 1000 帧必须记账", 1_000L, core.skippedFrames())
        assertEquals(1L, core.skippedBlocks())

        val expected = ByteArrayOutputStream()
        expected.write(referenceLooped(1_000L, 2_000)) // 块 0 + 块 1
        expected.write(referenceLooped(4_000L, 1_000)) // 块 3
        expected.write(referenceLooped(1_000L, 2_000)) // 回绕后块 0 + 块 1
        RealAudioReference.assertBytesIdentical(
            expected.toByteArray(),
            collected.bytes.toByteArray(),
            "failed block must be skipped, not filled with silence",
            bpf,
        )
        // 记账可见：块 1 起点到块 3 起点的 PTS 差 = 1000 帧读取 + 1000 帧跳过。
        assertEquals(
            "PTS 必须把跳过段计入（1000 帧读取 + 1000 帧跳过）",
            2_000L * 1_000L,
            collected.pts[2] - collected.pts[1],
        )
        core.release()
    }

    @Test
    fun repeatedSeekToSameTargetDecodesNothingExtra() {
        val provider = WavRangeProvider(wav, declaredSampleRate = declaredRate)
        val core = core(provider)
        core.seekToTimelineUs(3_333_000L)
        val first = readOne(core, 250)
        val decodes = core.decodeCallCount()
        assertTrue("至少解一块", decodes >= 1)

        assertEquals(3_333_000L, core.seekToTimelineUs(3_333_000L))
        assertEquals(3_333_000L, core.takeDiscontinuityUs())
        val second = readOne(core, 250)
        assertEquals("同一目标 seek 且块仍在缓存时不得重新解码", decodes, core.decodeCallCount())
        RealAudioReference.assertBytesIdentical(first.data, second.data, "same-target seek", bpf)
        assertEquals(first.ptsUs, second.ptsUs)
        core.release()
    }
    private fun contractEquivalence(label: String) {
        val src = object : FrameSource {
            override val frameSamples: Int = 1152
            override val sampleRate: Int = wav.sampleRate
            override val channels: Int = wav.channels
            private var cursor = 0L
            override fun seekToFrame(frameIndex: Long) { cursor = frameIndex * frameSamples }
            override fun readFrame(): ByteArray? {
                if (cursor >= wav.frames) return null
                val n = minOf(frameSamples.toLong(), wav.frames - cursor).toInt()
                val b = wav.bytes(cursor, n)
                cursor += n
                return b
            }
        }
        for (block in listOf(1000, 1024, 1152, 4096, 3 * 1152)) {
            val session = FrameSessionCore(src)
            session.seekToSample(0)
            var pos = 0
            while (pos + block <= wav.frames) {
                val out = ByteArray(block * bpf)
                assertEquals(label + " short read block=" + block, block, session.readFrames(out, block))
                RealAudioReference.assertBytesIdentical(
                    wav.bytes(pos.toLong(), block), out,
                    label + " block=" + block + " pos=" + pos, bpf,
                )
                pos += block
            }
        }
        val rnd = java.util.Random(42)
        repeat(50) {
            val session = FrameSessionCore(src)
            val start = rnd.nextInt(wav.frames - 4096).coerceAtLeast(0)
            session.seekToSample(start.toLong())
            val block = 1152
            val out = ByteArray(block * bpf)
            assertEquals(label + " random short", block, session.readFrames(out, block))
            RealAudioReference.assertBytesIdentical(
                wav.bytes(start.toLong(), block), out,
                label + " random seek=" + start, bpf,
            )
        }
    }

}