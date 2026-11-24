package com.zjr.hesimusic.ui.loop

/**
 * 预览释放顺序(issue 00035)。
 *
 * 真机现象:退出页面/换实例后,旧 AudioTrack 还会把已缓冲的内容播完(1~2.5s),
 * 与新起的预览叠加 = 用户听到的"错开几秒"。正确顺序是先停播放器,再**丢弃**
 * sink 未播缓冲(flush/reset),最后才 release:
 *
 *   player.stop() -> sink.flush() -> sink.reset() -> player.release() -> sink.release()
 *
 * 每一步独立兜底:任一步抛异常都不能挡住后面的"必须释放"。
 */
object PreviewReleasePlan {

    fun release(
        stopPlayer: () -> Unit,
        flushSink: (() -> Unit)?,
        resetSink: (() -> Unit)?,
        releasePlayer: () -> Unit,
        releaseSink: (() -> Unit)?,
    ) {
        runCatching { stopPlayer() }
        flushSink?.let { runCatching(it) }
        resetSink?.let { runCatching(it) }
        runCatching { releasePlayer() }
        releaseSink?.let { runCatching(it) }
    }
}
