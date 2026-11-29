package com.zjr.hesimusic.loop.audio.source

/**
 * [LoopPcmSource] 的会话适配:时间只换算一次到帧边界,之后全按样本序号。
 * 不按任意时间区间调用解码器。
 */
class PcmTimeSource(
    private val session: LoopPcmSession,
    override val frameSamples: Int,
    override val sampleRate: Int,
) : LoopPcmSource {

    private var cursorSample: Long = -1L

    override fun seekTo(timeUs: Long): Long {
        val frame = timeUs.coerceAtLeast(0L) * sampleRate / (1_000_000L * frameSamples)
        val sample = frame * frameSamples
        session.seekToSample(sample)
        cursorSample = sample
        return sample * 1_000_000L / sampleRate
    }

    override fun readAt(timeUs: Long, durUs: Long, out: ByteArray): Int {
        val alignedUs = snapDown(timeUs)
        // 当前 cursor 已落在该帧内时不要重复 seek(seekTo 返回的是整数 us,floor 可能回退一帧)。
        val frameUs = frameSamples * 1_000_000L / sampleRate
        val currentUs = if (cursorSample >= 0L) ptsUsOf(cursorSample) else Long.MIN_VALUE
        if (cursorSample < 0L || timeUs > currentUs + frameUs || timeUs < currentUs) {
            seekTo(alignedUs)
        }
        val wantedSamples = ((durUs.coerceAtLeast(1L) * sampleRate + 999_999L) / 1_000_000L)
        val frames = ((wantedSamples + frameSamples - 1L) / frameSamples).toInt().coerceAtLeast(1)
        val bytes = frames * frameSamples * 2
        require(out.size >= bytes) { "out too small: " + out.size + " < " + bytes }
        val got = session.readFrames(out, frames * frameSamples)
        if (got > 0) cursorSample += got
        return got
    }

    override fun ptsUsOf(sampleIndex: Long): Long =
        sampleIndex * 1_000_000L / sampleRate

    private fun snapDown(timeUs: Long): Long {
        val frame = timeUs.coerceAtLeast(0L) * sampleRate / (1_000_000L * frameSamples)
        return frame * frameSamples * 1_000_000L / sampleRate
    }
}
