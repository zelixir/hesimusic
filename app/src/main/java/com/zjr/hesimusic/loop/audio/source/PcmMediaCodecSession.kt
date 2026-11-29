package com.zjr.hesimusic.loop.audio.source

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import com.zjr.hesimusic.loop.analysis.Pcm16Frames
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 真正的会话式 MP3/PCM 解码:一次 configure,按样本序号顺序输出。
 *
 * - readFrames 恰好填满 n 帧(或 EOS),余量留在 residual;
 * - seekToSample 才重置 extractor/codec 并对齐一次;
 * - 不调用任何按 [startUs,endUs] 的区间解码接口。
 */
class PcmMediaCodecSession(
    private val path: String,
    private val expectedSampleRate: Int,
    private val expectedChannels: Int,
    private val logger: (String) -> Unit = {},
) : LoopPcmSession {

    private val lock = Any()
    private var extractor: MediaExtractor? = null
    private var codec: MediaCodec? = null
    private var sampleRate = expectedSampleRate
    private var channels = expectedChannels
    private var bytesPerFrame = expectedChannels * 2

    /** residual 从 [residualFrame] 开始,对应源绝对样本号。 */
    private var residual = ByteArray(0)
    private var residualFrame = 0L
    private var residualOffset = 0
    private var nextFrame = -1L
    private var targetFrame = 0L
    private var inputDone = false
    private var outputDone = false
    private var released = false

    @Synchronized
    override fun readFrames(out: ByteArray, nFrames: Int): Int {
        if (released || nFrames <= 0) return 0
        if (out.size < nFrames * bytesPerFrame) throw IllegalArgumentException("out too small")
        ensureFrames(nFrames)
        val available = (residual.size - residualOffset) / bytesPerFrame
        val got = minOf(nFrames, available)
        if (got <= 0) return 0
        System.arraycopy(residual, residualOffset, out, 0, got * bytesPerFrame)
        residualOffset += got * bytesPerFrame
        targetFrame += got
        // residual 的起始样本随消费前移,否则下一次 append 的连续性检查会误报。
        residualFrame = targetFrame
        if (residualOffset >= residual.size) {
            residual = ByteArray(0)
            residualOffset = 0
        }
        return got
    }

    @Synchronized
    override fun peekFrames(out: ByteArray, nFrames: Int): Int {
        if (released || nFrames <= 0) return 0
        ensureFrames(nFrames)
        val available = (residual.size - residualOffset) / bytesPerFrame
        val got = minOf(nFrames, available)
        if (got > 0) System.arraycopy(residual, residualOffset, out, 0, got * bytesPerFrame)
        return got
    }

    @Synchronized
    override fun seekToSample(sampleIndex: Long) {
        if (released) return
        ensureSession()
        val target = sampleIndex.coerceAtLeast(0L)
        val targetUs = target * 1_000_000L / sampleRate
        val seekUs = (targetUs - SEEK_BACK_US).coerceAtLeast(0L)
        extractor!!.seekTo(seekUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        codec!!.flush()
        residual = ByteArray(0)
        residualOffset = 0
        residualFrame = target
        nextFrame = -1L
        targetFrame = target
        inputDone = false
        outputDone = false
        logger("PcmSession seek sample=" + target + " seekUs=" + seekUs)
    }

    override fun release() {
        synchronized(lock) {
            released = true
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            codec = null
            runCatching { extractor?.release() }
            extractor = null
        }
    }

    private fun ensureFrames(nFrames: Int) {
        while ((residual.size - residualOffset) / bytesPerFrame < nFrames && !outputDone) {
            if (!decodeOneBuffer()) break
        }
    }

    private fun ensureSession() {
        if (codec != null) return
        val ex = MediaExtractor()
        var c: MediaCodec? = null
        try {
            ex.setDataSource(path)
            var track = -1
            var fmt: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    track = i
                    fmt = f
                    break
                }
            }
            if (track < 0 || fmt == null) error("no audio track: $path")
            ex.selectTrack(track)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: error("missing mime")
            c = MediaCodec.createDecoderByType(mime)
            c.configure(fmt, null, null, 0)
            c.start()
            extractor = ex
            codec = c
            sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            bytesPerFrame = channels * 2
            logger("PcmSession open sr=$sampleRate ch=$channels")
        } catch (t: Throwable) {
            runCatching { c?.release() }
            runCatching { ex.release() }
            throw t
        }
    }

    private fun decodeOneBuffer(): Boolean {
        val ex = extractor ?: return false
        val c = codec ?: return false
        val info = MediaCodec.BufferInfo()
        // feed
        if (!inputDone) {
            val inIdx = c.dequeueInputBuffer(TIMEOUT_US)
            if (inIdx >= 0) {
                val inBuf = c.getInputBuffer(inIdx) ?: error("no input buffer")
                val size = ex.readSampleData(inBuf, 0)
                if (size < 0) {
                    c.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputDone = true
                } else {
                    c.queueInputBuffer(inIdx, 0, size, ex.sampleTime, 0)
                    ex.advance()
                }
            }
        }
        while (true) {
            val outIdx = c.dequeueOutputBuffer(info, TIMEOUT_US)
            when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val f = c.outputFormat
                    sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    bytesPerFrame = channels * 2
                }
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> return true
                outIdx >= 0 -> {
                    if (info.size > 0) {
                        val buf = c.getOutputBuffer(outIdx)
                        if (buf != null) {
                            val pcm = ByteArray(info.size)
                            buf.position(info.offset)
                            buf.get(pcm)
                            appendOutput(pcm, info.presentationTimeUs)
                        }
                    }
                    c.releaseOutputBuffer(outIdx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        outputDone = true
                    }
                    return true
                }
            }
        }
    }

    private fun appendOutput(pcm: ByteArray, ptsUs: Long) {
        val frames = pcm.size / bytesPerFrame
        if (frames <= 0) return
        val ptsFrame = Pcm16Frames.frameAtOrAfterUs(ptsUs, sampleRate)
        if (nextFrame < 0L) {
            nextFrame = ptsFrame
        }
        val start = nextFrame
        val end = start + frames
        val want = targetFrame
        if (end <= want) {
            nextFrame = end
            return
        }
        val skip = (want - start).coerceAtLeast(0L).toInt()
        val fromByte = skip * bytesPerFrame
        val kept = pcm.copyOfRange(fromByte, pcm.size)
        // residual 必须从 targetFrame 开始;若 start > target 说明解码落后,报错而不是跳。
        if (start > want) error("session gap start=$start want=$want")
        if (residual.isNotEmpty() && residualFrame + (residual.size / bytesPerFrame) != want) {
            error("session residual not contiguous")
        }
        residual = if (residual.isEmpty()) kept else residual + kept
        residualFrame = want
        nextFrame = end
    }

    companion object {
        private const val TIMEOUT_US = 10_000L
        private const val SEEK_BACK_US = 1_000_000L
    }
}
