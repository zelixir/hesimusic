package com.zjr.hesimusic.loop.audio.source

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 回退路逐块对账:定长环形缓冲。
 *
 * 热路径只做:一次 volatile 读、数组赋值、原子计数;不拼串、不加锁、不 Log。
 * 数据由 /debug/block-trace/dump 在 HTTP 线程格式化导出。
 */
object LoopBlockTrace {
    private const val CAPACITY = 256
    private const val FIELDS = 8
    private const val FLAG_WRAP = 1L
    private const val FLAG_SHORT = 2L

    @Volatile
    var enabled: Boolean = false

    private val cells = LongArray(CAPACITY * FIELDS)
    private val total = AtomicLong(0L)
    private val updateLogged = AtomicBoolean(false)

    fun update(value: Boolean) {
        enabled = value
        if (value && updateLogged.compareAndSet(false, true)) {
            try {
                android.util.Log.i("LoopDebug", "LoopBlockTrace enabled")
            } catch (_: Throwable) {
            }
        }
    }

    fun record(
        block: Int,
        requested: Int,
        returned: Int,
        cursorBefore: Long,
        cursorAfter: Long,
        ptsBeforeUs: Long,
        ptsAfterUs: Long,
        wrap: Boolean,
        shortRead: Boolean,
    ) {
        if (!enabled) return
        val seq = total.getAndIncrement()
        val slot = ((seq % CAPACITY).toInt()) * FIELDS
        cells[slot] = block.toLong()
        cells[slot + 1] = requested.toLong()
        cells[slot + 2] = returned.toLong()
        cells[slot + 3] = cursorBefore
        cells[slot + 4] = cursorAfter
        cells[slot + 5] = ptsBeforeUs
        cells[slot + 6] = ptsAfterUs
        var flags = 0L
        if (wrap) flags = flags or FLAG_WRAP
        if (shortRead) flags = flags or FLAG_SHORT
        cells[slot + 7] = flags
    }

    fun resetForTest() {
        total.set(0L)
        enabled = false
    }

    /** HTTP 线程调用:按写入顺序导出最近记录。 */
    fun dump(): Map<String, Any?> {
        val count = total.get()
        val n = minOf(count, CAPACITY.toLong()).toInt()
        val start = count - n
        val list = ArrayList<Map<String, Any?>>(n)
        var i = 0
        while (i < n) {
            val seq = start + i
            val slot = ((seq % CAPACITY).toInt()) * FIELDS
            list += linkedMapOf(
                "block" to cells[slot],
                "requested" to cells[slot + 1],
                "returned" to cells[slot + 2],
                "cursorBefore" to cells[slot + 3],
                "cursorAfter" to cells[slot + 4],
                "ptsBeforeUs" to cells[slot + 5],
                "ptsAfterUs" to cells[slot + 6],
                "wrap" to ((cells[slot + 7] and FLAG_WRAP) != 0L),
                "shortRead" to ((cells[slot + 7] and FLAG_SHORT) != 0L),
            )
            i++
        }
        return linkedMapOf(
            "enabled" to enabled,
            "records" to n,
            "lost" to (count - n).coerceAtLeast(0L),
            "items" to list,
        )
    }
}
