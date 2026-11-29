package com.zjr.hesimusic.loop.audio.source

/** 可变帧/固定帧解码器的纯样本接口:一次返回一个完整包。 */
interface FrameSource {
    val frameSamples: Int
    val sampleRate: Int
    val channels: Int
    /** 只允许落在包边界。 */
    fun seekToFrame(frameIndex: Long)
    /** 返回整包 PCM;EOS 返回 null。 */
    fun readFrame(): ByteArray?
}

/**
 * 会话对齐核心(纯 JVM):所有 seek 先落到包边界,之后只按样本序号消费;
 * residual 保存上一包余量,跨包/跨回绕不丢不重。
 */
class FrameSessionCore(private val source: FrameSource) : LoopPcmSession {
    private val bpf = source.channels * 2
    private var cursor = 0L
    private var pending = ByteArray(0)
    private var pendingOffset = 0

    override fun readFrames(out: ByteArray, nFrames: Int): Int {
        if (nFrames <= 0) return 0
        ensure(nFrames)
        val got = minOf(nFrames, (pending.size - pendingOffset) / bpf)
        if (got <= 0) return 0
        System.arraycopy(pending, pendingOffset, out, 0, got * bpf)
        pendingOffset += got * bpf
        cursor += got
        return got
    }

    override fun peekFrames(out: ByteArray, nFrames: Int): Int {
        if (nFrames <= 0) return 0
        ensure(nFrames)
        val got = minOf(nFrames, (pending.size - pendingOffset) / bpf)
        if (got > 0) System.arraycopy(pending, pendingOffset, out, 0, got * bpf)
        return got
    }

    override fun seekToSample(sampleIndex: Long) {
        val target = sampleIndex.coerceAtLeast(0L)
        val frame = target / source.frameSamples
        source.seekToFrame(frame)
        cursor = frame * source.frameSamples
        pending = ByteArray(0)
        pendingOffset = 0
        // 丢弃目标之前的包内样本。
        val skip = (target - cursor).toInt()
        if (skip > 0) {
            ensure(skip)
            pendingOffset += skip * bpf
            cursor = target
        }
    }

    override fun release() {}

    private fun ensure(nFrames: Int) {
        while ((pending.size - pendingOffset) / bpf < nFrames) {
            val frame = source.readFrame() ?: break
            if (frame.isEmpty()) break
            pending = if (pendingOffset >= pending.size) frame else pending.copyOfRange(pendingOffset, pending.size) + frame
            pendingOffset = 0
        }
    }
}
