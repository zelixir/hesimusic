package com.zjr.hesimusic.ui.loop

/**
 * 结果页底部动作区(纯描述,不碰 Compose → JVM 单测可断言)。
 *
 * 动作区曾经是**固定底栏**(Scaffold bottomBar 语义),占掉首屏空间;
 * 现在它是结果页**可滚动内容流的最后一块**,滚动到底才可见。
 * 顺序、可见性与点击行为保持与固定底栏版本一致(见 [LoopResultActionLayout.rows])。
 */
internal enum class LoopResultAction(
    val label: String,
    /** 主按钮(填充色);其余为描边按钮。 */
    val primary: Boolean = false,
    /** 危险动作(删除/取消最终结果):错误色文案。 */
    val danger: Boolean = false,
    /** 长文案(4 字以上)用 12sp,避免在 1/2 宽度按钮里被截断。 */
    val smallText: Boolean = false,
) {
    CONFIRM_AND_SAVE("确认并保存", primary = true),
    EXIT_SEAMLESS("退出无缝循环", smallText = true),
    REANALYZE("重新分析"),
    DEMOTE("取消最终结果", danger = true, smallText = true),
    DELETE("删除分析结果", danger = true, smallText = true),
    BACK("返回"),
}

/**
 * 结果页动作区的布局口径(纯函数)。
 */
internal object LoopResultActionLayout {

    /**
     * 动作区是否是**可滚动内容**的一部分:
     * - true(当前):跟随内容滚动,滚到底才看到「确认并保存」;
     * - false:固定底栏(Scaffold bottomBar / Box(align = BottomCenter)),占掉首屏。
     */
    const val IN_SCROLL_CONTENT: Boolean = true

    /**
     * 按行分组(行内按钮等宽 weight(1f)、间距 10dp,行间距 8dp),顺序与原固定底栏一致:
     * 1) 确认并保存 [退出无缝循环];
     * 2) 重新分析 [取消最终结果];
     * 3) [删除分析结果] 返回。
     *
     * 方括号 = 条件出现:退出无缝循环仅「本页的歌 == 当前武装的无缝歌」时,
     * 取消最终结果仅已确认时,删除分析结果仅确有候选时。
     */
    fun rows(
        showExitSeamless: Boolean,
        confirmed: Boolean,
        hasCandidates: Boolean,
    ): List<List<LoopResultAction>> = listOf(
        listOfNotNull(
            LoopResultAction.CONFIRM_AND_SAVE,
            LoopResultAction.EXIT_SEAMLESS.takeIf { showExitSeamless },
        ),
        listOfNotNull(
            LoopResultAction.REANALYZE,
            LoopResultAction.DEMOTE.takeIf { confirmed },
        ),
        listOfNotNull(
            LoopResultAction.DELETE.takeIf { hasCandidates },
            LoopResultAction.BACK,
        ),
    )
}
