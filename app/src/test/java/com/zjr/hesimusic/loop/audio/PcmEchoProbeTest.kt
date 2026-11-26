package com.zjr.hesimusic.loop.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import kotlin.math.PI
import kotlin.math.sin

/**
 * PcmEchoProbe 纯算法单测：证明它能区分
 * 「同一段声音错开 ~100ms 叠加」与「音乐/周期信号自身的自相关」。
 */
class PcmEchoProbeTest {

    private val sampleRate = 8_000

    private fun noise(n: Int, seed: Long = 7L): FloatArray {
        val r = Random(seed)
        return FloatArray(n) { (r.nextGaussian() * 0.2).toFloat() }
    }

    private fun circularShift(src: FloatArray, delay: Int): FloatArray =
        FloatArray(src.size) { src[(it - delay + src.size) % src.size] }

    private fun echoOf(src: FloatArray, delay: Int, gain: Float): FloatArray {
        val shifted = circularShift(src, delay)
        return FloatArray(src.size) { (src[it] + gain * shifted[it]) }
    }

    private fun ratio(r: PcmEchoProbe.EchoReading): Double =
        if (r.corr2x.isNaN() || r.corr2x <= 0.01) 99.0 else r.peak / r.corr2x

    @Test
    fun `two_equal_paths_100ms_peak_near_half_and_ratio_high`() {
        val n = sampleRate * 2
        val reading = PcmEchoProbe.analyzeMono(echoOf(noise(n), sampleRate / 10, 1.0f), sampleRate)
        assertTrue("ready", reading.ready)
        assertEquals("lag≈100ms", 100, reading.lagMs)
        assertTrue("等幅叠加相关峰值理论上界 0.5,实测 ${reading.peak}", reading.peak in 0.40..0.60)
        assertTrue("2d 处应接近 0(不是第二个回声),实测 ${reading.corr2x}", reading.corr2x < 0.15)
        assertTrue("比值应远大于 1.5,实测 ${ratio(reading)}", ratio(reading) >= 1.5)
    }

    @Test
    fun `single_copy_noise_does_not_trigger`() {
        val n = sampleRate * 2
        val reading = PcmEchoProbe.analyzeMono(noise(n), sampleRate)
        assertTrue("ready", reading.ready)
        assertTrue("单路噪声峰值应很低,实测 ${reading.peak}", reading.peak < PcmEchoProbe.ECHO_THRESHOLD)
    }

    @Test
    fun `periodic_signal_with_high_autocorr_is_not_echo`() {
        // 10Hz 正弦:周期正好 100ms,自相关在 100ms 处 ≈1,但 200ms 处也 ≈1。
        val n = sampleRate * 2
        val sine = FloatArray(n) { sin(2.0 * PI * 10.0 * it / sampleRate).toFloat() }
        val reading = PcmEchoProbe.analyzeMono(sine, sampleRate)
        assertTrue("ready", reading.ready)
        assertEquals("lag 100ms", 100, reading.lagMs)
        assertTrue("周期信号峰值自然很高,实测 ${reading.peak}", reading.peak > 0.9)
        assertFalse(
            "纯周期信号 r(2d) 同样高,比值≈1,不能被判成回声: peak=${reading.peak} r2=${reading.corr2x}",
            reading.peak >= PcmEchoProbe.ECHO_THRESHOLD && ratio(reading) >= PcmEchoProbe.ECHO_RATIO_THRESHOLD,
        )
    }

    @Test
    fun `capture_stereo_pcm16_then_snapshot_reports_same_echo`() {
        PcmEchoProbe.resetForTest()
        PcmEchoProbe.enabled = true
        try {
            val n = sampleRate * 2
            val mono = echoOf(noise(n), sampleRate / 10, 1.0f)
            val bb = ByteBuffer.allocate(n * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until n) {
                val s = (mono[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                bb.putShort(s)
                bb.putShort(s)
            }
            bb.flip()
            PcmEchoProbe.capture("test", bb, 0, bb.limit(), sampleRate, 2, 4, pcmFloat = false)
            val map = PcmEchoProbe.snapshot()
            assertEquals("ready", true, map["ready"])
            assertEquals("lag", 100L, (map["lagMs"] as Number).toLong())
            val peak = map["peak"] as Double
            assertTrue("采集链路应保留回声峰值,实测 $peak", peak in 0.40..0.60)
            assertEquals("帧数应等于写入帧数", n.toLong(), (map["frames"] as Number).toLong())
        } finally {
            PcmEchoProbe.enabled = false
            PcmEchoProbe.resetForTest()
        }
    }

    @Test
    fun `whole_pass_repeat_is_caught_by_one_second_correlation`() {
        val n = sampleRate * 2
        val reading = PcmEchoProbe.analyzeMono(echoOf(noise(n), sampleRate, 1.0f), sampleRate)
        assertTrue("ready", reading.ready)
        assertTrue("1 秒前相关应≈0.5,实测 ${reading.corr1s}", reading.corr1s >= 0.40)
        assertTrue("1s 重复应触发 repeatAlert 门槛", reading.corr1s >= PcmEchoProbe.REPEAT_THRESHOLD)
    }
}
