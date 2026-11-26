package com.zjr.hesimusic.loop.audio

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/**
 * issue 00035 接缝层指标单测:验证"接缝剖面"能把用户描述的那几种形态区分开。
 *
 * 用 8kHz 合成信号(减少运行时间):
 * - 干净接缝(噪声连续) → 无回声峰、无 click、接缝相似低;
 * - 接缝后 100ms 处叠了一份同内容 → 回声峰 ≈0.4~0.7 @100ms;
 * - 接缝后第一样本是孤立脉冲 → click 远大于 1.5;
 * - 接缝后 100ms 与接缝前 100ms 完全相同 → wrapSim≈1(接缝把同一段又放一遍);
 * - 重放 PTS 与"应有回跳"差了 100ms → pts 缺口告警。
 */
class SeamJumpMeterTest {

    private val sr = 8000
    private val ch = 2
    private val bpf = ch * 2
    private val preFrames = 2400 // 300ms
    private val postFrames = 6000 // 750ms

    @Before
    fun setUp() {
        SeamJumpMeter.resetForTest()
        SeamJumpMeter.enabled = true
    }

    @After
    fun tearDown() {
        SeamJumpMeter.enabled = false
        SeamJumpMeter.resetForTest()
    }

    @Test
    fun cleanSeamHasNoEchoNoClick() {
        // 真实音乐是"平滑且非周期"的:用低通后的噪声,既有二阶差分量级又不自相关;
        // 白噪声的二阶差分天然很大(不是 click),不能当干净接缝的样本。
        val smooth = smooth(noise(12000, seed = 7), taps = 12)
        feed(smooth, 0, preFrames, ptsUs = 0L, seamAtStart = false)
        feed(smooth, preFrames, postFrames, ptsUs = pts(preFrames), seamAtStart = true)
        val profile = profile()
        assertTrue("clean seam must not echo: " + profile, (profile["echoPeak"] as Double) < SeamJumpMeter.ECHO_THRESHOLD)
        assertTrue("clean seam must not click: " + profile, (profile["clickPost"] as Double) < SeamJumpMeter.CLICK_THRESHOLD)
        assertTrue("clean seam must not look like a replay", (profile["wrapSim"] as Double) < 0.8)
        assertTrue("clean seam reports no alert", (profile["alerts"] as List<*>).isEmpty())
    }

    @Test
    fun sameSoundOffsetBy100msIsFlagged() {
        val noise = noise(14000, seed = 11)
        val delay = sr / 10 // 100ms
        val post = FloatArray(postFrames) { i ->
            val n = preFrames + i
            val base = noise[n]
            val copy = if (n - delay >= 0) noise[n - delay] else 0f
            base + 0.9f * copy
        }
        feed(noise, 0, preFrames, ptsUs = 0L, seamAtStart = false)
        feed(post, 0, postFrames, ptsUs = pts(preFrames), seamAtStart = true)
        val profile = profile()
        val echo = profile["echoPeak"] as Double
        val lag = profile["echoLagMs"] as Int
        assertTrue("echo peak $echo should reach the 0.5 bound", echo >= SeamJumpMeter.ECHO_THRESHOLD)
        assertTrue("echo lag $lag ms should be ~100ms", lag in 96..104)
        assertTrue((profile["alerts"] as List<*>).any { it.toString().startsWith("seamEcho") })
    }

    @Test
    fun isolatedClickAtTheSeamIsFlagged() {
        // 接缝前的段落取"安静、平滑"的内容(候选 #1 落在安静段的那种情形),这样
        // 一个孤立的 0.95 阶跃在 Δ² 上远高于邻域底噪:click 必须在 8 以上被判异常。
        // 反面用 cleanSeamHasNoEchoNoClick(明亮平稳段落)验证不会误报,两个方向都锁住。
        val quiet = smooth(noise(12000, seed = 3), taps = 200)
        val post = FloatArray(postFrames) { i -> if (i == 0) 0.95f else 0f }
        feed(quiet, 0, preFrames, ptsUs = 0L, seamAtStart = false)
        feed(post, 0, postFrames, ptsUs = pts(preFrames), seamAtStart = true)
        val profile = profile()
        val click = maxOf(profile["clickPre"] as Double, profile["clickPost"] as Double)
        // 留一倍余量:孤立阶跃必须明显超过阈值,而不是刚好压线(否则等于把判据放宽)。
        assertTrue(
            "click score $click should exceed 2x ${SeamJumpMeter.CLICK_THRESHOLD}",
            click >= 2.0 * SeamJumpMeter.CLICK_THRESHOLD,
        )
        assertTrue((profile["alerts"] as List<*>).contains("seamClick"))
    }

    @Test
    fun replayingTheSame100msIsFlagged() {
        val noise = noise(12000, seed = 5)
        val sim = sr * SeamJumpMeter.SIM_MS / 1000
        // 接缝后的前 100ms 与接缝前 100ms 完全相同 = 接缝没有前进,又把同一段放了一次。
        val post = FloatArray(postFrames) { i ->
            if (i < sim) noise[preFrames - sim + i] else noise[preFrames + i]
        }
        feed(noise, 0, preFrames, ptsUs = 0L, seamAtStart = false)
        feed(post, 0, postFrames, ptsUs = pts(preFrames), seamAtStart = true)
        val profile = profile()
        val sim0 = profile["wrapSim"] as Double
        assertTrue("wrap similarity $sim0 should be ~1", sim0 >= SeamJumpMeter.WRAP_SIM_THRESHOLD)
        assertTrue((profile["alerts"] as List<*>).contains("seamWrapReplay"))
    }

    @Test
    fun ptsGapOf100msIsFlagged() {
        val noise = noise(12000, seed = 9)
        val loopUs = 190_000_000L // B−A
        feed(noise, 0, preFrames, ptsUs = 190_000_000L, seamAtStart = false, expectedJumpUs = -loopUs)
        // 重放 PTS 比"应回跳到 A"晚了 100ms → 时间轴缺口。
        feed(
            noise, preFrames, postFrames,
            ptsUs = pts(preFrames) + 100_000L,
            seamAtStart = true,
            expectedJumpUs = -loopUs,
        )
        val profile = profile()
        assertEquals("pts gap should be reported in ms", 100L, profile["ptsGapMs"])
        assertTrue((profile["alerts"] as List<*>).contains("seamPtsGap"))
    }

    @Test
    fun disabledMeterRecordsNothing() {
        SeamJumpMeter.enabled = false
        val noise = noise(12000, seed = 1)
        feed(noise, 0, preFrames, ptsUs = 0L, seamAtStart = false)
        feed(noise, preFrames, postFrames, ptsUs = pts(preFrames), seamAtStart = true)
        val snap = SeamJumpMeter.snapshot()
        assertFalse(snap["enabled"] as Boolean)
        SeamJumpMeter.enabled = true
    }

    // ------------------------------------------------------------ helpers

    private fun profile(): Map<*, *> {
        val snap = SeamJumpMeter.snapshot()
        assertTrue("seam must produce a profile: " + snap, snap["ready"] as Boolean)
        return snap["profile"] as Map<*, *>
    }

    private fun pts(frames: Int): Long = frames * 1_000_000L / sr

    private fun feed(
        mono: FloatArray,
        from: Int,
        frames: Int,
        ptsUs: Long,
        seamAtStart: Boolean,
        expectedJumpUs: Long = 0L,
    ) {
        var offset = from
        val end = from + frames
        var first = true
        while (offset < end) {
            val n = minOf(400, end - offset)
            val bytes = ByteArray(n * bpf)
            var p = 0
            for (i in 0 until n) {
                val v = (mono[offset + i].coerceIn(-1f, 1f) * 32767f).toInt()
                for (c in 0 until ch) {
                    bytes[p] = (v and 0xff).toByte()
                    bytes[p + 1] = ((v shr 8) and 0xff).toByte()
                    p += 2
                }
            }
            SeamJumpMeter.onBytes(
                key = "test",
                data = bytes,
                frames = n,
                sampleRate = sr,
                channels = ch,
                bytesPerFrame = bpf,
                ptsUs = ptsUs + (offset - from) * 1_000_000L / sr,
                source = "test",
                expectedJumpUs = expectedJumpUs,
                seamAtStart = seamAtStart && first,
                seamAtEnd = false,
            )
            first = false
            offset += n
        }
    }

    private fun smooth(src: FloatArray, taps: Int): FloatArray {
        val out = FloatArray(src.size)
        var acc = 0f
        for (i in src.indices) {
            acc += src[i]
            if (i >= taps) acc -= src[i - taps]
            out[i] = acc / taps
        }
        return out
    }

    private fun noise(size: Int, seed: Int): FloatArray {
        val rnd = java.util.Random(seed.toLong())
        return FloatArray(size) { (rnd.nextFloat() * 2f - 1f) * 0.5f }
    }

    @Suppress("unused")
    private fun tone(size: Int, hz: Double): FloatArray =
        FloatArray(size) { 0.5f * sin(2.0 * PI * hz * it / sr).toFloat() }
}
