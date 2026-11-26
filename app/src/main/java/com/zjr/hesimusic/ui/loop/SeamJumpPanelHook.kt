package com.zjr.hesimusic.ui.loop

import androidx.compose.runtime.Composable

/**
 * main 源集到 debug 面板的挂钩:release/prod 没有实现,content 恒为 null。
 *
 * 接缝剖面(issue 00035 接缝层指标)单独占一个 section,不与"实时指标"混在一起,
 * 便于对着候选逐个读数:#1 / #3 切换后看同一组数字是否变化。
 */
object SeamJumpPanelHook {
    @Volatile
    var content: (@Composable () -> Unit)? = null
}
