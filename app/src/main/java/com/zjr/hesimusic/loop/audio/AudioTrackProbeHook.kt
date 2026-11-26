package com.zjr.hesimusic.loop.audio

import androidx.media3.exoplayer.audio.DefaultAudioSink

/**
 * issue 00035 后续：AudioTrack 层观测挂钩（**只观测，不改变播放路径**）。
 *
 * release/prod 源集没有任何实现，[providerFactory] 恒为 null，
 * [LoopRenderersFactory]/[SourceRenderersFactory] 因此仍走 media3 默认 AudioTrack；
 * debug 源集由 DebugInitProvider 注册 [com.zjr.hesimusic.debug.AudioTrackProbe]，
 * 它只把 media3 默认实现返回的 AudioTrack 引用留一份做只读采样。
 */
object AudioTrackProbeHook {

    /** 返回 null = 用 media3 默认实现（release 永远走这条）。 */
    @Volatile
    var providerFactory: (() -> DefaultAudioSink.AudioTrackProvider)? = null

    fun provider(): DefaultAudioSink.AudioTrackProvider? = providerFactory?.invoke()
}
