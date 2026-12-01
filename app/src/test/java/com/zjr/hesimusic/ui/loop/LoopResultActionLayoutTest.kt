package com.zjr.hesimusic.ui.loop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 结果页动作区布局口径:
 * 动作区是**可滚动内容流的最后一块**(跟随滚动、滚到底才可见),
 * 不再是固定底栏;顺序/可见性保持原样。
 */
class LoopResultActionLayoutTest {

    @Test
    fun actionsLiveInTheScrollContentNotInAFixedBottomBar() {
        assertTrue(
            "动作区必须跟随内容滚动(不是 Scaffold bottomBar / Box(align=BottomCenter))",
            LoopResultActionLayout.IN_SCROLL_CONTENT,
        )
    }

    @Test
    fun fullRowsKeepTheOriginalOrder() {
        assertEquals(
            "确认并保存 / 退出无缝循环 → 重新分析 / 取消最终结果 → 删除分析结果 / 返回",
            listOf(
                listOf(LoopResultAction.CONFIRM_AND_SAVE, LoopResultAction.EXIT_SEAMLESS),
                listOf(LoopResultAction.REANALYZE, LoopResultAction.DEMOTE),
                listOf(LoopResultAction.DELETE, LoopResultAction.BACK),
            ),
            LoopResultActionLayout.rows(
                showExitSeamless = true,
                confirmed = true,
                hasCandidates = true,
            ),
        )
    }

    @Test
    fun conditionalActionsOnlyAppearWhenTheirConditionHolds() {
        // 未武装无缝循环 / 未确认 / 没有候选:三行各只剩一个"常驻"按钮。
        assertEquals(
            listOf(
                listOf(LoopResultAction.CONFIRM_AND_SAVE),
                listOf(LoopResultAction.REANALYZE),
                listOf(LoopResultAction.BACK),
            ),
            LoopResultActionLayout.rows(
                showExitSeamless = false,
                confirmed = false,
                hasCandidates = false,
            ),
        )
    }

    @Test
    fun confirmIsTheOnlyPrimaryActionAndDangerActionsAreMarked() {
        assertEquals("确认并保存是主按钮(填充)", true, LoopResultAction.CONFIRM_AND_SAVE.primary)
        assertTrue(
            "只有确认并保存用填充按钮",
            LoopResultAction.entries.count { it.primary } == 1,
        )
        assertEquals(
            "危险动作:取消最终结果 / 删除分析结果",
            listOf(LoopResultAction.DEMOTE, LoopResultAction.DELETE),
            LoopResultAction.entries.filter { it.danger },
        )
    }
}
