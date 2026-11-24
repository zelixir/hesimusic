package com.zjr.hesimusic.ui.loop

/**
 * 进程内**预览播放器**注册表(issue 00035 兜底)。
 *
 * 为什么需要它:
 * - 正常情况下 [PreviewPlayer.releasePlayerOnly] 会释放旧播放器,但真机上出现过
 *   "页面已经退出、旧预览 player 的 AudioTrack 还在写"(Android 16 现场:退出后
 *   46433 仍以 44.1k 写了 1 小时,而当前页面 player 已停止);
 * - [AudioOutputGate] 只能停**注册过**的 owner,对没有 token 的旧实例无能为力;
 * - 因此每个预览播放器创建时登记一个"停并释放"动作;新建播放器/退出页面时,
 *   遍历清理除当前 owner 外的所有登记项 —— 即使旧实例的 ViewModel/宿主已经丢失,
 *   只要它的播放器还活着,就能被扫到并停掉。
 *
 * 线程约定:[releaseAllExcept] 的回调在**调用线程**执行(生产=主线程);
 * 注册/注销/计数只在锁内改表,回调绝不在锁内跑,避免死锁。
 */
object PreviewPlayerRegistry {

    private class Entry(
        val owner: Any,
        val stopAndRelease: () -> Unit,
        val id: Long,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<Any, Entry>()
    private var nextId = 0L
    private var lastReleased = 0L

    /** 登记一个预览播放器;返回单调 id(日志对账用)。 */
    fun register(owner: Any, stopAndRelease: () -> Unit): Long {
        synchronized(lock) {
            nextId += 1L
            entries[owner] = Entry(owner, stopAndRelease, nextId)
            return nextId
        }
    }

    fun unregister(owner: Any) {
        synchronized(lock) { entries.remove(owner) }
    }

    /** 当前仍登记着的预览播放器数量(正常情况下 <=1;>1 即泄漏)。 */
    fun activeCount(): Int = synchronized(lock) { entries.size }

    /** 已通过兜底清扫停掉的播放器数(诊断)。 */
    fun releasedBySweepCount(): Long = synchronized(lock) { lastReleased }

    /** 诊断快照:仍登记着的预览播放器(正常应为空;退出后非空 = 泄漏嫌疑)。 */
    fun suspects(): List<Map<String, Any?>> = synchronized(lock) {
        entries.values.map {
            linkedMapOf<String, Any?>(
                "id" to it.id,
                "owner" to it.owner.javaClass.simpleName,
            )
        }
    }

    /**
     * 停掉并释放除 [keep] 外的所有登记播放器。
     *
     * @return 本次清扫的数量
     */
    fun releaseAllExcept(keep: Any?): Int {
        val stale: List<Entry>
        synchronized(lock) {
            stale = entries.values.filter { it.owner !== keep }
            stale.forEach { entries.remove(it.owner) }
            lastReleased += stale.size.toLong()
        }
        stale.forEach { entry ->
            runCatching { entry.stopAndRelease() }
        }
        return stale.size
    }
}
