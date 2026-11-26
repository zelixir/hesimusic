package com.zjr.hesimusic.ui.loop

/**
 * main 源集 -> debug HTTP 的页面钩子(仅 debug 注入;release 恒为 null)。
 */
object LoopUiDebugHooks {
    /** 选候选(0-based);返回 false = 越界/页面未就绪。 */
    @Volatile
    var selectCandidate: ((Int) -> Boolean)? = null

    /** 当前结果页关键状态:candidatesCount/selectedIndex(1-based)/mode/prepared/isPlaying/positionMs。 */
    @Volatile
    var uiSnapshot: (() -> Map<String, Any?>)? = null

    /** 切模式(name = FULL/LOOP_ONLY/SEAM/FREE);走 ViewModel.setMode。 */
    @Volatile
    var setMode: ((String) -> Boolean)? = null

    /** 预览播放/暂停:true=play,false=pause,null=toggle;走 ViewModel.togglePlay。 */
    @Volatile
    var previewPlay: ((Boolean?) -> Boolean)? = null

    /** 预览停止并回起点:走 ViewModel.stopPreview。 */
    @Volatile
    var previewStop: (() -> Boolean)? = null
}
