package com.zjr.hesimusic.loop.audio.source

/** 生产回退路:常驻顺序解码器 → 定长包(帧)供给 [FrameSessionCore]。 */
class PcmResidentFrameSource(
    private val provider: PcmResidentRangeProvider,
    override val sampleRate: Int,
    override val channels: Int,
    override val frameSamples: Int = 1152,
) : FrameSource {

    private var nextSample: Long = 0L

    override fun seekToFrame(frameIndex: Long) {
        val sample = frameIndex.coerceAtLeast(0L) * frameSamples
        provider.seekToSample(sample)
        nextSample = sample
    }

    override fun readFrame(): ByteArray? {
        val start = nextSample
        val startUs = start * 1_000_000L / sampleRate
        val endUs = (start + frameSamples) * 1_000_000L / sampleRate
        val seg = provider.decode(startUs, endUs)
        if (seg.frames <= 0L) return null
        nextSample += seg.frames
        return seg.data
    }
}
