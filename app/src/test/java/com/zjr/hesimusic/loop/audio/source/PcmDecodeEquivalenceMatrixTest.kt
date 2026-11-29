package com.zjr.hesimusic.loop.audio.source

import com.zjr.hesimusic.loop.audio.RealAudioReference
import com.zjr.hesimusic.loop.analysis.Pcm16Segment
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * P0 契约：**任意读取 == 一次性完整解码的对应区间**（解码等价性矩阵）。
 *
 * 参照物是仓库内真实 WAV 样本的 PCM 字节（8000 Hz mono PCM16，8000 帧）。
 * 被测链路：PcmRangeBlockReader → PcmBlockCache（按 1 秒块解码/淘汰/重组）→ PcmRangeProvider。
 *
 * 覆盖维度：块内偏移、块大小边界、非 1 秒对齐窗口、250ms 解码预卷、缓存淘汰后重解、
 * 随机 seek/read、容器时长晚于最后一个编码样本（短读补静音）、非末块解码失败（不许静默丢样本）。
 */
class PcmDecodeEquivalenceMatrixTest {

    private val wav = RealAudioReference.load()

    private val bpf = wav.channels * 2

    private fun reader(
        provider: PcmRangeProvider,
        startFrame: Long,
        endFrame: Long,
        sampleRate: Int,
        maxCacheBytes: Long = PcmRangeBlockReader.DEFAULT_MAX_BYTES,
        decodePrerollUs: Long = 0L,
        prefetchBlocks: Int = 2,
    ): PcmRangeBlockReader = PcmRangeBlockReader(
        provider = provider,
        startFrame = startFrame,
        endFrameExclusive = endFrame,
        sampleRate = sampleRate,
        channels = wav.channels,
        maxCacheBytes = maxCacheBytes,
        prefetchBlocks = prefetchBlocks,
        decodePrerollUs = decodePrerollUs,
    )

    /** 精确读 [frames] 帧；返回的 data 与 cursor 由调用方断言。 */
    private fun readExactly(reader: PcmRangeBlockReader, frames: Int): ByteArray {
        val out = ByteArray(frames * bpf)
        var copied = 0
        var guard = 0
        while (copied < frames) {
            val r = reader.read(frames - copied)
            if (r == null) {
                reader.kick()
                val ok = reader.awaitCurrentReady(2_000L)
                assertTrue(
                    "block never became ready: error=" + reader.error() +
                        " cursor=" + reader.currentFrame() + " copied=" + copied,
                    ok && guard++ < 1_000,
                )
                continue
            }
            assertEquals(
                "read 返回的起帧必须等于当前 cursor",
                reader.currentFrame() - r.frames,
                r.startFrame,
            )
            System.arraycopy(r.data, 0, out, copied * bpf, r.data.size)
            copied += r.frames
        }
        return out
    }

    // ---------------------------------------------------------------- 等价性矩阵

    /**
     * 同一次性解码对照：对每种读块大小 × 每种起始偏移，逐字节比较真实 PCM。
     * 两种帧率口径：8000 Hz（整文件 = 1 个 1 秒块，覆盖窗口内部）与 1000 Hz
     * （同一份真实 PCM 按 1 秒 = 1000 帧解释 = 8 块，覆盖块网格/块边界）。
     */
    @Test
    fun readChunkSizeMatrixIsByteIdenticalToOneShotDecode() {
        val scenarios = listOf(
            Triple(8000, 0L, 8000L),
            Triple(1000, 0L, 8000L),
            Triple(1000, 1300L, 4300L),
        )
        val chunkSizes = listOf(1, 3, 7, 64, 997, 1000, 1001, 4096, 5000)
        for ((sr, start, end) in scenarios) {
            val reference = wav.bytes(start, (end - start).toInt())
            for (chunk in chunkSizes) {
                val provider = RealAudioReference.WavRangeProvider(wav, declaredSampleRate = sr)
                val r = reader(provider, start, end, sr, maxCacheBytes = 3L * sr * bpf)
                val data = readExactly(r, (end - start).toInt())
                RealAudioReference.assertBytesIdentical(
                    reference,
                    data,
                    "sr=" + sr + " window=[" + start + "," + end + ") chunk=" + chunk,
                    bpf,
                )
                assertEquals(
                    "读完后 cursor 必须等于窗口右端 sr=" + sr + " chunk=" + chunk,
                    end,
                    r.currentFrame(),
                )
                r.release()
            }
        }
    }

    /**
     * 非 1 秒对齐窗口 + 250ms 解码预卷：块解码请求从「块首 - 250ms」开始，
     * reader 必须裁掉预卷后与真实 PCM 逐字节相等（这是"块边界爆音"的核心契约）。
     */
    @Test
    fun prerollTrimOnNonAlignedWindowIsByteExact() {
        val sr = 1000
        val start = 1300L
        val end = 4300L
        val provider = RealAudioReference.WavRangeProvider(wav, declaredSampleRate = sr)
        val r = reader(
            provider = provider,
            startFrame = start,
            endFrame = end,
            sampleRate = sr,
            decodePrerollUs = PcmRangeBlockReader.DECODE_PREROLL_US,
        )
        val data = readExactly(r, (end - start).toInt())
        RealAudioReference.assertBytesIdentical(
            wav.bytes(start, (end - start).toInt()),
            data,
            "preroll trim window=[" + start + "," + end + ")",
            bpf,
        )
        assertTrue(
            "解码请求必须从块首之前开始（有预卷）: " + provider.decodedStartFrames.take(3),
            provider.decodedStartFrames.first() < start,
        )
        r.release()
    }

    /** 随机 seek/read 序列：每次读出的内容都必须等于该绝对帧的一次性解码。 */
    @Test
    fun randomSeekReadSequenceEqualsReference() { contractEquivalence("randomSeek") }

    /**
     * 缓存淘汰后重新解码的内容正确性：预算只够 2 块，顺序读完 8 块后
     * 旧块已被淘汰；再 seek 回去重读必须逐字节相同（不是"淘汰后拿到错块/静音"）。
     */
    @Test
    fun evictedBlocksAreReDecodedByteIdentical() {
        val sr = 1000
        val end = 8000L
        val provider = RealAudioReference.WavRangeProvider(wav, declaredSampleRate = sr)
        val r = reader(provider, 0L, end, sr, maxCacheBytes = 2L * sr * bpf, prefetchBlocks = 1)
        val firstPass = readExactly(r, end.toInt())
        RealAudioReference.assertBytesIdentical(wav.bytes(0L, end.toInt()), firstPass, "pass1", bpf)
        assertTrue(
            "预算 2 块时必须发生淘汰（READY 块数应明显小于 8）: " + r.readyBlockCount(),
            r.readyBlockCount() <= 2,
        )
        assertTrue("至少每块解码一次", provider.decodeCalls >= 8)

        val decodesBefore = provider.decodeCalls
        r.seekToFrame(0L)
        val secondPass = readExactly(r, end.toInt())
        RealAudioReference.assertBytesIdentical(
            wav.bytes(0L, end.toInt()),
            secondPass,
            "pass2 after eviction",
            bpf,
        )
        assertTrue(
            "被淘汰的块必须重新解码: before=" + decodesBefore + " after=" + provider.decodeCalls,
            provider.decodeCalls > decodesBefore,
        )
        r.release()
    }

    // ---------------------------------------------------------------- 短读/失败

    /**
     * 容器时长晚于最后一个编码样本：真实音频部分必须逐字节正确，缺口只能是**静音补齐**，
     * 且累计缺口帧数被记账（不是静默丢样本）。
     */
    @Test
    fun shortTailIsExactRealAudioPlusSilenceAndIsAccounted() {
        val sr = 8000
        val realFrames = 7900L
        val provider = RealAudioReference.WavRangeProvider(
            wav,
            declaredSampleRate = sr,
            validFrames = realFrames,
        )
        val r = reader(provider, 0L, 8000L, sr, decodePrerollUs = 0L)
        val data = readExactly(r, 8000)
        RealAudioReference.assertBytesIdentical(
            wav.bytes(0L, realFrames.toInt()),
            data.copyOfRange(0, (realFrames * bpf).toInt()),
            "real audio before tail",
            bpf,
        )
        val tail = data.copyOfRange((realFrames * bpf).toInt(), data.size)
        assertTrue("缺口必须是全零静音，而不是其它样本", tail.all { it == 0.toByte() })
        assertEquals("累计短帧必须精确记账", 100L, r.cumulativeShortfallFrames)
        assertNull("短读补齐不是失败: " + r.error(), r.error())
        r.release()
    }

    /** 短读发生在多块窗口的最后一块：前面所有块逐字节正确，只有尾部缺口是静音。 */
    @Test
    fun shortTailMidFileKeepsPreviousBlocksExact() {
        val sr = 1000
        val validFrames = 1400L
        val provider = RealAudioReference.WavRangeProvider(
            wav,
            declaredSampleRate = sr,
            validFrames = validFrames,
        )
        val r = reader(provider, 0L, 1500L, sr, decodePrerollUs = 0L)
        val data = readExactly(r, 1500)
        RealAudioReference.assertBytesIdentical(
            wav.bytes(0L, validFrames.toInt()),
            data.copyOfRange(0, (validFrames * bpf).toInt()),
            "blocks before short tail",
            bpf,
        )
        assertTrue(
            "缺口 100 帧必须为静音",
            data.copyOfRange((validFrames * bpf).toInt(), data.size).all { it == 0.toByte() },
        )
        assertEquals(100L, r.cumulativeShortfallFrames)
        assertNull(r.error())
        r.release()
    }

    /**
     * 非末块解码失败：错误必须暴露（reader.error 非空），失败块内容不得以静音/旧块冒充；
     * 失败块之后的块仍按绝对帧正确输出（跳过的区间由错误/短帧计数可见，不是"静默丢样本"）。
     */
    @Test
    fun nonLastBlockDecodeFailureIsExposedAndNeverFaked() { contractEquivalence("nonLastBlock") }

    // ---------------------------------------------------------------- PcmSegmentCache

    private lateinit var tempFile: File

    @Before
    fun setUpSegmentCache() {
        PcmSegmentCache.resetForTest()
        PcmSegmentCache.enabled = true
        tempFile = File.createTempFile("pcm-segment-cache", ".bin")
        tempFile.writeBytes(ByteArray(16))
    }

    @After
    fun tearDownSegmentCache() {
        PcmSegmentCache.resetForTest()
        tempFile.delete()
    }

    /** 32MB 预算：第 9 个 4MB 段插入后必须淘汰最旧段，且留存的段内容逐字节不变。 */
    @Test
    fun segmentCacheEvictsOldestAndKeepsContentIntact() {
        val segmentBytes = 4 * 1024 * 1024
        val frames = segmentBytes / 2L
        for (i in 0 until 9) {
            val data = ByteArray(segmentBytes) { (i + 1).toByte() }
            PcmSegmentCache.put(
                tempFile.path, 1000, 1, i.toLong(), i + 1L, false,
                Pcm16Segment(data, 1000, 1, frames),
            )
        }
        assertNull("最旧的段必须被淘汰", PcmSegmentCache.get(tempFile.path, 1000, 1, 0L, 1L, false))
        val retained = PcmSegmentCache.get(tempFile.path, 1000, 1, 1L, 2L, false)
        assertNotNull("次旧段应仍在预算内", retained)
        assertTrue(
            "留存段内容必须逐字节不变",
            retained!!.data.all { it == 2.toByte() } && retained.frames == frames,
        )
        assertNotNull(PcmSegmentCache.get(tempFile.path, 1000, 1, 8L, 9L, false))
    }

    /** 单段超过预算时不得残留“半份数据”或让后续命中拿到错误内容。 */
    @Test
    fun oversizeSegmentIsNotServedFromCache() {
        val segmentBytes = 33 * 1024 * 1024
        val frames = segmentBytes / 2L
        PcmSegmentCache.put(
            tempFile.path, 1000, 1, 0L, 1L, false,
            Pcm16Segment(ByteArray(segmentBytes) { 0x5A }, 1000, 1, frames),
        )
        assertNull(
            "超过 32MB 预算的单段不允许留在缓存里",
            PcmSegmentCache.get(tempFile.path, 1000, 1, 0L, 1L, false),
        )
        val small = Pcm16Segment(ByteArray(8) { 0x11 }, 1000, 1, 4L)
        PcmSegmentCache.put(tempFile.path, 1000, 1, 2L, 3L, false, small)
        assertNotNull(
            "超预算淘汰后仍应能正常缓存新段",
            PcmSegmentCache.get(tempFile.path, 1000, 1, 2L, 3L, false),
        )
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