package com.zjr.hesimusic.loop.audio

/**
 * 进程内 AudioSink 注册表(issue 00035 兜底)。
 *
 * 为什么连 sink 也要登记:
 * - 真机上出现过 `ExoPlayer.release()` 返回后旧 AudioTrack 仍在写(Android 16 现场);
 *   只在播放器层注册,旧实例的 player 引用一旦丢失就再也够不到它的 sink;
 * - 这里在 sink 创建时就登记它和"释放动作";清扫时先 `player.stop()/clearMediaItems()/release()`,
 *   再由注册表直接对**残留 sink** 调 `release()`(幂等),把平台层没停掉的 AudioTrack 也按掉。
 *
 * 不调用系统 audio 服务、不反射 AudioTrack 私有接口。
 */
object AudioSinkRegistry {

    /** 主播放 sink 的 owner 名(与预览区分;tap 默认不包含它)。 */
    const val MAIN_OWNER_NAME = "Main"

    private class Entry(
        val owner: Any,
        val ownerName: String,
        val sink: Any?,
        val release: () -> Unit,
        val id: Long,
    ) {
        var lastFrames: Long = 0L
        var lastAtMs: Long = 0L
    }

    private val lock = Any()
    private val entries = LinkedHashMap<Any, Entry>()
    private var nextId = 0L
    private var releasedBySweep = 0L

    /** 当前 debug tap 目标(issue 00035):sink 在 tap 之后才创建时,register 直接补挂。 */
    @Volatile
    private var currentTapFile: java.io.File? = null

    /** 登记一个 sink;释放动作由调用方提供(生产 = sink.release())。 */
    fun register(
        owner: Any,
        sink: Any?,
        release: () -> Unit,
        ownerName: String = owner.javaClass.simpleName,
    ): Long {
        synchronized(lock) {
            nextId += 1L
            entries[owner] = Entry(owner, ownerName, sink, release, nextId)
            // 先开 tap、后建 sink 的时序:新 sink 立刻补挂当前文件。
            (sink as? DebugAudioSink)?.applyDebugTap(currentTapFile)
            return nextId
        }
    }

    fun unregister(owner: Any) {
        synchronized(lock) { entries.remove(owner) }
    }

    fun activeCount(): Int = synchronized(lock) { entries.size }

    fun releasedBySweepCount(): Long = synchronized(lock) { releasedBySweep }

    /** 诊断快照:仍登记着的 sink(正常应为空)。 */
    fun suspects(): List<Map<String, Any?>> = synchronized(lock) {
        entries.values.map {
            linkedMapOf<String, Any?>(
                "id" to it.id,
                "sink" to (it.sink?.javaClass?.simpleName ?: "unknown"),
                "owner" to it.ownerName,
            )
        }
    }

    /** 抢占时尽力 flush 某个属主的所有 sink(主线程调用,逐个兜异常)。 */
    fun flushOwner(ownerName: String): Int {
        val targets = synchronized(lock) {
            entries.values.filter { it.ownerName == ownerName }
                .mapNotNull { it.sink as? DebugAudioSink }
        }
        targets.forEach { runCatching { it.debugFlush() } }
        return targets.size
    }

    /** 当前可接受 debug tap 的 sink(按 sink 自己的 controller 设置,不依赖 PreviewProbe)。 */
    fun debugTapTargets(includeMain: Boolean = false): List<DebugAudioSink> =
        synchronized(lock) {
            entries.values
                .filter { includeMain || it.ownerName != MAIN_OWNER_NAME }
                .mapNotNull { it.sink as? DebugAudioSink }
        }

    /**
     * 把 tap 设到**所有**已注册 sink 的 controller,并记住当前文件给之后创建的 sink。
     *
     * @return [targets, active] 两个计数(供 /debug/tap 响应)
     */
    fun setDebugTap(file: java.io.File?, includeMain: Boolean = false): IntArray {
        currentTapFile = file
        val targets = debugTapTargets(includeMain)
        var active = 0
        targets.forEach { if (it.applyDebugTap(file)) active += 1 }
        return intArrayOf(targets.size, active)
    }

    /**
     * 逐 sink 统计(issue 00035):frames / framesPerSec / tapActive / tapBytes。
     *
     * 两次调用之间的帧差就是"这一秒该 sink 有没有在写";两路同时 >0 = 双路发声。
     */
    fun stats(): List<Map<String, Any?>> {
        synchronized(lock) {
            val now = System.nanoTime() / 1_000_000L
            return entries.values.map { e ->
                val ds = e.sink as? DebugAudioSink
                val frames = ds?.debugWrittenFrames() ?: 0L
                val elapsed = if (e.lastAtMs > 0L) (now - e.lastAtMs).coerceAtLeast(1L) else 0L
                val fps = if (elapsed > 0L) {
                    ((frames - e.lastFrames) * 1000.0 / elapsed).toLong()
                } else {
                    0L
                }
                e.lastFrames = frames
                e.lastAtMs = now
                linkedMapOf<String, Any?>(
                    "id" to e.id,
                    "owner" to e.ownerName,
                    "sink" to (e.sink?.javaClass?.simpleName ?: "unknown"),
                    "gateOwner" to ds?.debugGateOwner(),
                    "frames" to frames,
                    "framesPerSec" to fps,
                    "tapActive" to (ds?.debugTapActive() ?: false),
                    "tapBytes" to (ds?.debugTapBytes() ?: 0L),
                )
            }
        }
    }

    /**
     * 只读汇总:当前所有登记 sink 累计写出的帧数之和。
     *
     * 与 [stats] 不同,不更新 lastFrames/lastAtMs,可被 AudioTrack 探针按 100ms 采样而不干扰面板 fps。
     */
    fun totalFrames(): Long = synchronized(lock) {
        entries.values.sumOf { (it.sink as? DebugAudioSink)?.debugWrittenFrames() ?: 0L }
    }

    /** 释放除 [keep] 外的所有残留 sink;返回本次清扫数量。 */
    fun releaseAllExcept(keep: Any?): Int {
        val stale: List<Entry>
        synchronized(lock) {
            stale = entries.values.filter { it.owner !== keep }
            stale.forEach { entries.remove(it.owner) }
            releasedBySweep += stale.size.toLong()
        }
        stale.forEach { entry ->
            runCatching { entry.release() }
        }
        return stale.size
    }
}
