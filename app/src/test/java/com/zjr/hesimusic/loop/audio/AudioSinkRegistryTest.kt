package com.zjr.hesimusic.loop.audio

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * issue 00035:sink 注册表兜底。
 *
 * 平台层 `ExoPlayer.release()` 不保证停掉 AudioTrack 时,注册表还能直接对残留 sink
 * 调 release();这里验证清扫/计数/异常隔离。
 */
class AudioSinkRegistryTest {

    private class FakeSink(
        var frames: Long = 0L,
        var tap: Boolean = false,
        var tapBytes: Long = 0L,
    ) : DebugAudioSink {
        override fun debugWrittenFrames(): Long = frames
        override fun debugTapActive(): Boolean = tap
        override fun debugTapBytes(): Long = tapBytes
        override fun applyDebugTap(file: java.io.File?): Boolean {
            tap = file != null
            return tap
        }
    }

    @After
    fun tearDown() {
        AudioSinkRegistry.releaseAllExcept(null)
    }

    @Test
    fun releaseAllExceptKeepsCurrentSinkAndReleasesStale() {
        var releasedA = 0
        var releasedB = 0
        val ownerA = Any()
        val ownerB = Any()
        AudioSinkRegistry.register(ownerA, null, release = { releasedA += 1 })
        AudioSinkRegistry.register(ownerB, null, release = { releasedB += 1 })
        assertEquals(2, AudioSinkRegistry.activeCount())

        val swept = AudioSinkRegistry.releaseAllExcept(ownerB)

        assertEquals(1, swept)
        assertEquals(1, releasedA)
        assertEquals("当前 sink 不能误杀", 0, releasedB)
        assertEquals(1, AudioSinkRegistry.activeCount())
    }

    @Test
    fun unregisterLeavesRegistryEmpty() {
        val owner = Any()
        AudioSinkRegistry.register(owner, null, release = { })
        AudioSinkRegistry.unregister(owner)
        assertEquals(0, AudioSinkRegistry.activeCount())
    }

    @Test
    fun threeCreationsKeepOnlyTheLastSink() {
        var released = 0
        val owners = listOf(Any(), Any(), Any())
        owners.forEach { owner ->
            AudioSinkRegistry.register(owner, null, release = { released += 1 })
        }
        assertEquals(3, AudioSinkRegistry.activeCount())

        val swept = AudioSinkRegistry.releaseAllExcept(owners.last())

        assertEquals("连续创建 3 个只保留最后 1 个", 2, swept)
        assertEquals(2, released)
        assertEquals(1, AudioSinkRegistry.activeCount())
    }

    @Test
    fun throwingReleaseDoesNotBlockOtherSweepsAndRegistryEmpties() {
        var released = 0
        AudioSinkRegistry.register(Any(), null, release = { throw IllegalStateException("boom") })
        AudioSinkRegistry.register(Any(), null, release = { released += 1 })

        val swept = AudioSinkRegistry.releaseAllExcept(null)

        assertEquals(2, swept)
        assertEquals(1, released)
        assertEquals("release 抛异常时注册表也必须清空", 0, AudioSinkRegistry.activeCount())
        assertTrue(AudioSinkRegistry.releasedBySweepCount() >= 2L)
    }

    @Test
    fun statsReportPerSinkFramesAndTapTargets() {
        val sinkA = FakeSink(frames = 100L)
        val sinkB = FakeSink(frames = 0L)
        val ownerA = Any()
        val ownerB = Any()
        AudioSinkRegistry.register(ownerA, sinkA, release = { })
        AudioSinkRegistry.register(ownerB, sinkB, release = { })
        assertEquals(2, AudioSinkRegistry.debugTapTargets().size)

        val first = AudioSinkRegistry.stats()
        assertEquals(2, first.size)
        assertEquals(100L, first.first { it["sink"] == "FakeSink" && it["id"] == 1L }["frames"])

        // 模拟两路都在写:第二次采样 A 继续涨、B 从 0 涨起来。
        sinkA.frames = 300L
        sinkB.frames = 50L
        Thread.sleep(5)
        val second = AudioSinkRegistry.stats()
        val a = second.first { it["id"] == 1L }
        val b = second.first { it["id"] == 2L }
        assertTrue("A 应有写入", (a["framesPerSec"] as Long) > 0L)
        assertTrue("B 应有写入", (b["framesPerSec"] as Long) > 0L)
    }

    @Test
    fun mainSinkIsCountedButExcludedFromTapByDefault() {
        val mainSink = FakeSink(frames = 500L)
        val previewSink = FakeSink(frames = 100L)
        AudioSinkRegistry.register(Any(), mainSink, release = { }, ownerName = AudioSinkRegistry.MAIN_OWNER_NAME)
        AudioSinkRegistry.register(Any(), previewSink, release = { }, ownerName = "Preview")

        assertEquals(2, AudioSinkRegistry.stats().size)
        assertEquals(
            "Preview",
            AudioSinkRegistry.stats().first { it["sink"] == "FakeSink" && it["frames"] == 100L }["owner"],
        )
        assertEquals("默认 tap 不含主路", 1, AudioSinkRegistry.debugTapTargets().size)
        assertEquals("显式 includeMain 才包含主路", 2, AudioSinkRegistry.debugTapTargets(includeMain = true).size)

        val applied = AudioSinkRegistry.setDebugTap(java.io.File("tap.wav"))
        assertEquals(1, applied[0])
        assertTrue(previewSink.debugTapActive())
        assertTrue(!mainSink.debugTapActive())
    }

    @Test
    fun debugTapTargetsReceiveTapDirectly() {
        val sinkA = FakeSink()
        val sinkB = FakeSink()
        AudioSinkRegistry.register(Any(), sinkA, release = { })
        AudioSinkRegistry.register(Any(), sinkB, release = { })
        AudioSinkRegistry.debugTapTargets().forEach { it.applyDebugTap(java.io.File("tap.wav")) }
        assertTrue(sinkA.debugTapActive())
        assertTrue(sinkB.debugTapActive())
        AudioSinkRegistry.debugTapTargets().forEach { it.applyDebugTap(null) }
        assertTrue(!sinkA.debugTapActive())
    }

    @Test
    fun suspectsAreEmptyAfterSweep() {
        AudioSinkRegistry.register(Any(), "FakeSink", release = { })
        assertEquals(1, AudioSinkRegistry.suspects().size)
        AudioSinkRegistry.releaseAllExcept(null)
        assertEquals(0, AudioSinkRegistry.suspects().size)
    }
}
