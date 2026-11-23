package com.zjr.hesimusic.lab

import com.zjr.hesimusic.BuildConfig
import com.zjr.hesimusic.data.model.Song

/**
 * algolab 入口判定的纯逻辑(单测覆盖):
 * - 只在 algolab 变体接管歌曲点击(prod/demo/v2 的 BuildConfig.ALGO_LAB=false);
 * - CUE 分轨不接管:结果页对 CUE 有守卫,交给原播放路径;
 * - 没有可用文件路径的行不接管。
 */
object AlgolabEntryPolicy {
    fun shouldInterceptSongTap(
        song: Song?,
        algoLabBuild: Boolean = BuildConfig.ALGO_LAB,
    ): Boolean = algoLabBuild &&
        song != null &&
        !song.isCue &&
        song.filePath.isNotBlank()
}
