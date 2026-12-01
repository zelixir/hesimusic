package com.zjr.hesimusic.loop.analysis

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume
import org.junit.Before
import org.junit.Test

/**
 * issue 00037:分析解码缓存单测(纯 JVM,不启动 MediaCodec)。
 *
 * 覆盖验收判据:
 * 1. 同一文件连续两次分析(第二次改阈值)→ 解码调用次数 == 1,且复用同一份 PCM;
 * 2. 缓存键包含文件大小与 mtime → 文件被改写必须重新解码;
 * 3. 容量上限触发 LRU 淘汰后 → 再次分析该文件重新解码,且拿到的是它自己的数据(不是脏数据);
 * 4. 解码失败不写缓存(下次仍会重试);
 * 5. 对外行为不变:缓存命中与新鲜解码的 PCM 逐样本一致,下游波形峰值也逐字段一致。
 */
class AnalysisDecodeCacheTest {

    private lateinit var fileA: File
    private lateinit var fileB: File
    private lateinit var logs: MutableList<String>

    @Before
    fun setUp() {
        fileA = File.createTempFile("analysis-decode-cache-a", ".bin")
        fileA.writeBytes(ByteArray(4096) { index -> (index % 251).toByte() })
        fileB = File.createTempFile("analysis-decode-cache-b", ".bin")
        fileB.writeBytes(ByteArray(4096) { index -> (index % 97).toByte() })
        logs = mutableListOf()
    }

    @After
    fun tearDown() {
        fileA.delete()
        fileB.delete()
        AnalysisDecodeHooks.disableCache = false
    }

    // ---------------------------------------------------------------- helpers

    private fun newCache(maxBytes: Long = 64L * 1024L * 1024L): AnalysisDecodeCache =
        AnalysisDecodeCache(maxBytes = maxBytes, logger = { message -> logs += message })

    private fun keyOf(
        cache: AnalysisDecodeCache,
        file: File = fileA,
        sampleRate: Int = 44_100,
        channels: Int = 1,
        maxSeconds: Int = 900,
    ): AnalysisDecodeKey = requireNotNull(
        cache.keyFor(
            path = file.absolutePath,
            targetSampleRate = sampleRate,
            targetChannels = channels,
            maxSeconds = maxSeconds,
        ),
    )

    private fun mono(samples: Int, value: Float, sampleRate: Int = 44_100): MonoPcm =
        MonoPcm(FloatArray(samples) { value }, sampleRate, samples.toLong())

    private fun analysisPcm(): MonoPcm =
        MonoPcm(FloatArray(256) { index -> index.toFloat() / 256f }, 44_100, 256L)

    // ------------------------------------------------- 1. 重算复用同一份 PCM

    @Test
    fun `two analyses with different threshold decode once`() = runBlocking {
        val cache = newCache()
        var decodes = 0

        // 模拟一次分析:解码(带缓存)+ 按阈值筛候选。阈值不属于缓存键。
        suspend fun analyze(threshold: Float): Pair<List<Int>, MonoPcm> {
            val pcm = cache.load(keyOf(cache)) {
                decodes++
                analysisPcm()
            }
            val picked = pcm.data.indices.filter { pcm.data[it] >= threshold }
            return picked to pcm
        }

        val (wide, first) = analyze(0.25f)
        val (narrow, second) = analyze(0.80f)

        assertEquals("第二次改阈值重算不应重新解码", 1, decodes)
        assertSame("重算必须复用同一份 PCM 缓冲", first.data, second.data)
        assertFalse("首次解码不是缓存命中", first.fromCache)
        assertTrue("第二次分析必须命中缓存", second.fromCache)
        assertTrue("阈值越高命中的样本越少", narrow.size < wide.size)
        assertEquals(1, cache.size)
    }

    // ------------------------------------------- 2. 键含大小与 mtime,改写即重解

    @Test
    fun `cache key contains file size and mtime so a modified file is decoded again`() =
        runBlocking {
            val cache = newCache()
            var decodes = 0
            suspend fun loadOnce(): MonoPcm = cache.load(keyOf(cache)) {
                decodes++
                analysisPcm()
            }

            val firstKey = keyOf(cache)
            assertEquals("键必须包含文件大小", fileA.length(), firstKey.sizeBytes)
            assertEquals("键必须包含文件修改时间", fileA.lastModified(), firstKey.lastModifiedMs)

            loadOnce()
            loadOnce()
            assertEquals("文件未变时只解码一次", 1, decodes)

            // 只改内容大小(同时 mtime 也会变)。
            fileA.writeBytes(ByteArray(8192) { it.toByte() })
            val resized = keyOf(cache)
            assertNotEquals("大小变化必须换 key", firstKey, resized)
            assertNotEquals(firstKey.sizeBytes, resized.sizeBytes)
            loadOnce()
            assertEquals("文件被改写后必须重新解码", 2, decodes)

            // 大小不变,只改 mtime。
            val beforeTouch = keyOf(cache)
            Assume.assumeTrue(
                "文件系统不支持 mtime 推进,跳过 mtime 分支",
                fileA.setLastModified(beforeTouch.lastModifiedMs + 5_000L),
            )
            val touched = keyOf(cache)
            assertEquals("大小不变", beforeTouch.sizeBytes, touched.sizeBytes)
            assertNotEquals("mtime 变化必须换 key", beforeTouch, touched)
            loadOnce()
            assertEquals("仅 mtime 变化也必须重新解码", 3, decodes)
        }

    // --------------------------------------- 3. 容量上限触发淘汰后行为仍正确

    @Test
    fun `lru eviction drops the oldest pcm and analysis decodes it again`() = runBlocking {
        // 每份 1024 样本 = 4096 字节;上限 6144 字节 → 只能留一份。
        val cache = newCache(maxBytes = 6L * 1024L)
        var decodeA = 0
        var decodeB = 0
        val pcmA = mono(1024, 1f)
        val pcmB = mono(1024, 2f)

        suspend fun loadA(): MonoPcm = cache.load(keyOf(cache, file = fileA)) {
            decodeA++
            pcmA
        }

        suspend fun loadB(): MonoPcm = cache.load(keyOf(cache, file = fileB)) {
            decodeB++
            pcmB
        }

        loadA()
        loadB() // 写入 B 时按 LRU 淘汰 A
        assertEquals(1, decodeA)
        assertEquals(1, decodeB)
        assertEquals("上限内只保留一份", 1, cache.size)
        assertTrue("占用不得超过上限", cache.usedBytes <= cache.maxBytes)
        assertNull("A 应已被淘汰", cache.get(keyOf(cache, file = fileA)))

        val reloaded = loadA()
        assertEquals("淘汰后再次分析该文件必须重新解码", 2, decodeA)
        assertFalse("重新解码的结果不是缓存命中", reloaded.fromCache)
        assertEquals("重新解码拿到的必须是 A 自己的数据(不是 B 的脏数据)", 1f, reloaded.data[0], 0f)
        assertNull("B 也在上一次写入 A 时被淘汰", cache.get(keyOf(cache, file = fileB)))
        assertTrue("淘汰日志必须可 grep", logs.any { it.startsWith("analysis decode cache evict path=") })
    }

    // ------------------------------------------------------ 4. 失败不污染缓存

    @Test
    fun `failed decode is not cached and is retried next time`() = runBlocking {
        val cache = newCache()
        var attempts = 0
        try {
            cache.load(keyOf(cache)) {
                attempts++
                throw LoopException("音频解码失败")
            }
            fail("解码异常必须向上抛出")
        } catch (expected: LoopException) {
            assertEquals("音频解码失败", expected.message)
        }
        assertEquals(1, attempts)
        assertEquals("失败不能写入缓存", 0, cache.size)
        assertEquals(0L, cache.usedBytes)
        assertNull("失败后不应有命中", cache.get(keyOf(cache)))

        val ok = cache.load(keyOf(cache)) {
            attempts++
            analysisPcm()
        }
        assertEquals("失败后下次仍会真正解码", 2, attempts)
        assertFalse(ok.fromCache)
        assertNotNull(cache.get(keyOf(cache)))
    }

    // ------------------------------------------ 5. 单条超上限:正常返回但不缓存

    @Test
    fun `pcm larger than the whole budget is returned but not cached`() = runBlocking {
        val cache = newCache(maxBytes = 1024L) // 512 样本 = 2048 字节 → 超过整个预算
        var decodes = 0
        suspend fun loadOnce(): MonoPcm = cache.load(keyOf(cache)) {
            decodes++
            mono(512, 0.5f)
        }

        val first = loadOnce()
        assertEquals(512, first.data.size)
        assertEquals(0, cache.size)
        assertEquals(0L, cache.usedBytes)
        loadOnce()
        assertEquals("超上限条目每次都要重新解码", 2, decodes)
        assertTrue(
            "跳过日志必须可 grep",
            logs.any { it.startsWith("analysis decode cache skip path=") },
        )
    }

    // ------------------------------------- 6. 命中日志(验收判据里的 grep 口径)

    @Test
    fun `cache hit logs path and bytes`() = runBlocking {
        val cache = newCache()
        val pcm = analysisPcm()
        suspend fun loadOnce(): MonoPcm = cache.load(keyOf(cache)) { pcm }

        loadOnce()
        loadOnce()

        val hits = logs.filter { it.startsWith("analysis decode cache hit path=") }
        assertEquals("第二次必须打一条命中日志", 1, hits.size)
        assertTrue("日志含路径", hits[0].contains("path=" + fileA.absolutePath))
        assertTrue("日志含字节数", hits[0].contains("bytes=" + pcm.data.size * 4L))
        assertTrue(
            "首次必须是 miss",
            logs.any { it.startsWith("analysis decode cache miss path=" + fileA.absolutePath) },
        )
    }

    // --------------------------- 7. 命中路径与重新解码路径的下游结果逐字段一致

    @Test
    fun `cached pcm yields identical samples and waveform peaks as a fresh decode`() =
        runBlocking {
            val sampleRate = 44_100
            val samples = 4_096
            fun freshDecode(): MonoPcm = MonoPcm(
                FloatArray(samples) { index ->
                    // 伪随机但确定的波形,便于逐样本比较。
                    (((index * 37) % 129) - 64).toFloat() * 97f
                },
                sampleRate,
                samples.toLong(),
            )

            // 路径 1:不使用缓存(等价于"重新解码")。key = null 就是 PcmDecoder 在
            // 缓存关闭时走的直通分支。
            val direct = AnalysisDecodeCache(logger = { logs += it })
                .load(key = null) { freshDecode() }

            // 路径 2:缓存命中(第二次分析)。
            val cache = newCache()
            var decodes = 0
            suspend fun analyzeAgain(): MonoPcm = cache.load(keyOf(cache)) {
                decodes++
                freshDecode()
            }

            analyzeAgain()
            val cachedHit = analyzeAgain()
            assertEquals(1, decodes)
            assertTrue(cachedHit.fromCache)

            assertArrayEquals(
                "命中路径的 PCM 必须与重新解码逐样本一致",
                direct.data,
                cachedHit.data,
                0f,
            )
            val freshPeaks = WaveformPeaks.buildPeaks(direct.data)
            val cachedPeaks = WaveformPeaks.buildPeaks(cachedHit.data)
            assertEquals(freshPeaks.buckets, cachedPeaks.buckets)
            assertArrayEquals(freshPeaks.mn, cachedPeaks.mn, 0f)
            assertArrayEquals(freshPeaks.mx, cachedPeaks.mx, 0f)
        }

    // ------------------------------------------------------ 8. 默认容量口径

    @Test
    fun `default capacity is min of heap eighth and 64MB`() {
        val expected = minOf(Runtime.getRuntime().maxMemory() / 8, 64L * 1024L * 1024L)
        assertEquals(expected, AnalysisDecodeCache.defaultMaxBytes())
        assertEquals(expected, AnalysisDecodeCache().maxBytes)
    }
}
