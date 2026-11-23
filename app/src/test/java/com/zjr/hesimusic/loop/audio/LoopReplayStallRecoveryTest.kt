package com.zjr.hesimusic.loop.audio

import com.zjr.hesimusic.loop.LoopWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/**
 * 00032 真机：完整循环 M3′ 在 B 后重放时，delegate（DefaultAudioSink/AudioTrack）短时背压
 * 被旧实现当成"卡死"（20 次零消费 ≈ 100ms）→ 放弃重放并丢掉 delegate 仍持有的输入
 * ByteBuffer → 下一段源输入触发 DefaultAudioSink 的 inputBuffer 断言 → ExoPlaybackException。
 *
 * 本测试锁住两条新契约：
 * 1. **短时背压不得放弃重放**（判定按墙钟，不按调用次数）；
 * 2. **真卡死时**：先 flush delegate 释放它持有的 buffer，再转直通 + 发一次降级 seek，
 *    后续源输入可以正常喂给 delegate（用 strictInputBufferContract 模拟真实断言）。
 */
class LoopReplayStallRecoveryTest {

    private fun window(aMs: Long, bMs: Long): LoopWindow =
        LoopWindow(songId = 1L, loopStartUs = aMs * 1000L, loopEndUs = bMs * 1000L)

    private fun rig(): Triple<LoopAudioController, LoopAudioSink, FakeAudioSink> {
        val controller = LoopAudioController()
        controller.preallocDispatcher = { it.run() }
        controller.degradeDispatcher = { it.run() }
        val fake = FakeAudioSink()
        val sink = LoopAudioSink(controller, fake)
        sink.configure(PcmTestSupport.format(), 4096, null)
        sink.play()
        controller.window = window(0, 100)
        // 预填完整环 [0,100)：M3′ 一旦跨 B 就进 REPLAYING。
        val seeded = controller.seedRingRange(
            window = window(0, 100),
            startFrame = 0L,
            pcm16 = PcmTestSupport.bytesOf(PcmTestSupport.pcm16Buffer(0, 100)),
            sampleRate = 1000,
            channels = 1,
        )
        assertTrue("预填应安装完整环，status=" + seeded.status, seeded.isInstalled)
        return Triple(controller, sink, fake)
    }

    private fun feedFully(sink: LoopAudioSink, buffer: ByteBuffer, ptsUs: Long) {
        var guard = 0
        while (guard++ < 20_000) {
            if (sink.handleBuffer(buffer, ptsUs, 1)) return
        }
        throw AssertionError("输入在 20000 次重试内仍未消费完")
    }

    private fun enterReplay(sink: LoopAudioSink, controller: LoopAudioController) {
        // 源输入恰好结束在 B：forward 后进入重放（不经过覆盖耗尽）。
        feedFully(sink, PcmTestSupport.pcm16Buffer(0, 100), 0L)
        assertEquals(
            "应进入重放，state=" + controller.engine.state,
            LoopPcmEngine.State.REPLAYING,
            controller.engine.state,
        )
    }

    @Test
    fun `transient backpressure below the wall clock threshold must not abandon replay`() {
        val (controller, sink, fake) = rig()
        enterReplay(sink, controller)
        var degradeTargetUs = -1L
        controller.onDegradeRequested = { degradeTargetUs = it }

        // delegate 暂时写不进去（AudioTrack 满）。旧实现 20 次即放弃；新实现只看墙钟。
        fake.maxFramesPerCall = 0
        sink.stuckReplayTimeoutNanos = 10_000_000_000L
        sink.maxStuckReplayWrites = 100_000
        repeat(60) { sink.getCurrentPositionUs(false) }

        assertEquals(
            "短时背压不得退出重放",
            LoopPcmEngine.State.REPLAYING,
            controller.engine.state,
        )
        assertEquals("短时背压不得触发降级", 0L, controller.degradeCount)
        assertEquals(-1L, degradeTargetUs)

        // 背压消失后必须立即继续出声，且仍是同一次重放会话。
        fake.maxFramesPerCall = Int.MAX_VALUE
        val before = fake.feeds.sumOf { it.frames }
        sink.getCurrentPositionUs(false)
        assertTrue(
            "背压解除后应继续写出音频：before=" + before + " after=" + fake.feeds.sumOf { it.frames },
            fake.feeds.sumOf { it.frames } > before,
        )
        assertEquals(LoopPcmEngine.State.REPLAYING, controller.engine.state)
    }

    /**
     * 00032 残留（预填期间）：预填线程 seedRingRange 可以把引擎从 CAPTURING 切到 REPLAYING，
     * 而音频线程此刻**仍持有**一段没喂完的源输入（pendingInput，delegate 手里是源 buffer）。
     * 如果位置查询触发的 pump 直接把重放 chunk 交给 delegate，就会撞
     * DefaultAudioSink.inputBuffer 断言（真机 writeFail=1）。本测试锁住修复：
     * 源输入吃完之前绝不写重放。
     */
    @Test
    fun `prefill switching to replay while a source buffer is pending must not violate the delegate contract`() {
        val controller = LoopAudioController()
        controller.preallocDispatcher = { it.run() }
        controller.degradeDispatcher = { it.run() }
        val fake = FakeAudioSink()
        fake.strictInputBufferContract = true
        val sink = LoopAudioSink(controller, fake)
        sink.configure(PcmTestSupport.format(), 4096, null)
        sink.play()
        controller.window = window(0, 100)

        // delegate 每次只吃 4 帧：源输入留在 pendingInput，delegate 仍持有该 buffer。
        fake.maxFramesPerCall = 4
        val src = PcmTestSupport.pcm16Buffer(0, 20)
        assertFalse("源输入应只被部分消费", sink.handleBuffer(src, 0L, 1))
        assertTrue("delegate 应持有未喂完的源 buffer", fake.hasHeldInputBuffer)
        val flushesBefore = fake.flushCalls

        // 预填线程补齐前缀（已捕获 [0,20)，从 20 追加到 100）-> 引擎按当前相位切到
        // REPLAYING（此时源输入仍是 pending）。
        val seeded = controller.seedRingRange(
            window = window(0, 100),
            startFrame = 20L,
            pcm16 = PcmTestSupport.bytesOf(PcmTestSupport.pcm16Buffer(20, 80)),
            sampleRate = 1000,
            channels = 1,
        )
        assertTrue("预填应安装，status=" + seeded.status, seeded.isInstalled)
        assertEquals(
            "预填完成后应按输入 PTS 相位进入重放",
            LoopPcmEngine.State.REPLAYING,
            controller.engine.state,
        )

        // 位置查询会 pump：此时 delegate 仍持有源 buffer，不得写重放 chunk。
        sink.getCurrentPositionUs(false)
        assertEquals(
            "不得因 inputBuffer 断言触发重放写失败",
            0L,
            controller.engine.replayFailureCount,
        )
        assertEquals("不应需要 flush 恢复", flushesBefore, fake.flushCalls)

        // renderer 继续重传同一个源 buffer 直到吃完；之后重放才能开始写。
        var guard = 0
        while (guard++ < 100 && fake.hasHeldInputBuffer) {
            sink.handleBuffer(src, 0L, 1)
        }
        assertFalse("源输入应已吃完", fake.hasHeldInputBuffer)
        fake.maxFramesPerCall = Int.MAX_VALUE
        val before = fake.feeds.sumOf { it.frames }
        sink.getCurrentPositionUs(false)
        assertTrue(
            "源输入吃完后重放应继续输出",
            fake.feeds.sumOf { it.frames } > before,
        )
        assertEquals(0L, controller.engine.replayFailureCount)
    }

    @Test
    fun `real stall releases the delegate buffer and falls back to passthrough with one degrade`() {
        val (controller, sink, fake) = rig()
        enterReplay(sink, controller)
        fake.strictInputBufferContract = true
        var degradeTargetUs = -1L
        controller.onDegradeRequested = { degradeTargetUs = it }

        // delegate 永久写不进去：1ms 即判真卡死（墙钟阈值在测试里缩短）。
        fake.maxFramesPerCall = 0
        sink.stuckReplayTimeoutNanos = 1_000_000L
        sink.maxStuckReplayWrites = 100_000
        val playCallsBefore = fake.playCalls
        val deadline = System.currentTimeMillis() + 2_000L
        while (controller.engine.state == LoopPcmEngine.State.REPLAYING &&
            System.currentTimeMillis() < deadline
        ) {
            sink.getCurrentPositionUs(false)
            Thread.sleep(2L)
        }

        assertEquals("真卡死应退出重放到捕获/直通", LoopPcmEngine.State.CAPTURING, controller.engine.state)
        assertEquals("必须请求一次降级 seek", 1L, controller.degradeCount)
        // 目标 = 当前轮起点 - 250ms 预卷（现有降级口径，禁止跳进前奏），必须有效。
        assertTrue("降级目标应有效，实际=" + degradeTargetUs, degradeTargetUs >= 0L)
        assertTrue("必须先 flush delegate 释放它持有的 buffer", fake.flushCalls > 0)
        assertTrue(
            "flush 后要恢复播放意图（否则直通数据只进不出）",
            fake.playCalls > playCallsBefore,
        )

        // 真机崩溃路径复现：恢复后 delegate 恢复接收，另一段源输入进入 delegate。
        // 旧实现这里因 delegate 仍持有上一个 buffer 而抛 inputBuffer contract violation
        // -> ExoPlaybackException；现在必须先 flush 释放，再正常直通。
        fake.maxFramesPerCall = Int.MAX_VALUE
        feedFully(sink, PcmTestSupport.pcm16Buffer(110, 10), 110_000L)
        assertTrue("恢复后源输入必须能继续喂给 delegate", fake.feeds.isNotEmpty())
        assertEquals("不应再请求第二次降级（每次 flush 后只武装一次）", 1L, controller.degradeCount)
    }
}
