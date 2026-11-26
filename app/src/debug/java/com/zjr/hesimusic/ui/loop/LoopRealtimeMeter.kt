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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.util.Log
import com.zjr.hesimusic.BuildConfig
import com.zjr.hesimusic.debug.AudioTrackProbe
import com.zjr.hesimusic.debug.PlaybackConfigMonitor
import com.zjr.hesimusic.service.AudioOutputGate
import com.zjr.hesimusic.loop.audio.AudioSinkRegistry
import com.zjr.hesimusic.loop.audio.DuplicateWriteDetector
import com.zjr.hesimusic.loop.audio.SinkWriteAudit
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.util.Locale

private data class Meter(
    val systemActive: Int = 0,
    val systemMax: Int = 0,
    val mainFps: Long = 0L,
    val mainFrames: Long = 0L,
    val previewFps: Long = 0L,
    val previewFrames: Long = 0L,
    val audible: Int = 0,
    val peak10: Int = 0,
    val blocked: Long = 0L,
    val gateViolations: Long = 0L,
    val owner: String = "null",
    val dupCount: Long = 0L,
    val dupLag: Long = 0L,
    val wrapCount: Long = 0L,
    val echoFrames: Long = 0L,
    val echoAgeMs: Long = 0L,
    val playing: Boolean = false,
    // ---- issue 00035 后续:AudioTrack 层 ----
    val trackCreated: Int = 0,
    val trackAlive: Int = 0,
    val trackMax: Int = 0,
    val overlapMs: Long = 0L,
    val overlapIds: String = "-",
    val writeRatio: Double = -1.0,
    val writeFps: Double = 0.0,
    val headFps: Double = -1.0,
    val backlogMs: Long = 0L,
    val bufferMs: Long = 0L,
    val rtpHead: Double = -1.0,
    val rtpTs: Double = -1.0,
    val underrun: Long = -1L,
    val trackAlert: String = "",
    val tracks: List<TrackRow> = emptyList(),
    val history: List<String> = emptyList(),
    val candidate: String = "-",
)

private data class TrackRow(
    val id: Int,
    val state: String,
    val sr: Int,
    val bufMs: Long,
    val headSec: Double,
    val rtpHead: Double,
    val rtpTs: Double,
    val writtenMs: Long,
    val backlogMs: Long,
    val aliveMs: Long,
    val underrun: Long,
    val resets: Long,
)

/**
 * issue 00035:结果页实时指标(仅 debug/v2;默认折叠)。
 *
 * 直接读进程内注册表/监视器,不走 HTTP;每 300ms 刷新。
 * 新增 AudioTrack 层账本(见 [com.zjr.hesimusic.debug.AudioTrackProbe]):
 * 每条真实 AudioTrack 的存活区间/播放头 RTP/时间戳 RTP/写入-播放差/underrun,
 * 并按候选分别累计摘要——"#3 触发 / #1 不触发"直接在同一面板对账。
 */
@Composable
fun LoopRealtimeMeter(ctx: LoopMeterContext, modifier: Modifier = Modifier) {
    if (!BuildConfig.DEBUG || (BuildConfig.FLAVOR == "prod" && !BuildConfig.ALGO_LAB)) return
    var expanded by remember { mutableStateOf(false) }
    var meter by remember { mutableStateOf(Meter()) }
    var peak10 by remember { mutableStateOf(0) }
    val samples = remember { ArrayDeque<Pair<Long, Int>>() }
    var previousFrames by remember { mutableStateOf<Pair<Long, Long>?>(null) }
    val liveCtx = rememberUpdatedState(ctx)

    LaunchedEffect(Unit) {
        while (isActive) {
            val c = liveCtx.value
            AudioTrackProbe.INSTANCE.setContext(c.candidateIndex, c.aMs, c.bMs, c.mode)
            val stats = AudioSinkRegistry.stats()
            fun frames(owner: String): Pair<Long, Long> {
                val row = stats.firstOrNull { it["owner"] == owner }
                return (row?.get("frames") as? Long ?: 0L) to
                    (row?.get("framesPerSec") as? Long ?: 0L)
            }
            val (mainFrames, mainFps) = frames(AudioSinkRegistry.MAIN_OWNER_NAME)
            val (previewFrames, previewFps) = frames("Preview")
            val audible = stats.count { ((it["framesPerSec"] as? Long) ?: 0L) > 0L }
            val gate = SinkWriteAudit.snapshot()
            val dup = DuplicateWriteDetector.snapshot()
            val sys = PlaybackConfigMonitor.snapshot()
            val track = AudioTrackProbe.INSTANCE.snapshot()
            val owner = AudioOutputGate.owner?.name ?: "null"
            val framesGrew = previousFrames?.let {
                mainFrames > it.first || previewFrames > it.second
            } ?: false
            previousFrames = mainFrames to previewFrames
            val systemActive = (sys["activePlayerCount"] as? Int ?: 0)
            // 真实播放判定:系统账本认为有 player 在播,或本次采样帧数在增长。
            // 暂停时 owner 可能仍是 MAIN,不能拿 owner 当"在播"。
            val playing = systemActive > 0 || framesGrew

            val now = System.currentTimeMillis()
            samples.addLast(now to audible)
            while (samples.isNotEmpty() && now - samples.first().first > 10_000L) {
                samples.removeFirst()
            }
            peak10 = samples.maxOfOrNull { it.second } ?: 0

            val blocked = (gate["blocked"] as? Long ?: 0L)
            val violations = (gate["gateViolations"] as? Long ?: 0L)
            val dupCount = (dup["count"] as? Long ?: 0L)

            val trackRows = (track["tracks"] as? List<*>)?.mapNotNull { raw ->
                val row = raw as? Map<*, *> ?: return@mapNotNull null
                TrackRow(
                    id = (row["id"] as? Number)?.toInt() ?: 0,
                    state = row["state"] as? String ?: "?",
                    sr = (row["sr"] as? Number)?.toInt() ?: 0,
                    bufMs = (row["bufMs"] as? Number)?.toLong() ?: 0L,
                    headSec = (row["headSec"] as? Number)?.toDouble() ?: 0.0,
                    rtpHead = (row["rtpHead"] as? Number)?.toDouble() ?: -1.0,
                    rtpTs = (row["rtpTs"] as? Number)?.toDouble() ?: -1.0,
                    writtenMs = (row["writtenMs"] as? Number)?.toLong() ?: 0L,
                    backlogMs = (row["backlogMs"] as? Number)?.toLong() ?: 0L,
                    aliveMs = (row["aliveMs"] as? Number)?.toLong() ?: 0L,
                    underrun = (row["underrun"] as? Number)?.toLong() ?: -1L,
                    resets = (row["resets"] as? Number)?.toLong() ?: 0L,
                )
            }?.takeLast(3) ?: emptyList()

            meter = Meter(
                systemActive = systemActive,
                systemMax = (sys["maxActivePlayers"] as? Int ?: 0),
                mainFps = mainFps,
                mainFrames = mainFrames,
                previewFps = previewFps,
                previewFrames = previewFrames,
                audible = audible,
                peak10 = peak10,
                blocked = blocked,
                gateViolations = violations,
                owner = owner,
                dupCount = dupCount,
                dupLag = (dup["lastLagMs"] as? Long ?: -1L),
                wrapCount = (dup["wrapCount"] as? Long ?: 0L),
                echoFrames = (com.zjr.hesimusic.loop.audio.PcmEchoProbe.snapshot()["fedFrames"] as? Long ?: 0L),
                echoAgeMs = (com.zjr.hesimusic.loop.audio.PcmEchoProbe.snapshot()["fedAgeMs"] as? Long ?: Long.MAX_VALUE),
                playing = playing,
                trackCreated = (track["tracksCreated"] as? Number)?.toInt() ?: 0,
                trackAlive = (track["alive"] as? Number)?.toInt() ?: 0,
                trackMax = (track["maxConcurrent"] as? Number)?.toInt() ?: 0,
                overlapMs = (track["overlapMs"] as? Number)?.toLong() ?: 0L,
                overlapIds = track["overlapIds"] as? String ?: "-",
                writeRatio = (track["writeRatio"] as? Number)?.toDouble() ?: -1.0,
                writeFps = (track["writeFps"] as? Number)?.toDouble() ?: 0.0,
                headFps = (track["headFps"] as? Number)?.toDouble() ?: -1.0,
                backlogMs = (track["backlogMs"] as? Number)?.toLong() ?: 0L,
                bufferMs = (track["bufferMs"] as? Number)?.toLong() ?: 0L,
                rtpHead = (track["rtpHead"] as? Number)?.toDouble() ?: -1.0,
                rtpTs = (track["rtpTs"] as? Number)?.toDouble() ?: -1.0,
                underrun = trackRows.lastOrNull()?.underrun ?: -1L,
                trackAlert = track["alert"] as? String ?: "",
                tracks = trackRows,
                history = (track["history"] as? List<*>)?.mapNotNull { it as? String } ?: emptyList(),
                candidate = track["candidate"] as? String ?: "-",
            )

            val alerts = alertValues(meter)
            // 每次异常出现都打 ALERT(便于逐次对账,不只首次)。
            alerts.forEach { (key, value) ->
                Log.w("LoopMeter", "ALERT " + key + "=" + value)
            }
            Log.i(
                "LoopMeter",
                "sys=" + meter.systemActive + "/" + meter.systemMax +
                    " main=" + mainFps + "fps/" + mainFrames +
                    " preview=" + previewFps + "fps/" + previewFrames +
                    " audible=" + audible + " peak10=" + peak10 +
                    " blocked=" + blocked + " gate=" + violations +
                    " dup=" + dupCount + " wrap=" + meter.wrapCount +
                    " owner=" + owner + " playing=" + playing +
                    " | atk=" + meter.trackAlive + "/" + meter.trackMax +
                    " ratio=" + fmt3(meter.writeRatio) +
                    " backlog=" + meter.backlogMs + "/" + meter.bufferMs +
                    " rtp=" + fmt3(meter.rtpHead) + "/" + fmt3(meter.rtpTs) +
                    " " + meter.candidate,
            )
            delay(300L)
        }
    }

    val errorColor = MaterialTheme.colorScheme.error
    val alerts = alertValues(meter)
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
            val titleColor = if (alerts.isNotEmpty()) errorColor else Color.Unspecified
            Text(
                (if (expanded) "▾ " else "▸ ") + "实时指标",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = titleColor,
            )
            if (alerts.isNotEmpty()) {
                Text(
                    "异常 " + alerts.size + " 项",
                    style = MaterialTheme.typography.labelSmall,
                    color = errorColor,
                )
            }
            Text(
                "audible=" + meter.audible + " track=" + meter.trackAlive + "/" + meter.trackMax,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (expanded) {
            MetricRow("候选", meter.candidate + " · ctx#" + (ctx.candidateIndex + 1) + "/" + ctx.candidateCount + " · " + ctx.mode, false)
            MetricRow("系统账本", meter.systemActive.toString() + " / max " + meter.systemMax, "maxActivePlayers" in alerts)
            MetricRow("主路", meter.mainFps.toString() + " fps · " + meter.mainFrames + " fr", false)
            MetricRow("预览", meter.previewFps.toString() + " fps · " + meter.previewFrames + " fr", false)
            MetricRow("audibleCount", meter.audible.toString(), "audibleCount" in alerts)
            MetricRow("peakAudible10s", meter.peak10.toString(), "peakAudible10s" in alerts)
            MetricRow("gate", "blocked=" + meter.blocked + " · violations=" + meter.gateViolations, "gateBlocked" in alerts || "gateViolations" in alerts)
            MetricRow("owner", meter.owner, false)
            MetricRow("dup", "count=" + meter.dupCount + " · lag=" + meter.dupLag + "ms", "duplicateWrite" in alerts)
            MetricRow("wrap", meter.wrapCount.toString(), false)
            MetricRow(
                "pcmEcho",
                "fed=" + meter.echoFrames + " · age=" + meter.echoAgeMs + "ms",
                "pcmEchoNotFed" in alerts,
            )
            // ---- AudioTrack 层 ----
            MetricRow(
                "AudioTrack",
                "alive=" + meter.trackAlive + " max=" + meter.trackMax + " created=" + meter.trackCreated +
                    " 重叠=" + meter.overlapMs + "ms(" + meter.overlapIds + ")",
                "atkOverlap" in alerts,
            )
            MetricRow(
                "写/播",
                "write=" + fmt1(meter.writeFps) + "fps head=" + fmt1(meter.headFps) + "fps ratio=" + fmt3(meter.writeRatio),
                "atkWriteRatio" in alerts,
            )
            MetricRow(
                "RTP",
                "head=" + fmt3(meter.rtpHead) + " ts=" + fmt3(meter.rtpTs),
                "atkRtp" in alerts,
            )
            MetricRow(
                "backlog",
                meter.backlogMs.toString() + " / " + meter.bufferMs + "ms · underrun=" + meter.underrun,
                "atkBacklog" in alerts,
            )
            if (meter.trackAlert.isNotEmpty()) MetricRow("ATK告警", meter.trackAlert, true)
            meter.tracks.forEach { t ->
                MetricRow(
                    "track#" + t.id,
                    t.state + " " + t.sr + "Hz buf=" + t.bufMs + "ms head=" + fmt1(t.headSec) + "s" +
                        " rtp=" + fmt3(t.rtpHead) + "/" + fmt3(t.rtpTs) +
                        " wr=" + t.writtenMs + "ms bk=" + t.backlogMs +
                        " alive=" + t.aliveMs + "ms un=" + t.underrun + " rs=" + t.resets,
                    t.backlogMs > 0 && t.bufMs > 0 && t.backlogMs >= t.bufMs * 8 / 10,
                )
            }
            meter.history.forEachIndexed { index, row ->
                MetricRow("历史" + (index + 1), row, false)
            }
            // issue 00035 系统/效果层:按候选累计的输出账本 + AudioEffect/路由/SRC。
            AudioSystemRows()
        }
    }
}

private fun alertValues(m: Meter): Map<String, String> {
    val out = linkedMapOf<String, String>()
    if (m.audible > 1) out["audibleCount"] = m.audible.toString()
    if (m.peak10 > 1) out["peakAudible10s"] = m.peak10.toString()
    if (m.systemMax > 1) out["maxActivePlayers"] = m.systemMax.toString()
    if (m.dupCount > 0) out["duplicateWrite"] = m.dupCount.toString()
    if (m.blocked > 0 && m.playing) out["gateBlocked"] = m.blocked.toString()
    if (m.gateViolations > 0) out["gateViolations"] = m.gateViolations.toString()
    if (m.playing && m.mainFps + m.previewFps <= 1_000L) {
        out["noDataWhilePlaying"] = (m.mainFps + m.previewFps).toString()
    }
    if (m.playing && m.echoAgeMs > 500L) {
        out["pcmEchoNotFed"] = m.echoAgeMs.toString()
    }
    // AudioTrack 层:三个假设各自独立告警,便于一眼定位叠加发生在哪层。
    if (m.trackAlive > 1 || m.trackMax > 1 || m.overlapMs > 0) {
        out["atkOverlap"] = "alive=" + m.trackAlive + " max=" + m.trackMax + " " + m.overlapMs + "ms"
    }
    if (m.writeRatio >= 1.5) out["atkWriteRatio"] = fmt3(m.writeRatio)
    if (m.bufferMs > 0 && m.backlogMs >= m.bufferMs * 8 / 10) {
        out["atkBacklog"] = m.backlogMs.toString() + "/" + m.bufferMs
    }
    if ((m.rtpHead >= 0 && kotlin.math.abs(m.rtpHead - 1.0) >= 0.01) ||
        (m.rtpTs >= 0 && kotlin.math.abs(m.rtpTs - 1.0) >= 0.01)
    ) {
        out["atkRtp"] = fmt3(m.rtpHead) + "/" + fmt3(m.rtpTs)
    }
    if (m.trackAlert.isNotEmpty()) out["atkProbe"] = m.trackAlert
    return out
}

private fun fmt3(v: Double): String =
    if (v.isNaN() || v < 0) "-" else String.format(Locale.US, "%.3f", v)

private fun fmt1(v: Double): String =
    if (v.isNaN() || v < 0) "-" else String.format(Locale.US, "%.1f", v)

@Composable
private fun MetricRow(label: String, value: String, alert: Boolean) {
    val color = if (alert) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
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
            color = color,
        )
    }
}
