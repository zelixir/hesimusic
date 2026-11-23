package com.zjr.hesimusic.lab

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zjr.hesimusic.loop.analysis.LoopAlgorithm
import com.zjr.hesimusic.ui.loop.LoopViewModel
import com.zjr.hesimusic.ui.loop.state.LoopPageEvent
import com.zjr.hesimusic.ui.loop.state.LoopPageState
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 结果页的 algolab「算法版本 + 参数」面板。
 *
 * 只在 algolab 变体里通过 [AlgoLabEntry.loopAlgorithmPanel] 挂到原版结果页;
 * prod/v2 的钩子为 null,不渲染任何东西。
 */
@Composable
fun AlgolabLoopAlgorithmPanel(viewModel: LoopViewModel, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val selectedVersion by AlgoLabEntry.algorithmVersion.collectAsState()
    val pageState by viewModel.pageState.collectAsState()
    val ready = pageState as? LoopPageState.Ready
    val fusedAvailable = ready?.candidates?.any { it.algorithm == LoopAlgorithm.FUSED } == true
    val effectiveVersion = AlgolabAlgorithmAvailability.visibleVersion(selectedVersion, fusedAvailable)

    var applied by remember { mutableStateOf(AlgolabLoopSettingsStore.load(context)) }
    var draft by remember { mutableStateOf(applied) }
    var showDialog by remember { mutableStateOf(false) }
    val dirty = draft != applied

    Card(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "算法版本(algolab)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    "初版=正式版 · 新版=接缝融合",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                LoopAlgorithm.entries.forEachIndexed { index, algorithm ->
                    val fusedEnabled = algorithm != LoopAlgorithm.FUSED ||
                        AlgolabAlgorithmAvailability.fusedSelectable(applied.seamEnabled)
                    SegmentedButton(
                        selected = effectiveVersion == algorithm,
                        onClick = {
                            AlgoLabEntry.selectAlgorithmVersion(algorithm)
                            // 旧结果只有初版行时,切新版直接补一次双算法分析,
                            // 用户不需要再点一次「保存并重算」。
                            if (algorithm == LoopAlgorithm.FUSED && !fusedAvailable &&
                                applied.seamEnabled
                            ) {
                                viewModel.dispatch(LoopPageEvent.ManualReanalyze)
                            }
                        },
                        enabled = fusedEnabled,
                        shape = SegmentedButtonDefaults.itemShape(index, 2),
                        // Material3 的 disabled 颜色在浅色主题下不够明显;显式压暗并改文案,
                        // 保证用户一眼看出「关接缝 -> 新版不可选」。
                        modifier = Modifier
                            .weight(1f)
                            .alpha(if (fusedEnabled) 1f else 0.38f),
                        label = {
                            Text(
                                when {
                                    algorithm == LoopAlgorithm.LEGACY -> "初版"
                                    !applied.seamEnabled -> "新版(接缝关闭)"
                                    else -> "新版(接缝融合)"
                                },
                                fontSize = 12.sp,
                                maxLines = 1,
                            )
                        },
                    )
                }
            }

            Text(
                if (effectiveVersion == LoopAlgorithm.LEGACY) {
                    "当前候选来自初版:排序/边界与正式版初版算法一致。"
                } else {
                    "当前候选来自新版:接缝融合排序(融合权重 w=" +
                        format2(applied.seamWeight) + ")。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                OutlinedButton(onClick = { showDialog = true }) {
                    Text("参数设置(权重/精修/N)", fontSize = 12.sp, maxLines = 1)
                }
                Button(onClick = {
                    applied = draft
                    AlgolabLoopSettingsStore.save(context, applied)
                    if (!applied.seamEnabled && AlgoLabEntry.algorithmVersion.value == LoopAlgorithm.FUSED) {
                        AlgoLabEntry.selectAlgorithmVersion(LoopAlgorithm.LEGACY)
                    }
                    viewModel.dispatch(LoopPageEvent.ManualReanalyze)
                }) {
                    Text("保存并重算", fontSize = 12.sp, maxLines = 1)
                }
            }
            if (dirty) {
                Text(
                    "参数已修改:点「保存并重算」后生效并持久化。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }

    if (showDialog) {
        AlgolabLoopParamsDialog(
            initial = draft,
            onDismiss = { showDialog = false },
            onConfirm = { updated ->
                draft = updated
                showDialog = false
            },
        )
    }
}

@Composable
private fun AlgolabLoopParamsDialog(
    initial: AlgolabLoopSettings,
    onDismiss: () -> Unit,
    onConfirm: (AlgolabLoopSettings) -> Unit,
) {
    var temp by remember(initial) { mutableStateOf(initial) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("算法参数") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "接缝融合(新版)",
                        modifier = Modifier.weight(1f),
                        fontWeight = FontWeight.SemiBold,
                    )
                    Switch(
                        checked = temp.seamEnabled,
                        onCheckedChange = { temp = temp.copy(seamEnabled = it) },
                    )
                }
                Text(
                    "关闭后只输出初版路径(新版不可选);开启后同一次分析额外产出融合排名。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                ParamSlider(
                    label = "融合权重 w(初版 ↔ 接缝)",
                    value = temp.seamWeight.toFloat(),
                    range = 0f..1f,
                    steps = 7,
                    valueText = format2(temp.seamWeight),
                    onValueChange = { temp = temp.copy(seamWeight = it.toDouble()) },
                )
                Text(
                    "接缝质量分项权重(引擎按和归一化)",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                ParamSlider(
                    label = "corr 波形相关",
                    value = temp.corrWeight.toFloat(),
                    range = 0f..1f,
                    steps = 19,
                    valueText = format2(temp.corrWeight),
                    onValueChange = { temp = temp.copy(corrWeight = it.toDouble()) },
                )
                ParamSlider(
                    label = "RMS 能量跳变",
                    value = temp.rmsWeight.toFloat(),
                    range = 0f..1f,
                    steps = 19,
                    valueText = format2(temp.rmsWeight),
                    onValueChange = { temp = temp.copy(rmsWeight = it.toDouble()) },
                )
                ParamSlider(
                    label = "flux 频谱通量",
                    value = temp.fluxWeight.toFloat(),
                    range = 0f..1f,
                    steps = 19,
                    valueText = format2(temp.fluxWeight),
                    onValueChange = { temp = temp.copy(fluxWeight = it.toDouble()) },
                )

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "亚拍精修(±${temp.refineRangeMs}ms)",
                        modifier = Modifier.weight(1f),
                        fontWeight = FontWeight.SemiBold,
                    )
                    Switch(
                        checked = temp.refineEnabled,
                        onCheckedChange = { temp = temp.copy(refineEnabled = it) },
                    )
                }
                ParamSlider(
                    label = "精修范围(ms)",
                    value = temp.refineRangeMs.toFloat(),
                    range = 0f..50f,
                    steps = 4,
                    valueText = temp.refineRangeMs.toString(),
                    onValueChange = {
                        temp = temp.copy(refineRangeMs = ((it / 10f).roundToInt() * 10).coerceIn(0, 50))
                    },
                )

                Text(
                    "候选数量 N",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    listOf(5, 10, 20, 30).forEachIndexed { index, n ->
                        SegmentedButton(
                            selected = temp.maxCandidates == n,
                            onClick = { temp = temp.copy(maxCandidates = n) },
                            shape = SegmentedButtonDefaults.itemShape(index, 4),
                            modifier = Modifier.weight(1f),
                            label = { Text(n.toString(), fontSize = 12.sp) },
                        )
                    }
                }

                TextButton(onClick = { temp = AlgolabLoopSettings() }) {
                    Text("恢复默认")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(temp) }) { Text("确定") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun ParamSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    valueText: String,
    onValueChange: (Float) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.weight(1f),
            )
            Text(valueText, style = MaterialTheme.typography.labelMedium)
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onValueChange,
            valueRange = range,
            steps = steps,
        )
    }
}

private fun format2(value: Double): String = String.format(Locale.US, "%.2f", value)
