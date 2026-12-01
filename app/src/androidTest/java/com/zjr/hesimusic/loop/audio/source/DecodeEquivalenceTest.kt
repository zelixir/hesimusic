package com.zjr.hesimusic.loop.audio.source

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.zjr.hesimusic.loop.analysis.PcmDecoder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * 解码层等价性(设备/Instrumentation):
 * 参照 = PcmDecoder 一次性完整解码;被测 = PcmMediaCodecSession.readFrames。
 * 使用真实 mp3;文件不存在时 skip,避免 CI 假绿。
 */
@RunWith(AndroidJUnit4::class)
class DecodeEquivalenceTest {

    private fun probeFile(): File {
        val args = InstrumentationRegistry.getArguments()
        val path = args.getString("pcmProbeFile") ?: "/sdcard/Music/probe-prbs.mp3"
        return File(path)
    }

    @Test
    fun sessionBlocksEqualFullDecode() {
        val file = probeFile()
        assumeTrue("put a real mp3 at /sdcard/Music/probe-prbs.mp3", file.isFile)
        // PcmDecoder 需要 Context(MediaExtractor content: URI 用);这里用 targetContext。
        val decoder = PcmDecoder(InstrumentationRegistry.getInstrumentation().targetContext)
        val full = runBlocking { decoder.decodePcm16Range(file.absolutePath, 0L, 180_000_000L) }
        val session = PcmMediaCodecSession(file.absolutePath, full.sampleRate, full.channels)
        try {
            session.seekToSample(0L)
            val blockFrames = 1024
            var sampleIndex = 0L
            while (sampleIndex + blockFrames <= full.frames) {
                val out = ByteArray(blockFrames * full.channels * 2)
                val got = session.readFrames(out, blockFrames)
                assertEquals("short read at " + sampleIndex, blockFrames, got)
                val refOffset = (sampleIndex * full.channels * 2).toInt()
                for (i in 0 until blockFrames * full.channels * 2) {
                    if (out[i] != full.data[refOffset + i]) {
                        throw AssertionError(
                            "byte mismatch sample=" + sampleIndex + " byte=" + i +
                                " got=" + out[i] + " want=" + full.data[refOffset + i],
                        )
                    }
                }
                sampleIndex += blockFrames
            }
            assertTrue(sampleIndex > 0)
        } finally {
            session.release()
        }
    }
}
