package com.zjr.hesimusic.loop.audio

import com.zjr.hesimusic.loop.LoopWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 00032：完整循环（M3′）在「seek 到 B 前、ring 前缀尚未捕获」时，跨过 B 之后必须仍有声音。
 *
 * 现场链路：
 * 1. 结果页 FULL 模式（A>0）实际走 M3′，但播放器在进入 A 之前就被 seek 到 B-1s；
 * 2. ring 只捕获了 [B-1s, B)，连续前缀 coveredFrames == 0；
 * 3. 跨 B 时 [LoopPcmEngine.onInputDrained] 因 canStartReplayAt(0) 为 false 停在 CAPTURING；
 * 4. 之后 PTS>=B 的源输入在 [LoopPcmEngine.onBuffer] 里 forwardFrames=0 -> 整段 discard，
 *    既不直通、也不发降级 seek -> 永久静音（播放器仍 READY/isPlaying，进度靠外推继续走）。
 *
 * 正确行为（本测试锁住）：跨 B 且无法进入重放时，至少要有一个可听出口：
 * - 降级回本轮起点重新捕获（onDegradeRequested），且源输入直通输出；
 * - 不允许「源还在播但一个字节都不写」。
 */
class LoopWrapEmptyPrefixStallTest {

    private fun window(aMs: Long, bMs: Long): LoopWindow =
        LoopWindow(songId = 1L, loopStartUs = aMs * 1000L, loopEndUs = bMs * 1000L)

    private fun rig(): Triple<LoopAudioController, LoopAudioSink, FakeAudioSink> {
        val controller = LoopAudioController()
        controller.preallocDispatcher = { it.run() }
        controller.degradeDispatcher = { it.run() }
        val fake = FakeAudioSink()
        val sink = LoopAudioSink(controller, fake)
        sink.configure(PcmTestSupport.format(), 4096, null)
        controller.window = window(2000, 6000)
        return Triple(controller, sink, fake)
    }

    private fun feedFully(sink: LoopAudioSink, buffer: ByteBuffer, ptsUs: Long) {
        var guard = 0
        while (guard++ < 20_000) {
            if (sink.handleBuffer(buffer, ptsUs, 1)) return
        }
        throw AssertionError("输入在 20000 次重试内仍未消费完")
    }

    private fun firstSampleOf(feed: FakeAudioSink.Feed): Int {
        val bb = ByteBuffer.wrap(feed.bytes).order(ByteOrder.LITTLE_ENDIAN)
        return bb.short.toInt()
    }

    @Test
    fun `crossing B with empty ring prefix keeps sound and asks for a degrade seek`() {
        val (controller, sink, fake) = rig()
        var degradeTargetUs = -1L
        controller.onDegradeRequested = { degradeTargetUs = it }

        // seek 到 B-1s（ring 前缀从未捕获）：flush 对应 ExoPlayer 的 seek。
        sink.flush()
        feedFully(sink, PcmTestSupport.pcm16Buffer(5000, 1000), 5_000_000L)
        val framesBeforeB = fake.feeds.sumOf { it.frames }
        assertTrue("B 之前应正常出声，frames=$framesBeforeB", framesBeforeB > 0)

        // 跨 B 之后的源输入：旧实现在这里整段丢弃，既不出声也不降级。
        feedFully(sink, PcmTestSupport.pcm16Buffer(6000, 1000), 6_000_000L)
        feedFully(sink, PcmTestSupport.pcm16Buffer(7000, 1000), 7_000_000L)
        feedFully(sink, PcmTestSupport.pcm16Buffer(8000, 1000), 8_000_000L)
        val framesAfter = fake.feeds.sumOf { it.frames }

        assertTrue(
            "跨 B 后必须继续有声（直通）；实际 feeds=" + framesBeforeB + "->" + framesAfter +
                " state=" + controller.engine.state +
                " coveredPrefix=" + controller.coveredFrames,
            framesAfter > framesBeforeB,
        )
        assertEquals("必须只发一次降级 seek 请求", 1L, controller.degradeCount)
        assertEquals("降级目标应回到本轮起点 A=2s", window(2000, 6000).loopStartUs, degradeTargetUs)
        // 直通的内容应是源输入本身（B 之后的帧号 6000/7000/8000），而不是静音。
        val tailFeed = fake.feeds.last { it.frames > 0 }
        assertTrue("直通内容必须来自源输入，lastPts=" + tailFeed.ptsUs, tailFeed.ptsUs >= 6_000_000L)
    }

    @Test
    fun `after the degrade seek back to A the next B crossing replays from A`() {
        val (controller, sink, fake) = rig()
        var degradeTargetUs = -1L
        var seeking = false
        // 模拟主机（PreviewPlayer/协调器）收到降级请求：seek 回本轮起点 A。
        controller.onDegradeRequested = { target ->
            degradeTargetUs = target
            seeking = true
            sink.flush()
            fake.feeds.clear()
            fake.currentPositionUs = target
        }

        // 初始：seek 到 B-1s，ring 前缀为空 -> 跨 B 触发降级 + 直通。
        sink.flush()
        feedFully(sink, PcmTestSupport.pcm16Buffer(5000, 1000), 5_000_000L)
        feedFully(sink, PcmTestSupport.pcm16Buffer(6000, 1000), 6_000_000L)
        assertTrue("必须请求降级 seek", seeking)
        assertEquals("降级目标应为本轮起点 A=2s", window(2000, 6000).loopStartUs, degradeTargetUs)

        // 降级 seek 落地：丢掉旧源在途的尾部音频，主机从 A 重新播 [A,B)。
        fake.feeds.clear()

        // 从 A 重新播 [A,B)，捕获完整前缀。
        for (frame in 2000 until 6000 step 1000) {
            feedFully(sink, PcmTestSupport.pcm16Buffer(frame, 1000), frame * 1000L)
        }
        assertTrue("重新捕获后应完整", controller.isRingComplete)
        assertTrue("第二次跨 B 应进入重放, state=" + controller.engine.state, controller.isReplaying)

        // 回绕后内容来自 A（2000），不是源尾部。
        val wrapFeed = fake.feeds.first { it.ptsUs >= 6_000_000L }
        assertEquals("回绕后第一批样本必须是 A", 2000, firstSampleOf(wrapFeed))
        assertEquals("恢复过程不得再降级", 1L, controller.degradeCount)
    }

    @Test
    fun `complete ring still replays after the same seek and never degrades`() {
        val (controller, sink, fake) = rig()
        // 预填完整环 [A,B)：帧号 2000..5999，行为与生产预填一致。
        val seeded = controller.seedRingRange(
            window = window(2000, 6000),
            startFrame = 0L,
            pcm16 = PcmTestSupport.bytesOf(PcmTestSupport.pcm16Buffer(2000, 4000)),
            sampleRate = 1000,
            channels = 1,
        )
        assertTrue("预填应安装完整环，status=" + seeded.status, seeded.isInstalled)
        var degradeTargetUs = -1L
        controller.onDegradeRequested = { degradeTargetUs = it }

        sink.flush()
        feedFully(sink, PcmTestSupport.pcm16Buffer(5000, 1000), 5_000_000L)
        val framesBeforeB = fake.feeds.sumOf { it.frames }
        feedFully(sink, PcmTestSupport.pcm16Buffer(6000, 1000), 6_000_000L)
        feedFully(sink, PcmTestSupport.pcm16Buffer(7000, 1000), 7_000_000L)
        val framesAfter = fake.feeds.sumOf { it.frames }

        assertTrue("完整环跨 B 必须继续出声", framesAfter > framesBeforeB)
        assertTrue("完整环应进入重放，state=" + controller.engine.state, controller.isReplaying)
        assertEquals("完整环不得触发降级", 0L, controller.degradeCount)
        assertEquals(-1L, degradeTargetUs)
        // 跨 B 后的第一批样本来自环带（A=2000 起），不是源尾部 7000。
        val afterB = fake.feeds.first { it.ptsUs >= 6_000_000L }
        assertEquals("重放内容必须是 A 处样本", 2000, firstSampleOf(afterB))
    }
}
