package com.zjr.hesimusic.ui.loop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.zjr.hesimusic.BuildConfig
import com.zjr.hesimusic.loop.audio.SeamJumpMeter
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.util.Locale

/**
 * issue 00035 接缝层新指标:**接缝剖面**(仅 debug;默认展开,可折叠)。
 *
 * 每 300ms 读一次进程内 [SeamJumpMeter];每次 B→A 跳变更新一组数:
 * pts 缺口 / click(前,后) / 能量(前,后) / 接缝相似度 / 回声峰@lag / 周期。
 * 候选 #1 与 #3 只在 A/B 窗口上不同,所以"换候选 → 这组数字是否变"就是判据;
 * 数字不变且用户仍听到叠加 = 叠加不在接缝的 PCM 形态里。
 */
@Composable
fun SeamJumpMeterPanel(modifier: Modifier = Modifier) {
    if (!BuildConfig.DEBUG) return
    var expanded by remember { mutableStateOf(true) }
    var snap by remember { mutableStateOf<Map<String, Any?>>(emptyMap()) }

    LaunchedEffect(Unit) {
        // 面板出现即开启采集(结果页 = 接缝检查的入口页);离开页面不影响已记录的数据。
        SeamJumpMeter.enabled = true
        while (isActive) {
            snap = SeamJumpMeter.snapshot()
            delay(300L)
        }
    }

    val profile = snap["profile"] as? Map<*, *>
    val alerts = (profile?.get("alerts") as? List<*>)?.map { it.toString() } ?: emptyList()
    val seamCount = (snap["seamCount"] as? Long) ?: 0L
    val agoMs = (snap["lastSeamAgoMs"] as? Long) ?: -1L
    val errorColor = MaterialTheme.colorScheme.error

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                RoundedCornerShape(6.dp),
            )
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                (if (expanded) "▾ " else "▸ ") + "接缝剖面",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = if (alerts.isNotEmpty()) errorColor else Color.Unspecified,
            )
            if (alerts.isNotEmpty()) {
                Text(
                    "异常 " + alerts.size + " 项",
                    style = MaterialTheme.typography.labelSmall,
                    color = errorColor,
                )
            }
            Text(
                "seam=" + seamCount + (if (agoMs >= 0) " · " + (agoMs / 1000L) + "s前" else ""),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (expanded) {
            if (profile == null) {
                Text(
                    "等 B→A 接缝(接缝检查播放跨过 B 后出数)",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                val clickPre = (profile["clickPre"] as? Double) ?: 0.0
                val clickPost = (profile["clickPost"] as? Double) ?: 0.0
                Row1("pts缺口", fmtNum(profile["ptsGapMs"], 0) + " ms", "seamPtsGap" in alerts)
                Row1(
                    "click 前/后",
                    fmtNum(clickPre, 2) + " / " + fmtNum(clickPost, 2),
                    maxOf(clickPre, clickPost) >= SeamJumpMeter.CLICK_THRESHOLD,
                )
                Row1(
                    "能量 前/后",
                    fmtNum(profile["rmsPreDb"], 1) + " / " + fmtNum(profile["rmsPostDb"], 1) + " dBFS",
                    "seamLevelJump" in alerts,
                )
                Row1(
                    "接缝相似",
                    fmtNum(profile["wrapSim"], 2) + " @" + (profile["wrapSimLagMs"] ?: 0) + "ms",
                    "seamWrapReplay" in alerts,
                )
                Row1(
                    "回声峰",
                    fmtNum(profile["echoPeak"], 2) + " @" + (profile["echoLagMs"] ?: 0) + "ms",
                    alerts.any { it.startsWith("seamEcho") },
                )
                Row1("接缝周期", ((profile["periodMs"] as? Long) ?: 0L).toString() + " ms", false)
                if (alerts.isNotEmpty()) {
                    Text(
                        alerts.joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        color = errorColor,
                    )
                }
                Text(
                    "阈值 click>=" + SeamJumpMeter.CLICK_THRESHOLD +
                        " echo>=" + SeamJumpMeter.ECHO_THRESHOLD +
                        " 相似>=" + SeamJumpMeter.WRAP_SIM_THRESHOLD,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun Row1(label: String, value: String, alert: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            (if (alert) "● " else "") + label,
            style = MaterialTheme.typography.labelSmall,
            color = if (alert) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            value,
            style = MaterialTheme.typography.labelSmall,
            color = if (alert) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        )
    }
}

private fun fmtNum(v: Any?, decimals: Int): String = when (v) {
    null -> "—"
    is Double -> String.format(Locale.US, "%." + decimals + "f", v)
    is Number -> v.toString()
    else -> v.toString()
}
