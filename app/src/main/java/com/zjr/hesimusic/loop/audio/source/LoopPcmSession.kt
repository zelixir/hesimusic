package com.zjr.hesimusic.loop.audio.source

/**
 * 会话式 PCM 读取:建立一次,按样本序号顺序推进;seek 只在真 seek/回绕时调用。
 * 上层不再用 [t0,t1] 区间语义,避免 MP3 整帧吸附造成的块间漂移。
 */
interface LoopPcmSession {
    /** 恰好 [nFrames] 帧,或到流尾;返回实际写入帧数。 */
    fun readFrames(out: ByteArray, nFrames: Int): Int

    /** 只看不消费:基于 residual/内部缓冲返回下一段。 */
    fun peekFrames(out: ByteArray, nFrames: Int): Int

    /** 真 seek/回绕:直接在样本序号上定位,不重建会话(实现可内部 seek codec)。 */
    fun seekToSample(sampleIndex: Long)

    fun release()
}
