package com.zjr.hesimusic.loop.audio

import com.zjr.hesimusic.loop.analysis.Pcm16Frames
import com.zjr.hesimusic.loop.analysis.Pcm16Segment
import com.zjr.hesimusic.loop.audio.source.PcmRangeProvider
import com.zjr.hesimusic.loop.audio.source.PcmShortRangeProvider
import org.junit.Assert
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * P0 契约测试共用的“真实音频参照物”。
 *
 * 参照物 = 仓库内真实 WAV 样本 app/src/test/resources/loop-integration/tone-8000-mono.wav
 * （8000 Hz / mono / PCM16 / 8000 帧 / 16044 字节；来源见资源目录与既有 RobolectricLoopPipelineTest 用法。
 * JVM 无 MediaCodec，WAV 的 PCM 就是“一次性完整解码”的真值）。
 *
 * 关键口径：
 * - [Wav.bytes] 是**绝对帧号**切片，越界即抛异常（参照物不允许被静默补零）；
 * - [WavRangeProvider] 按声明采样率把 us 换算成帧，再取真实 PCM；可注入“编码样本早于容器时长”
 *   与“某块解码失败”，用来测短读与失败路径；
 * - [assertBytesIdentical] 失败时给出**第几个字节、第几帧、第几个样本**与上下文十六进制，
 *   满足“失败项要有唯一定位能力”的要求。
 */
object RealAudioReference {

    const val RESOURCE: String = "/loop-integration/tone-8000-mono.wav"

    class Wav(
        val sampleRate: Int,
        val channels: Int,
        val pcm: ByteArray,
        val frames: Int,
    ) {
        val bytesPerFrame: Int get() = channels * 2

        /** 绝对帧 [startFrame, startFrame+frames) 的真实 PCM 字节。 */
        fun bytes(startFrame: Long, frames: Int): ByteArray {
            require(frames >= 0) { "frames must be >= 0" }
            val from = startFrame * bytesPerFrame
            val to = from + frames.toLong() * bytesPerFrame
            require(startFrame >= 0L && to <= pcm.size) {
                "reference range out of bounds: frame=" + startFrame + " frames=" + frames +
                    " bytes=" + from + ".." + to + " total=" + pcm.size
            }
            return pcm.copyOfRange(from.toInt(), to.toInt())
        }

        /** 环内绝对帧 [startFrame, endFrameExclusive) 的帧数。 */
        fun framesBetween(startFrame: Long, endFrameExclusive: Long): Int =
            (endFrameExclusive - startFrame).toInt()
    }

    fun load(): Wav {
        val raw = RealAudioReference::class.java.getResourceAsStream(RESOURCE)?.use { it.readBytes() }
            ?: error("missing real audio fixture: " + RESOURCE)
        require(raw.size >= 44 && String(raw, 0, 4) == "RIFF" && String(raw, 8, 4) == "WAVE") {
            "not a RIFF/WAVE fixture"
        }
        var pos = 12
        var sampleRate = 0
        var channels = 0
        var bits = 0
        var dataOffset = -1
        var dataSize = 0
        while (pos + 8 <= raw.size) {
            val id = String(raw, pos, 4)
            val size = le32(raw, pos + 4)
            val body = pos + 8
            when (id) {
                "fmt " -> {
                    val format = le16(raw, body)
                    channels = le16(raw, body + 2)
                    sampleRate = le32(raw, body + 4)
                    bits = le16(raw, body + 14)
                    require(format == 1 && bits == 16) {
                        "fixture must be PCM16: format=" + format + " bits=" + bits
                    }
                }
                "data" -> {
                    dataOffset = body
                    dataSize = minOf(size, raw.size - body)
                }
            }
            pos = body + size + (size and 1)
        }
        require(dataOffset >= 0 && sampleRate > 0 && channels > 0) { "incomplete WAV fixture" }
        val frames = dataSize / (channels * 2)
        val pcm = raw.copyOfRange(dataOffset, dataOffset + frames * channels * 2)
        return Wav(sampleRate, channels, pcm, frames)
    }

    /**
     * 以真实 WAV PCM 为后端的 [PcmRangeProvider]。
     *
     * @param declaredSampleRate 对外声明的采样率（帧网格按它换算；改变它只改变“帧/秒”的解释，
     *   PCM 字节仍是真实音频，用来构造多块窗口与块淘汰，而不需要第二个样本文件）。
     * @param validFrames 真实可用帧数（< [Wav.frames] 时模拟“容器时长晚于最后一个编码样本”）。
     * @param failOnStartFrames 这些绝对起始帧的 decode 调用抛异常（失败路径注入）。
     */
    class WavRangeProvider(
        private val wav: Wav,
        val declaredSampleRate: Int = wav.sampleRate,
        private val validFrames: Long = wav.frames.toLong(),
        private val failOnStartFrames: Set<Long> = emptySet(),
    ) : PcmShortRangeProvider {

        var decodeCalls: Int = 0
            private set
        val calls: MutableList<Pair<Long, Long>> = ArrayList()
        val decodedStartFrames: MutableList<Long> = ArrayList()

        override fun decode(startUs: Long, endUs: Long): Pcm16Segment {
            val startFrame = Pcm16Frames.frameAtOrAfterUs(startUs, declaredSampleRate)
            val endFrame = Pcm16Frames.frameAtOrAfterUs(endUs, declaredSampleRate)
            record(startFrame)
            if (endFrame > validFrames) {
                throw IllegalStateException(
                    "decode past real end: startFrame=" + startFrame +
                        " endFrame=" + endFrame + " validFrames=" + validFrames,
                )
            }
            return segment(startFrame, (endFrame - startFrame).toInt())
        }

        override fun decodeAllowShort(startUs: Long, endUs: Long): Pcm16Segment {
            val startFrame = Pcm16Frames.frameAtOrAfterUs(startUs, declaredSampleRate)
            val endFrame = Pcm16Frames.frameAtOrAfterUs(endUs, declaredSampleRate)
            record(startFrame)
            val effEnd = minOf(endFrame, validFrames)
            val frames = (effEnd - startFrame).coerceAtLeast(0L).toInt()
            return segment(startFrame, frames)
        }

        private fun record(startFrame: Long) {
            decodeCalls += 1
            decodedStartFrames += startFrame
            if (startFrame in failOnStartFrames) {
                throw IllegalStateException("injected decode failure at startFrame=" + startFrame)
            }
        }

        private fun segment(startFrame: Long, frames: Int): Pcm16Segment {
            require(startFrame >= 0L && frames >= 0) {
                "negative segment: start=" + startFrame + " frames=" + frames
            }
            require(startFrame + frames <= wav.frames.toLong()) {
                "fixture range past file: start=" + startFrame + " frames=" + frames +
                    " file=" + wav.frames
            }
            return Pcm16Segment(
                data = wav.bytes(startFrame, frames),
                sampleRate = declaredSampleRate,
                channels = wav.channels,
                frames = frames.toLong(),
            )
        }

        /** 参照：从绝对帧 [frame] 起连续 [frames] 帧的真实字节（不取模）。 */
        fun referenceBytes(frame: Long, frames: Int): ByteArray = wav.bytes(frame, frames)
    }

    /** 旧一次性 provider 形态（无 allowShort）：越界抛异常，用于对照与失败注入。 */
    class StrictWavRangeProvider(
        private val wav: Wav,
        private val declaredSampleRate: Int = wav.sampleRate,
        private val validFrames: Long = wav.frames.toLong(),
        private val failOnStartFrames: Set<Long> = emptySet(),
    ) : PcmRangeProvider {
        var decodeCalls: Int = 0
            private set

        override fun decode(startUs: Long, endUs: Long): Pcm16Segment {
            val startFrame = Pcm16Frames.frameAtOrAfterUs(startUs, declaredSampleRate)
            val endFrame = Pcm16Frames.frameAtOrAfterUs(endUs, declaredSampleRate)
            decodeCalls += 1
            if (startFrame in failOnStartFrames) {
                throw IllegalStateException("injected decode failure at startFrame=" + startFrame)
            }
            if (endFrame > validFrames) {
                throw IllegalStateException(
                    "decode past real end: startFrame=" + startFrame + " endFrame=" + endFrame,
                )
            }
            val frames = (endFrame - startFrame).toInt()
            return Pcm16Segment(
                data = wav.bytes(startFrame, frames),
                sampleRate = declaredSampleRate,
                channels = wav.channels,
                frames = frames.toLong(),
            )
        }
    }

    /**
     * 逐字节断言；失败信息里给出第一个不同字节的字节号/帧号/样本号与上下文。
     */
    fun assertBytesIdentical(
        expected: ByteArray,
        actual: ByteArray,
        label: String,
        bytesPerFrame: Int,
    ) {
        if (expected.contentEquals(actual)) return
        val limit = minOf(expected.size, actual.size)
        var i = 0
        while (i < limit && expected[i] == actual[i]) i++
        val frame = i / bytesPerFrame
        val sample = i / 2
        val ctxFrom = (i - 8).coerceAtLeast(0)
        val ctxTo = minOf(limit, i + 8)
        val expectedSample = if (i / 2 * 2 + 1 < expected.size) {
            sampleAt(expected, i / 2 * 2)
        } else {
            null
        }
        val actualSample = if (i / 2 * 2 + 1 < actual.size) {
            sampleAt(actual, i / 2 * 2)
        } else {
            null
        }
        Assert.fail(
            label + ": first differing byte = " + i +
                " (frame=" + frame + ", sample=" + sample + ")" +
                "; expectedSize=" + expected.size + " actualSize=" + actual.size +
                "; expectedSample=" + expectedSample + " actualSample=" + actualSample +
                "\n  expected[" + ctxFrom + ".." + ctxTo + "]=" +
                expected.copyOfRange(ctxFrom, ctxTo).toHex() +
                "\n  actual  [" + ctxFrom + ".." + ctxTo + "]=" +
                actual.copyOfRange(ctxFrom, ctxTo).toHex(),
        )
    }

    fun sampleAt(data: ByteArray, byteOffset: Int): Int {
        require(byteOffset >= 0 && byteOffset + 1 < data.size) { "sample out of range: " + byteOffset }
        return (data[byteOffset].toInt() and 0xff) or ((data[byteOffset + 1].toInt() and 0xff) shl 8)
    }

    private fun ByteArray.toHex(): String =
        joinToString(" ") { String.format("%02x", it.toInt() and 0xff) }

    private fun le16(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8)

    private fun le32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xff) or
            ((b[o + 1].toInt() and 0xff) shl 8) or
            ((b[o + 2].toInt() and 0xff) shl 16) or
            ((b[o + 3].toInt() and 0xff) shl 24)
}
