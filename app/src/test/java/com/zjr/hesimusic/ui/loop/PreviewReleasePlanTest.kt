package com.zjr.hesimusic.ui.loop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * issue 00035:释放顺序必须是 stop → flush → reset → release → sink.release。
 *
 * flush/reset 在 release 之前,才能丢弃未播缓冲、避免旧 AudioTrack 播完(1~2.5s)后
 * 与新预览叠加;任何一步异常都不能让后面的释放被跳过。
 */
class PreviewReleasePlanTest {

    @Test
    fun flushAndResetHappenBeforeRelease() {
        val order = mutableListOf<String>()
        PreviewReleasePlan.release(
            stopPlayer = { order += "stop" },
            flushSink = { order += "flush" },
            resetSink = { order += "reset" },
            releasePlayer = { order += "releasePlayer" },
            releaseSink = { order += "releaseSink" },
        )
        assertEquals(
            listOf("stop", "flush", "reset", "releasePlayer", "releaseSink"),
            order,
        )
        assertTrue("flush 必须在 releasePlayer 之前", order.indexOf("flush") < order.indexOf("releasePlayer"))
        assertTrue("reset 必须在 releasePlayer 之前", order.indexOf("reset") < order.indexOf("releasePlayer"))
    }

    @Test
    fun throwingStopDoesNotSkipFlushOrRelease() {
        val order = mutableListOf<String>()
        PreviewReleasePlan.release(
            stopPlayer = {
                order += "stop"
                throw IllegalStateException("stop failed")
            },
            flushSink = { order += "flush" },
            resetSink = { order += "reset" },
            releasePlayer = { order += "releasePlayer" },
            releaseSink = { order += "releaseSink" },
        )
        assertEquals(listOf("stop", "flush", "reset", "releasePlayer", "releaseSink"), order)
    }

    @Test
    fun throwingFlushDoesNotSkipResetOrRelease() {
        val order = mutableListOf<String>()
        PreviewReleasePlan.release(
            stopPlayer = { order += "stop" },
            flushSink = {
                order += "flush"
                throw IllegalStateException("flush failed")
            },
            resetSink = { order += "reset" },
            releasePlayer = { order += "releasePlayer" },
            releaseSink = { order += "releaseSink" },
        )
        assertEquals(listOf("stop", "flush", "reset", "releasePlayer", "releaseSink"), order)
    }

    @Test
    fun nullSinkStillStopsAndReleasesPlayer() {
        val order = mutableListOf<String>()
        PreviewReleasePlan.release(
            stopPlayer = { order += "stop" },
            flushSink = null,
            resetSink = null,
            releasePlayer = { order += "releasePlayer" },
            releaseSink = null,
        )
        assertEquals(listOf("stop", "releasePlayer"), order)
    }

    @Test
    fun throwingReleaseDoesNotSkipSinkRelease() {
        val order = mutableListOf<String>()
        PreviewReleasePlan.release(
            stopPlayer = { order += "stop" },
            flushSink = { order += "flush" },
            resetSink = { order += "reset" },
            releasePlayer = {
                order += "releasePlayer"
                throw IllegalStateException("release failed")
            },
            releaseSink = { order += "releaseSink" },
        )
        assertEquals(listOf("stop", "flush", "reset", "releasePlayer", "releaseSink"), order)
    }
}
