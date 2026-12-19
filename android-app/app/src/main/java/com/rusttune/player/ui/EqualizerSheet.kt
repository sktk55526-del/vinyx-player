package com.rusttune.player.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.rusttune.player.PlayerStateHolder
import com.rusttune.player.PlayerUiState
import com.rusttune.player.ui.theme.LocalRustTuneColors

private val BAND_LABELS = listOf("31", "62", "125", "250", "500", "1k", "2k", "4k", "8k", "16k")
private val EQ_PRESETS = listOf("原声" to "flat", "重低音" to "bass", "人声" to "vocal", "摇滚" to "rock", "爵士" to "jazz", "古典" to "classical")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EqualizerSheet(
    state: PlayerUiState,
    onDismiss: () -> Unit,
    onToggleEq: (Boolean) -> Unit,
    onApplyPreset: (String) -> Unit,
    onBandChange: (Int, Float) -> Unit,
    onPreampChange: (Float) -> Unit,
    onBalanceChange: (Float) -> Unit,
    onMonoChange: (Boolean) -> Unit,
    onImportAutoEqClick: () -> Unit,
    onClearAutoEq: () -> Unit,
    onCrossfadeChange: (Int) -> Unit,
    onSetSleepMinutes: (Int) -> Unit,
    onSetSleepAfterTrack: () -> Unit,
) {
    val colors = LocalRustTuneColors.current

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = colors.surfaceElevated,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("音效与均衡器", style = MaterialTheme.typography.headlineMedium, color = colors.contentPrimary)
                    Text(
                        "当前绑定设备：${state.activeDeviceKey}（切换耳机自动生效）",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.contentSecondary,
                    )
                }
                Switch(checked = state.eqEnabled, onCheckedChange = onToggleEq)
            }

            // Presets
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(vertical = 2.dp)) {
                items(EQ_PRESETS) { (label, key) ->
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .background(colors.surfaceSecondary)
                            .clickable { onApplyPreset(key) }
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        Text(label, style = MaterialTheme.typography.bodyMedium, color = colors.contentPrimary)
                    }
                }
            }

            // 10-band EQ sliders
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                state.eqBands.take(10).forEachIndexed { idx, gain ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "${BAND_LABELS[idx]}Hz",
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.contentSecondary,
                            modifier = Modifier.padding(end = 8.dp),
                        )
                        Slider(
                            value = gain,
                            onValueChange = { onBandChange(idx, it) },
                            valueRange = -12f..12f,
                            enabled = state.eqEnabled,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = "%+.1f".format(gain),
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.contentPrimary,
                        )
                    }
                }
            }

            // Preamp (-12dB..+12dB), L/R Balance & Mono Downmix
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "前置增益 (Preamp)：${"%+.1f".format(state.preampDb)} dB",
                        style = MaterialTheme.typography.titleMedium,
                        color = colors.contentPrimary,
                        modifier = Modifier.weight(1f),
                    )
                    if (kotlin.math.abs(state.preampDb) > 0.05f) {
                        Text(
                            text = "归零",
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.accentSignal,
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { onPreampChange(0f) }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
                Slider(
                    value = state.preampDb.coerceIn(-12f, 12f),
                    onValueChange = onPreampChange,
                    valueRange = -12f..12f,
                )

                val balanceText = when {
                    kotlin.math.abs(state.balance) < 0.04f -> "居中"
                    state.balance < 0f -> "偏左 ${(-state.balance * 100).toInt()}%"
                    else -> "偏右 ${(state.balance * 100).toInt()}%"
                }
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "左右声道平衡（L ← 居中 → R）：$balanceText",
                        style = MaterialTheme.typography.titleMedium,
                        color = colors.contentPrimary,
                        modifier = Modifier.weight(1f),
                    )
                    if (kotlin.math.abs(state.balance) >= 0.04f) {
                        Text(
                            text = "居中",
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.accentSignal,
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { onBalanceChange(0f) }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
                Slider(
                    value = state.balance.coerceIn(-1f, 1f),
                    onValueChange = { raw ->
                        // Gentle magnetic snap to center when near 0
                        onBalanceChange(if (kotlin.math.abs(raw) < 0.05f) 0f else raw)
                    },
                    valueRange = -1f..1f,
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(colors.surfaceSecondary)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "单声道合并（单耳佩戴优化）",
                            style = MaterialTheme.typography.titleMedium,
                            color = colors.contentPrimary,
                        )
                        Text(
                            text = "将左右声道等功率混合，单只耳机也能听全人声与伴奏",
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.contentSecondary,
                        )
                    }
                    Switch(checked = state.mono, onCheckedChange = onMonoChange)
                }
            }

            // AutoEQ Parametric .txt import
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Button(onClick = onImportAutoEqClick, modifier = Modifier.weight(1f)) {
                    Text(if (state.autoeqName != null) "更换 AutoEQ (${state.autoeqName})" else "导入 AutoEQ 耳机调音 (.txt)")
                }
                if (state.autoeqName != null) {
                    OutlinedButton(onClick = onClearAutoEq) { Text("清除") }
                }
            }

            // Crossfade
            Column {
                Text(
                    "切歌淡入淡出（Crossfade）：${state.crossfadeMs / 1000} 秒（0 秒为纯无缝拼接）",
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.contentPrimary,
                )
                Slider(
                    value = (state.crossfadeMs / 1000f),
                    onValueChange = { onCrossfadeChange((it.toInt()) * 1000) },
                    valueRange = 0f..12f,
                )
            }

            // Sleep Timer
            Column {
                val progress by PlayerStateHolder.progress.collectAsState()
                val isCountdownActive = progress.sleepTimerSecs > 0L
                val isAfterTrackActive = state.sleepAfterTrack && !isCountdownActive
                val isTimerOff = !isCountdownActive && !isAfterTrackActive
                val timerStatus = when {
                    isCountdownActive -> "（剩余 ${progress.sleepTimerSecs / 60} 分 ${progress.sleepTimerSecs % 60} 秒）"
                    isAfterTrackActive -> "（播完本曲后自动暂停）"
                    else -> ""
                }
                Text("定时关闭$timerStatus", style = MaterialTheme.typography.titleMedium, color = colors.contentPrimary)
                Spacer(modifier = Modifier.height(8.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(listOf("关闭" to 0, "15 分钟" to 15, "30 分钟" to 30, "60 分钟" to 60)) { (label, mins) ->
                        val selected = (mins == 0 && isTimerOff)
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(16.dp))
                                .background(if (selected) colors.accentSignal else colors.surfaceSecondary)
                                .clickable { onSetSleepMinutes(mins) }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (selected) androidx.compose.ui.graphics.Color.White else colors.contentPrimary,
                            )
                        }
                    }
                    item {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(16.dp))
                                .background(if (isAfterTrackActive) colors.accentSignal else colors.surfaceSecondary)
                                .clickable(onClick = onSetSleepAfterTrack)
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                        ) {
                            Text(
                                text = "播完本曲",
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (isAfterTrackActive) androidx.compose.ui.graphics.Color.White else colors.accentSignal,
                            )
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}
