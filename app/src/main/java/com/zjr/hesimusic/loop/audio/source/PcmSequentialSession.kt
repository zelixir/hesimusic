package com.zjr.hesimusic.loop.audio.source

/**
 * 基于常驻解码器的会话实现:对上层只暴露 readFrames/seekToSample。
 * 内部仍复用 [PcmResidentRangeProvider] 的顺序续解与帧对齐,但不再由块层拼区间。
 */
class PcmSequentialSession(
    private val provider: PcmResidentRangeProvider,
    private val sampleRate: Int,
    private val channels: Int,
) : LoopPcmSession {

    @Volatile
    private var positionFrame: Long = 0L

    override fun readFrames(out: ByteArray, nFrames: Int): Int {
        if (nFrames <= 0) return 0
        val bytesPerFrame = channels * 2
        require(out.size >= nFrames * bytesPerFrame) { "out too small" }
        val startUs = positionFrame * 1_000_000L / sampleRate
        val endUs = (positionFrame + nFrames) * 1_000_000L / sampleRate
        val seg = provider.decode(startUs, endUs)
        val got = minOf(nFrames.toLong(), seg.frames).toInt()
        if (got <= 0) return 0
        System.arraycopy(seg.data, 0, out, 0, got * bytesPerFrame)
        positionFrame += got
        return got
    }

    override fun peekFrames(out: ByteArray, nFrames: Int): Int {
        // 简单实现:先读再回退 provider 位置;仅 debug/Peek 使用。
        val before = positionFrame
        val got = readFrames(out, nFrames)
        positionFrame = before
        provider.seekToSample(before)
        return got
    }

    override fun seekToSample(sampleIndex: Long) {
        val target = sampleIndex.coerceAtLeast(0L)
        provider.seekToSample(target)
        positionFrame = target
    }

    override fun release() {
        provider.release()
    }
}
