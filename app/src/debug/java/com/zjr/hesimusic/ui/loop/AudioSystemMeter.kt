package com.zjr.hesimusic.ui.loop

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import com.zjr.hesimusic.BuildConfig
import com.zjr.hesimusic.debug.AudioSystemProbe
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * issue 00035 系统/效果层实时指标（结果页实时面板内，仅 debug/v2）。
 *
 * 与 AudioTrack 层的区别：这里按**候选窗口**累计同一组输出账本，直接把 #1 / #3 并排对比：
 * - 供给超额 / 消费超额 / 缓冲峰值 / 断供窗 / underrun 增量；
 * - 输出会话指纹（会话号、采样率、缓冲、性能模式、混音率、设备、效果链）。
 * 只读，不改播放路径。
 */
@Composable
fun AudioSystemRows(modifier: Modifier = Modifier) {
    if (!BuildConfig.DEBUG) return
    val context = LocalContext.current
    var snap by remember { mutableStateOf<Map<String, Any?>>(emptyMap()) }
    val errorColor = MaterialTheme.colorScheme.error

    LaunchedEffect(Unit) {
        AudioSystemProbe.ensureStarted(context)
        while (isActive) {
            snap = AudioSystemProbe.snapshot()
            delay(300L)
        }
    }

    val sys = snap["system"] as? Map<*, *> ?: emptyMap<Any, Any>()
    val effects = snap["effects"] as? List<*> ?: emptyList<Any>()
    val alerts = snap["alerts"] as? List<*> ?: emptyList<Any>()
    val candidates = snap["candidates"] as? List<*> ?: emptyList<Any>()
    val distinctFp = (snap["distinctFingerprints"] as? Int) ?: 0
    val trackFound = snap["trackFound"] as? Boolean ?: false
    val writeMs = (snap["writeMs1s"] as? Long) ?: 0L
    val headMs = (snap["headMs1s"] as? Long) ?: 0L
    val bufferMs = (snap["bufferMs"] as? Long) ?: 0L
    val elapsedMs = (snap["elapsedMs"] as? Long) ?: 0L
    val emptyWin = (snap["emptySupplyWindows"] as? Int) ?: 0
    val und = (snap["underruns"] as? Long) ?: -1L
    val undDelta = (snap["underrunDelta"] as? Long) ?: 0L
    val trackRate = (snap["trackRate"] as? Int) ?: 0
    val sessionId = (snap["sessionId"] as? Int) ?: -1
    val mixRate = (sys["deviceMixRate"] as? Int) ?: -1
    val globalFx = effects.count { ((it as? Map<*, *>)?.get("globalLook") as? Boolean) == true }

    Column(modifier = modifier.fillMaxWidth()) {
        Line(
            "候选账本",
            "已记 " + candidates.size + " 个候选 · 不同输出指纹=" + distinctFp +
                (if (distinctFp > 1) " ← 切候选后输出会话/格式变了" else " (各候选同一套输出链)") +
                (if (heapMb() > 0) " · heap=" + heapMb() + "MB" else ""),
            distinctFp > 1, errorColor,
        )
        candidates.forEach { row ->
            val m = row as? Map<*, *> ?: return@forEach
            val win = (m["window"] as? String) ?: "?"
            val band = (m["bandBytes"] as? Long) ?: 0L
            val budget = (m["budgetBytes"] as? Long) ?: 0L
            val verdict = (m["bandVerdict"] as? String) ?: "?"
            val fallback = verdict.startsWith("FALLBACK")
            val text = (if (band > 0L && budget > 0L) {
                "窗口 " + mb(band) + "MB / 预算 " + mb(budget) + "MB · " +
                    (if (fallback) "回退→分块(超 " + mb(band - budget) + "MB)" else "环带")
            } else {
                "预算 =?"
            }) +
                " · degrade=+" + ((m["degrades"] as? Long) ?: 0L) +
                " · 听" + ((m["activeMs"] as? Long) ?: 0L) + "ms" +
                " · un=+" + ((m["underruns"] as? Long) ?: 0L) +
                " · 断供窗=" + ((m["maxEmptyWindows"] as? Int) ?: 0) +
                " · 供给超额=" + ((m["maxSupplyExcessMs"] as? Long) ?: 0L) + "ms" +
                " · 消费超额=" + ((m["maxHeadExcessMs"] as? Long) ?: 0L) + "ms" +
                " · 缓冲峰值=" + ((m["maxBacklogMs"] as? Long) ?: 0L) + "ms"
            val bad = fallback || (((m["underruns"] as? Long) ?: 0L) > 0L) ||
                (((m["maxSupplyExcessMs"] as? Long) ?: 0L) > 80L) ||
                (((m["maxHeadExcessMs"] as? Long) ?: 0L) > 80L)
            Line(win, text, bad, errorColor)
        }
        Line(
            "输出双账本",
            "写的 " + writeMs + "ms / 播的 " + (if (headMs < 0) "?" else headMs.toString() + "ms") +
                " / 墙钟 " + elapsedMs + "ms · 缓冲 " + bufferMs + "ms",
            alerts.contains("supplyExcess") || alerts.contains("headExcess") ||
                alerts.contains("queueGrowing") || alerts.contains("supplyGap"),
            errorColor,
        )
        Line(
            "AudioTrack",
            (if (trackFound) "session=" + sessionId + " · " + trackRate + "Hz" else "未取到(降级)") +
                " · 混音 " + mixRate + "Hz · underrun=" + und + "(+" + undDelta + ")" +
                " · 断供窗=" + emptyWin,
            alerts.contains("underrun"), errorColor,
        )
        Line(
            "音效/路由",
            "fx=" + effects.size + (if (globalFx > 0) "(全局可疑 " + globalFx + ")" else "") +
                " · " + ((sys["outputDevices"] as? List<*>)?.joinToString(",") { it.toString() } ?: "-") +
                " · SRC " + if (sys["srcBelowApp"] == true) {
                    "AudioFlinger(" + trackRate + "→" + mixRate + ")"
                } else {
                    "none"
                } +
                " · vol=" + ((sys["musicVolume"] as? Int) ?: -1) + "/" +
                ((sys["musicVolumeMax"] as? Int) ?: -1),
            globalFx > 0, errorColor,
        )
        if (alerts.isNotEmpty()) {
            Line("异常", alerts.joinToString(","), true, errorColor)
        }
    }
}

private fun heapMb(): Long = Runtime.getRuntime().maxMemory() / 1_048_576L

private fun mb(bytes: Long): String =
    String.format(java.util.Locale.US, "%.2f", bytes / 1_000_000.0)

@Composable
private fun Line(title: String, value: String, bad: Boolean, errorColor: Color) {
    Text(
        text = title + "  " + value,
        style = MaterialTheme.typography.labelSmall,
        color = if (bad) errorColor else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
