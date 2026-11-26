package com.zjr.hesimusic.loop.audio

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink

/**
 * 把 [LoopAudioSink] 注入 ExoPlayer 的唯一入口。
 *
 * 保留 DefaultRenderersFactory 传给 buildAudioSink 的两个开关（float output /
 * AudioTrack playback params），避免包装后丢失既有行为。
 */
@UnstableApi
class LoopRenderersFactory(
    context: Context,
    private val controller: LoopAudioController,
    /** sink 创建回调(issue 00035):登记到 AudioSinkRegistry,泄漏时可被兜底 release。 */
    private val onAudioSinkCreated: ((AudioSink) -> Unit)? = null,
    private val gateOwner: com.zjr.hesimusic.service.AudioOutputGate.Owner? = null,
) : DefaultRenderersFactory(context) {

    override fun buildAudioSink(
        context: Context,
        floatOutput: Boolean,
        playbackParams: Boolean,
    ): AudioSink {
        val builder = DefaultAudioSink.Builder(context)
            .setEnableFloatOutput(floatOutput)
            .setEnableAudioTrackPlaybackParams(playbackParams)
        // issue 00035 后续：debug 源集注册的只读 AudioTrack 探针；release 为 null，行为不变。
        AudioTrackProbeHook.provider()?.let { builder.setAudioTrackProvider(it) }
        val delegate = builder.build()
        val sink = LoopAudioSink(controller, delegate, gateOwner)
        runCatching {
            android.util.Log.i(
                "LoopSink",
                "created sink=LoopAudioSink gateOwner=" + (gateOwner?.name ?: "null") +
                    " factory=LoopRenderersFactory",
            )
        }
        onAudioSinkCreated?.invoke(sink)
        return sink
    }
}
