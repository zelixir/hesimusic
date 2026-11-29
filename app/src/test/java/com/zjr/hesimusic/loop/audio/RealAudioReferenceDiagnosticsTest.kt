package com.zjr.hesimusic.loop.audio

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 校验 P0 契约断言的**失败定位能力**本身：一旦逐字节比较失败，
 * 报文必须给出第一个不同字节的字节号、帧号、样本号与两侧上下文。
 */
class RealAudioReferenceDiagnosticsTest {

    @Test
    fun mismatchMessageLocalizesFirstDifferingByte() {
        val expected = byteArrayOf(0, 0, 1, 0, 2, 0)
        val actual = byteArrayOf(0, 0, 1, 0, 9, 0)
        val error = try {
            RealAudioReference.assertBytesIdentical(expected, actual, "diag", bytesPerFrame = 2)
            null
        } catch (e: AssertionError) {
            e
        }
        assertNotNull("不一致的字节必须断言失败", error)
        val message = error!!.message ?: ""
        assertTrue("必须给出第几个字节: " + message, message.contains("first differing byte = 4"))
        assertTrue("必须给出帧号: " + message, message.contains("frame=2"))
        assertTrue("必须给出样本号: " + message, message.contains("sample=2"))
        assertTrue("必须给出期望样本值: " + message, message.contains("expectedSample=2"))
        assertTrue("必须给出实际样本值: " + message, message.contains("actualSample=9"))
        assertTrue("必须给出两侧上下文: " + message, message.contains("expected[0..6]"))
    }

    @Test
    fun identicalBytesPassWithoutReporting() {
        val data = byteArrayOf(1, 2, 3, 4)
        RealAudioReference.assertBytesIdentical(data, data.copyOf(), "identical", bytesPerFrame = 2)
    }
}
