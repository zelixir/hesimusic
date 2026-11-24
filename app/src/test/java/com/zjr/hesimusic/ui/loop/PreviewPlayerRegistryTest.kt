package com.zjr.hesimusic.ui.loop

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * issue 00035:预览 player 注册表兜底。
 *
 * 现场:页面退出后旧预览 player 的 AudioTrack 仍在写,而 AudioOutputGate 没有它的 token。
 * 注册表保证:
 * - 新建播放器/退出页面时能扫到并停掉除当前外的所有旧播放器;
 * - 正常 release 后计数归零。
 */
class PreviewPlayerRegistryTest {

    @After
    fun tearDown() {
        PreviewPlayerRegistry.releaseAllExcept(null)
    }

    @Test
    fun releaseAllExceptKeepsCurrentAndReleasesStale() {
        var releasedA = 0
        var releasedB = 0
        val ownerA = Any()
        val ownerB = Any()
        PreviewPlayerRegistry.register(ownerA) { releasedA += 1 }
        PreviewPlayerRegistry.register(ownerB) { releasedB += 1 }
        assertEquals(2, PreviewPlayerRegistry.activeCount())

        val swept = PreviewPlayerRegistry.releaseAllExcept(ownerB)

        assertEquals("只清掉旧的那一个", 1, swept)
        assertEquals(1, releasedA)
        assertEquals("当前 owner 不能被误杀", 0, releasedB)
        assertEquals(1, PreviewPlayerRegistry.activeCount())
    }

    @Test
    fun unregisterAfterNormalReleaseLeavesRegistryEmpty() {
        val owner = Any()
        PreviewPlayerRegistry.register(owner) { }
        assertEquals(1, PreviewPlayerRegistry.activeCount())
        PreviewPlayerRegistry.unregister(owner)
        assertEquals("正常 release 后必须归零", 0, PreviewPlayerRegistry.activeCount())
        assertEquals(0, PreviewPlayerRegistry.releaseAllExcept(null))
    }

    @Test
    fun pageExitSweepLeavesNoRegisteredPlayer() {
        PreviewPlayerRegistry.register(Any()) { }
        PreviewPlayerRegistry.register(Any()) { }
        assertEquals(2, PreviewPlayerRegistry.activeCount())

        val swept = PreviewPlayerRegistry.releaseAllExcept(null)

        assertEquals(2, swept)
        assertEquals(0, PreviewPlayerRegistry.activeCount())
    }

    @Test
    fun throwingReleaseDoesNotPreventOtherSweeps() {
        var released = 0
        PreviewPlayerRegistry.register(Any()) { throw IllegalStateException("boom") }
        PreviewPlayerRegistry.register(Any()) { released += 1 }

        val swept = PreviewPlayerRegistry.releaseAllExcept(null)

        assertEquals(2, swept)
        assertEquals("一个抛异常不能挡住另一个", 1, released)
        assertEquals(0, PreviewPlayerRegistry.activeCount())
    }

    @Test
    fun threeCreationsKeepOnlyTheLastPlayer() {
        var released = 0
        val owners = listOf(Any(), Any(), Any())
        owners.forEach { PreviewPlayerRegistry.register(it) { released += 1 } }
        assertEquals(3, PreviewPlayerRegistry.activeCount())

        val swept = PreviewPlayerRegistry.releaseAllExcept(owners.last())

        assertEquals("连续创建 3 个只保留最后 1 个", 2, swept)
        assertEquals(2, released)
        assertEquals(1, PreviewPlayerRegistry.activeCount())
    }

    @Test
    fun repeatedSweepIsIdempotent() {
        PreviewPlayerRegistry.register(Any()) { }
        assertEquals(1, PreviewPlayerRegistry.releaseAllExcept(null))
        assertEquals(0, PreviewPlayerRegistry.releaseAllExcept(null))
        assertTrue(PreviewPlayerRegistry.releasedBySweepCount() >= 1L)
    }
}
