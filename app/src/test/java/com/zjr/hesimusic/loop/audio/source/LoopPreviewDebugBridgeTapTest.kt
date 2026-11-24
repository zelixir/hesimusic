package com.zjr.hesimusic.loop.audio.source

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.File

/**
 * issue 00035:预览 SOURCE tap 的"先开 tap / 后建源"时序。
 *
 * 现场问题:POST /debug/tap 只调用已注册的 sink,而 SOURCE 播放器可能是之后才创建
 * (或引擎切换重建)的,于是新源永远收不到 tap,文件一直 0 字节。桥必须记住当前
 * tap 文件,并在 registerTap 时补发。
 */
class LoopPreviewDebugBridgeTapTest {

    @After
    fun tearDown() {
        LoopPreviewDebugBridge.setTap(null)
        LoopPreviewDebugBridge.registerTap(null)
        LoopPreviewDebugBridge.release()
    }

    @Test
    fun tapSetBeforeSourceCreationIsAppliedOnRegister() {
        val file = File("tap-before-source.wav")
        LoopPreviewDebugBridge.setTap(file)
        assertSame(file, LoopPreviewDebugBridge.currentTapFile())

        var applied: File? = null
        LoopPreviewDebugBridge.registerTap { applied = it }

        assertSame("先开 tap、后建 SOURCE:新源注册时必须补挂", file, applied)
    }

    @Test
    fun tapSetAfterRegisterIsAppliedImmediately() {
        var applied: File? = null
        LoopPreviewDebugBridge.registerTap { applied = it }
        assertNull("没有 tap 时注册不应塞入旧文件", applied)

        val file = File("tap-after-register.wav")
        LoopPreviewDebugBridge.setTap(file)

        assertSame(file, applied)
    }

    @Test
    fun engineSwitchReleaseKeepsTapForTheRebuiltSource() {
        val file = File("tap-across-engine-switch.wav")
        LoopPreviewDebugBridge.registerTap { }
        LoopPreviewDebugBridge.setTap(file)

        // 切换引擎:旧播放器释放,回调被清空;tap 意图必须保留。
        LoopPreviewDebugBridge.release()
        assertNull("旧注册已失效", LoopPreviewDebugBridge.tapSink)

        var applied: File? = null
        LoopPreviewDebugBridge.registerTap { applied = it }
        assertSame("重建后的 SOURCE 要自动续上同一个 tap 文件", file, applied)
        assertSame(file, LoopPreviewDebugBridge.currentTapFile())
    }

    @Test
    fun turningTapOffPropagatesToCurrentSource() {
        var applied: File? = File("sentinel.wav")
        LoopPreviewDebugBridge.registerTap { applied = it }

        LoopPreviewDebugBridge.setTap(null)
        assertNull(applied)
        assertNull(LoopPreviewDebugBridge.currentTapFile())
    }
}
