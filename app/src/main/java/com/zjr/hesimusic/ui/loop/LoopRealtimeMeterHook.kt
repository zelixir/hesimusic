package com.zjr.hesimusic.ui.loop

import androidx.compose.runtime.Composable

/**
 * 结果页 → debug 实时面板的上下文（候选标签必须进面板，否则"#3 触发 / #1 不触发"无法对账）。
 */
data class LoopMeterContext(
    val candidateIndex: Int,
    val candidateCount: Int,
    val mode: String,
    val aMs: Long,
    val bMs: Long,
    val playing: Boolean,
    val sourceMode: Boolean,
)

/**
 * main 源集到 debug 面板的挂钩:release/prod 没有实现,content 恒为 null。
 */
object LoopRealtimeMeterHook {
    @Volatile
    var content: (@Composable (LoopMeterContext) -> Unit)? = null
}
