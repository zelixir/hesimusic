package com.zjr.hesimusic.loop.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SeamTransitionGuardTest {

    @Before
    fun setUp() = SeamTransitionGuard.resetForTest()

    @Test
    fun `guard zero disables and never invokes actions`() {
        var calls = 0
        val entered = SeamTransitionGuard.enter(
            reason = "flush",
            targetPtsUs = 123L,
            pause = { calls += 1 },
            flush = { calls += 1 },
        )
        assertFalse(entered)
        assertEquals(0, calls)
        assertEquals(0L, SeamTransitionGuard.status()["guardEntered"])
    }

    @Test
    fun `guard enters once and runs freeze pause sleep flush play in order`() {
        SeamTransitionGuard.guardMs = 400
        val order = mutableListOf<String>()
        SeamTransitionGuard.sleepOverride = { ms ->
            assertEquals(400, ms)
            order += "sleep"
            assertTrue("sleep 期间必须处于 guard", SeamTransitionGuard.shouldDrop())
        }
        val entered = SeamTransitionGuard.enter(
            reason = "seam",
            targetPtsUs = 9_000L,
            onFreeze = { order += "freeze" },
            pause = { order += "pause" },
            flush = {
                order += "flush"
                assertTrue("flush 期间必须处于 guard", SeamTransitionGuard.shouldDrop())
            },
            play = { order += "play" },
        )
        assertTrue(entered)
        assertEquals(listOf("freeze", "pause", "sleep", "flush", "play"), order)
        assertFalse(SeamTransitionGuard.shouldDrop())
        assertEquals(1L, SeamTransitionGuard.status()["guardEntered"])
        assertEquals("seam", SeamTransitionGuard.status()["lastGuardReason"])
        assertEquals(9_000L, SeamTransitionGuard.status()["resumePtsUs"])
    }

    @Test
    fun `guard drops sink buffers and never writes delegate`() {
        val controller = LoopAudioController()
        controller.preallocDispatcher = { it.run() }
        val fake = FakeAudioSink()
        val sink = LoopAudioSink(controller, fake)
        sink.configure(PcmTestSupport.format(), 4096, null)
        SeamTransitionGuard.guardMs = 400
        SeamTransitionGuard.sleepOverride = {
            val buf = PcmTestSupport.pcm16Buffer(0, 256)
            assertTrue("guard 内必须按消费处理", sink.handleBuffer(buf, 0L, 1))
            assertTrue("guard 内不能写 delegate", fake.feeds.isEmpty())
        }
        val entered = SeamTransitionGuard.enter(
            reason = "configure",
            targetPtsUs = 44_100L,
            pause = {},
            flush = {},
        )
        assertTrue(entered)
        assertEquals(44_100L, SeamTransitionGuard.status()["resumePtsUs"])
    }
}
