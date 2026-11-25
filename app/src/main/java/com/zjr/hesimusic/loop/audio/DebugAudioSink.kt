package com.zjr.hesimusic.loop.audio

import java.io.File

/**
 * issue 00035:tap / 写入计数的最小调试面。
 *
 * 每个 preview sink 实现它,注册表就能:
 * - 逐 sink 读"实际写出的帧数"(判断是否两路同时 >0);
 * - 逐 sink 读/设 tap(不再只依赖 PreviewProbe 指向的那一个 controller);
 * - 在 /debug/sinks 中给出 framesPerSec。
 */
interface DebugAudioSink {

    /** 该 sink 累计写出的帧数(单调递增)。 */
    fun debugWrittenFrames(): Long

    /** tap 是否打开(Sink 自己的 controller)。 */
    fun debugTapActive(): Boolean = false

    /** 该 sink 当前 tap 段已写字节数。 */
    fun debugTapBytes(): Long = 0L

    /** 把 tap 直接设到该 sink 自己的 controller;返回是否已打开。 */
    fun applyDebugTap(file: File?): Boolean = false

    /** 该 sink 创建时接线的闸门属主(诊断用)。 */
    fun debugGateOwner(): String? = null

    /** 抢占时尽力丢掉 delegate 未播缓冲(主线程调用,内部自行兜异常)。 */
    fun debugFlush() {}
}
