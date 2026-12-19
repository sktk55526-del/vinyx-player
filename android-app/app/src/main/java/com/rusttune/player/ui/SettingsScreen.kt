package com.rusttune.player.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.Vibration
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.rusttune.player.ui.theme.LocalRustTuneColors

@Composable
fun SettingsScreen(
    currentVersionText: String,
    updateUrl: String,
    useChinaMirror: Boolean,
    updateStatusText: String?,
    updateProgress: Float?,
    minDurationSecs: Int,
    shakeToSkip: Boolean,
    allowOnlineMatch: Boolean,
    batchMatchStatus: String?,
    batchMatchProgress: Float?,
    customScanFolders: List<String>,
    excludedFolders: List<String>,
    activeDeviceKey: String,
    onUpdateUrlChange: (String) -> Unit,
    onUseChinaMirrorChange: (Boolean) -> Unit,
    onCheckUpdateClick: (Boolean) -> Unit,
    onAddScanFolderClick: () -> Unit,
    onRemoveScanFolder: (String) -> Unit,
    onImportFilesClick: () -> Unit,
    onMinDurationChange: (Int) -> Unit,
    onShakeToSkipChange: (Boolean) -> Unit,
    onAllowOnlineMatchChange: (Boolean) -> Unit,
    onBatchMatchClick: () -> Unit,
    onCancelBatchMatchClick: () -> Unit,
    onAddExcludedFolder: (String) -> Unit,
    onRemoveExcludedFolder: (String) -> Unit,
) {
    val colors = LocalRustTuneColors.current
    var newPattern by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.surfacePrimary),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 148.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            Text(
                text = "设置",
                style = MaterialTheme.typography.headlineLarge,
                color = colors.contentPrimary,
            )
        }

        // Offline Privacy Badge
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(colors.surfaceSecondary)
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Rounded.VerifiedUser,
                    contentDescription = null,
                    tint = colors.accentSignal,
                )
                Column(modifier = Modifier.padding(start = 12.dp)) {
                    Text("零广告 · 零追踪", style = MaterialTheme.typography.titleMedium, color = colors.contentPrimary)
                    Text(
                        "留声（Vinyx）$currentVersionText 纯净无广告，仅在你手动点击「检查更新」时请求下方你指定的更新源。当前音效设备：$activeDeviceKey",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.contentSecondary,
                    )
                }
            }
        }

        // In-App One-Tap Update Card (LAN or Online JSON)
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(colors.surfaceSecondary)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.SystemUpdate, contentDescription = null, tint = colors.accentSignal)
                    Text(
                        "一键检查更新（局域网 / 在线）",
                        style = MaterialTheme.typography.titleMedium,
                        color = colors.contentPrimary,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
                OutlinedTextField(
                    value = updateUrl,
                    onValueChange = onUpdateUrlChange,
                    label = { Text("更新源地址 (version.json)") },
                    placeholder = { Text("https://raw.githubusercontent.com/.../version.json") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = { onUpdateUrlChange("https://raw.githubusercontent.com/sktk55526-del/vinyx-player/main/version.json") },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("GitHub 远程源", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = { onUpdateUrlChange("http://192.168.2.63:8765/version.json") },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("电脑局域网源", maxLines = 1)
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "国内加速下载（自动切换 GitHub 镜像）",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.contentPrimary,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(checked = useChinaMirror, onCheckedChange = onUseChinaMirrorChange)
                }
                if (updateProgress != null) {
                    LinearProgressIndicator(
                        progress = { updateProgress },
                        color = colors.accentSignal,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (updateStatusText != null) {
                    Text(updateStatusText, style = MaterialTheme.typography.labelMedium, color = colors.contentSecondary)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = { onCheckUpdateClick(false) },
                        enabled = updateProgress == null,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("检查更新")
                    }
                    OutlinedButton(
                        onClick = { onCheckUpdateClick(true) },
                        enabled = updateProgress == null,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("强制拉取最新包")
                    }
                }
            }
        }

        // Custom Scan Folders & Manual Song Import
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(colors.surfaceSecondary)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("音乐导入与扫描目录", style = MaterialTheme.typography.titleMedium, color = colors.contentPrimary)
                Text(
                    "默认扫描 Music 与 Download 目录；你也可以自由勾选手机任意文件夹，或直接手动挑选音频文件导入。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.contentSecondary,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(onClick = onAddScanFolderClick, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Rounded.CreateNewFolder, contentDescription = null)
                        Text(" 选择文件夹", modifier = Modifier.padding(start = 4.dp))
                    }
                    OutlinedButton(onClick = onImportFilesClick, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Rounded.AudioFile, contentDescription = null)
                        Text(" 导入歌曲", modifier = Modifier.padding(start = 4.dp))
                    }
                }
            }
        }

        if (customScanFolders.isNotEmpty()) {
            item {
                Text("已勾选的自定义扫描目录", style = MaterialTheme.typography.titleMedium, color = colors.contentPrimary)
            }
            items(customScanFolders, key = { "scan_$it" }) { folderPath ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.surfaceSecondary)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Rounded.Folder, contentDescription = null, tint = colors.accentSignal)
                    Text(
                        text = folderPath,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.contentPrimary,
                        modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                    )
                    IconButton(onClick = { onRemoveScanFolder(folderPath) }) {
                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "移除扫描目录", tint = colors.contentSecondary)
                    }
                }
            }
        }

        // Online Cover & Lyrics Matching Card
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(colors.surfaceSecondary)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Rounded.CloudDownload, contentDescription = null, tint = colors.accentSignal)
                    Column(modifier = Modifier.weight(1f).padding(horizontal = 10.dp)) {
                        Text("在线封面与歌词匹配", style = MaterialTheme.typography.titleMedium, color = colors.contentPrimary)
                        Text(
                            "仅在你手动点击匹配时联网请求 LRCLIB / iTunes / 网易云公开接口，匹配结果离线持久化保存。",
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.contentSecondary,
                        )
                    }
                    Switch(checked = allowOnlineMatch, onCheckedChange = onAllowOnlineMatchChange)
                }
                if (batchMatchProgress != null) {
                    LinearProgressIndicator(
                        progress = { batchMatchProgress },
                        color = colors.accentSignal,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (batchMatchStatus != null) {
                    Text(batchMatchStatus, style = MaterialTheme.typography.labelMedium, color = colors.contentSecondary)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = onBatchMatchClick,
                        enabled = allowOnlineMatch && batchMatchProgress == null,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("一键补全缺失封面与歌词")
                    }
                    if (batchMatchProgress != null) {
                        OutlinedButton(onClick = onCancelBatchMatchClick) {
                            Text("停止")
                        }
                    }
                }
            }
        }

        // Shake-to-Skip toggle
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(colors.surfaceSecondary)
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Vibration,
                    contentDescription = null,
                    tint = colors.accentSignal,
                )
                Column(modifier = Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text("摇一摇切歌", style = MaterialTheme.typography.titleMedium, color = colors.contentPrimary)
                    Text(
                        "播放时轻摇手机切到下一首（仅前台生效，关闭或退后台零耗电）",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.contentSecondary,
                    )
                }
                Switch(checked = shakeToSkip, onCheckedChange = onShakeToSkipChange)
            }
        }

        // Short audio filter
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(colors.surfaceSecondary)
                    .padding(16.dp),
            ) {
                Text(
                    text = "过滤短音频（跳过微信语音 / 铃声）：${minDurationSecs} 秒",
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.contentPrimary,
                )
                Slider(
                    value = minDurationSecs.toFloat(),
                    onValueChange = { onMinDurationChange(it.toInt()) },
                    valueRange = 0f..90f,
                )
                Text(
                    text = "设为 0 秒则保留所有音频文件；默认过滤 30 秒以下的提示音。",
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.contentSecondary,
                )
            }
        }

        // Folder Blacklist
        item {
            Text("扫描排除目录（黑名单）", style = MaterialTheme.typography.titleMedium, color = colors.contentPrimary)
            Spacer(modifier = Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = newPattern,
                    onValueChange = { newPattern = it },
                    placeholder = { Text("输入文件夹名，例如 Record") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = {
                        if (newPattern.isNotBlank()) {
                            onAddExcludedFolder(newPattern.trim())
                            newPattern = ""
                        }
                    },
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = "添加排除目录", tint = colors.accentSignal)
                }
            }
        }

        items(excludedFolders, key = { it }) { pat ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.surfaceSecondary)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(pat, style = MaterialTheme.typography.bodyLarge, color = colors.contentPrimary, modifier = Modifier.weight(1f))
                IconButton(onClick = { onRemoveExcludedFolder(pat) }) {
                    Icon(Icons.Rounded.DeleteOutline, contentDescription = "移除规则", tint = colors.contentSecondary)
                }
            }
        }
    }
}
