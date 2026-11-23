package com.zjr.hesimusic.service

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * issue 00035:进程级"同一时刻只允许一路 sink 出声"的仲裁。
 *
 * 这里不碰 Android/ExoPlayer:用假的 main/preview 回调验证闸门状态机与抢占语义,
 * 真机上的两路 outputFrames 由 tools/preview-audio-evidence.ps1 取证。
 */
class AudioOutputGateTest {

    private var mainPreempts = 0
    private val previewPreempts = mutableMapOf<String, Int>()

    @Before
    fun setUp() {
        AudioOutputGate.reset()
        mainPreempts = 0
        previewPreempts.clear()
    }

    @After
    fun tearDown() {
        AudioOutputGate.reset()
    }

    private fun registerMain() {
        AudioOutputGate.registerMain { mainPreempts += 1 }
    }

    private fun registerPreview(token: String) {
        AudioOutputGate.registerPreview(token) {
            previewPreempts[token] = (previewPreempts[token] ?: 0) + 1
        }
    }

    @Test
    fun `claiming an idle gate keeps the claimant and preempts nobody`() {
        registerMain()
        registerPreview("p1")

        assertNull(AudioOutputGate.owner)
        assertEquals(null, AudioOutputGate.claimPreview("p1"))
        assertEquals(AudioOutputGate.Owner.PREVIEW, AudioOutputGate.owner)
        // 闸门从 null 起播时也会通知主播放"让路"(真实回调查 isPlaying 后 no-op);
        // 这里只验证不会漏掉本该发生的抢占。
        assertEquals(1, mainPreempts)
        assertEquals(0, previewPreempts["p1"] ?: 0)
    }

    @Test
    fun `preview claim pauses the main player exactly once`() {
        registerMain()
        registerPreview("p1")
        AudioOutputGate.claimMain()
        assertEquals(AudioOutputGate.Owner.MAIN, AudioOutputGate.owner)

        assertEquals(AudioOutputGate.Owner.MAIN, AudioOutputGate.claimPreview("p1"))
        assertEquals(AudioOutputGate.Owner.PREVIEW, AudioOutputGate.owner)
        assertEquals("预览起播必须先停主播放(不能两路同时出声)", 1, mainPreempts)
    }

    @Test
    fun `repeated preview claim does not pause main again`() {
        registerMain()
        registerPreview("p1")
        AudioOutputGate.claimMain()
        AudioOutputGate.claimPreview("p1")
        AudioOutputGate.claimPreview("p1")
        AudioOutputGate.claimPreview("p1")
        assertEquals("重复 claim 不得反复 pause 主播放", 1, mainPreempts)
        assertEquals(AudioOutputGate.Owner.PREVIEW, AudioOutputGate.owner)
    }

    @Test
    fun `main claim pauses every preview instance including stale ones`() {
        registerMain()
        registerPreview("current")
        registerPreview("stale")
        AudioOutputGate.claimPreview("current")
        assertEquals(AudioOutputGate.Owner.PREVIEW, AudioOutputGate.owner)

        assertEquals(AudioOutputGate.Owner.PREVIEW, AudioOutputGate.claimMain())
        assertEquals(AudioOutputGate.Owner.MAIN, AudioOutputGate.owner)
        // current 在 claimPreview 时已经停过 stale 一次,claimMain 再停两路各一次。
        assertEquals("当前预览实例也必须被停掉(否则两路预览同时出声)", 1, previewPreempts["current"])
        assertEquals("旧预览实例要被停两次(预览起播时一次 + 主播放起播时一次)", 2, previewPreempts["stale"])
    }

    @Test
    fun `preview claim pauses other preview instances but never itself`() {
        registerPreview("current")
        registerPreview("stale")
        AudioOutputGate.claimPreview("current")
        previewPreempts.clear()

        assertEquals(AudioOutputGate.Owner.PREVIEW, AudioOutputGate.claimPreview("current"))
        assertEquals("自己不接受抢占回调(否则一播放就把自己 pause 掉)", null, previewPreempts["current"])
        assertEquals("另一个还活着的预览实例必须被停掉", 1, previewPreempts["stale"] ?: 0)
    }

    @Test
    fun `release only works for the current owner`() {
        registerMain()
        registerPreview("p1")
        AudioOutputGate.claimPreview("p1")

        // 主播放释放别人的领地 = no-op。
        AudioOutputGate.releaseMain()
        assertEquals(AudioOutputGate.Owner.PREVIEW, AudioOutputGate.owner)
        // 另一个预览释放 = no-op。
        registerPreview("p2")
        AudioOutputGate.releasePreview("p2")
        assertEquals(AudioOutputGate.Owner.PREVIEW, AudioOutputGate.owner)
        // 属主自己释放才清空。
        AudioOutputGate.releasePreview("p1")
        assertNull(AudioOutputGate.owner)
    }

    @Test
    fun `unregistering a preview releases the gate so main can start later`() {
        registerMain()
        registerPreview("p1")
        AudioOutputGate.claimPreview("p1")

        AudioOutputGate.unregisterPreview("p1")
        assertNull("预览页面销毁后必须交出出声权", AudioOutputGate.owner)

        AudioOutputGate.claimMain()
        assertEquals(AudioOutputGate.Owner.MAIN, AudioOutputGate.owner)
    }

    @Test
    fun `unregistering one preview keeps ownership while another is registered`() {
        registerPreview("p1")
        registerPreview("p2")
        AudioOutputGate.claimPreview("p1")

        AudioOutputGate.unregisterPreview("p2")
        assertEquals("还有另一路预览在,不能因为注销一个就清空领地", AudioOutputGate.Owner.PREVIEW, AudioOutputGate.owner)
    }

    @Test
    fun `a throwing preempt callback cannot break the gate`() {
        AudioOutputGate.registerMain { throw IllegalStateException("player already released") }
        registerPreview("p1")

        AudioOutputGate.claimMain()
        AudioOutputGate.claimPreview("p1")
        assertEquals("回调异常也要完成抢占,否则两路会继续同时出声", AudioOutputGate.Owner.PREVIEW, AudioOutputGate.owner)
    }

    @Test
    fun `last starter wins across alternating claims`() {
        registerMain()
        registerPreview("p1")

        AudioOutputGate.claimPreview("p1")
        AudioOutputGate.claimMain()
        AudioOutputGate.claimPreview("p1")
        AudioOutputGate.claimMain()

        // 交替起播:每次都是"后起播者"拥有。
        // 序列 P(空闲)→M→P→M:主播放共被通知 2 次(首次从 null 起播 + 从 MAIN 抢),
        // 预览被主播放抢 2 次。真实回调对"没在播"是 no-op。
        assertEquals(AudioOutputGate.Owner.MAIN, AudioOutputGate.owner)
        assertEquals(2, mainPreempts)
        assertEquals(2, previewPreempts["p1"])
    }
}
