package com.zjr.hesimusic.loop.audio

import java.nio.ByteBuffer

/** debug 探针账本接线点;release 恒为 null,主播放路径只多一次空判断。 */
object ProbeLedgerHook {
    @Volatile
    var onConsumed: ((
        sink: String,
        buffer: ByteBuffer,
        startOffset: Int,
        length: Int,
        presentationTimeUs: Long,
        sampleRate: Int,
        channels: Int,
        bytesPerFrame: Int,
    ) -> Unit)? = null
}
