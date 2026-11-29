package com.zjr.hesimusic.loop.audio.source

/** 对外时间接口:所有时间先吸附到帧(包)边界,内部唯一游标是样本序号。 */
interface LoopPcmSource {
    /** 单帧(包)样本数;可变帧格式由解码器报告。 */
    val frameSamples: Int
    val sampleRate: Int

    /** 返回吸附后的真实落点 us。 */
    fun seekTo(timeUs: Long): Long

    /** 覆盖 [timeUs,timeUs+durUs) 的整帧数;返回实际读取帧数。 */
    fun readAt(timeUs: Long, durUs: Long, out: ByteArray): Int

    /** 样本序号 → 单调 PTS。 */
    fun ptsUsOf(sampleIndex: Long): Long
}
