package com.rusttune.player.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FileDownload
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.NewReleases
import androidx.compose.material.icons.rounded.TrendingUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.rusttune.player.ui.theme.LocalRustTuneColors
import com.rusttune.player.ui.theme.TrackArtwork
import uniffi.rusttune_core.PlaylistSummary
import uniffi.rusttune_core.TrackInfo

@Composable
fun PlaylistsScreen(
    favoritesCount: Int,
    playlists: List<PlaylistSummary>,
    currentTrackId: Long?,
    onCreatePlaylist: (String) -> Unit,
    onDeletePlaylist: (Long) -> Unit,
    onRemoveTrackFromPlaylist: (Long, Long) -> Unit,
    onImportM3uClick: () -> Unit,
    onExportM3u: (PlaylistSummary) -> Unit,
    onLoadSmartTracks: (String) -> List<TrackInfo>,
    onLoadPlaylistTracks: (Long) -> List<TrackInfo>,
    onPlayTracks: (List<TrackInfo>, Int) -> Unit,
    onPlayNext: (TrackInfo) -> Unit,
    onAddToQueue: (TrackInfo) -> Unit,
    onToggleFavorite: (Long) -> Unit,
    onEditTags: (TrackInfo) -> Unit,
    onShowTrackInfo: (TrackInfo) -> Unit,
    onFetchOnlineMetadata: (TrackInfo) -> Unit,
    onAddToPlaylist: (TrackInfo) -> Unit,
) {
    val colors = LocalRustTuneColors.current
    var showCreateDialog by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf("") }
    var deletingPlaylist by remember { mutableStateOf<PlaylistSummary?>(null) }
    var detailTitle by remember { mutableStateOf<String?>(null) }
    var detailPlaylistId by remember { mutableStateOf<Long?>(null) }
    var detailTracks by remember { mutableStateOf<List<TrackInfo>>(emptyList()) }

    BackHandler(enabled = detailTitle != null) {
        detailTitle = null
        detailPlaylistId = null
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.surfacePrimary),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (detailTitle != null) {
                IconButton(onClick = { detailTitle = null; detailPlaylistId = null }) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回", tint = colors.contentPrimary)
                }
                Text(
                    text = detailTitle!!,
                    style = MaterialTheme.typography.headlineMedium,
                    color = colors.contentPrimary,
                    modifier = Modifier.weight(1f),
                )
            } else {
                Text(
                    text = "歌单",
                    style = MaterialTheme.typography.headlineLarge,
                    color = colors.contentPrimary,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onImportM3uClick) {
                    Icon(Icons.Rounded.FileUpload, contentDescription = "导入 M3U 歌单", tint = colors.contentPrimary)
                }
                IconButton(onClick = { showCreateDialog = true }) {
                    Icon(Icons.Rounded.Add, contentDescription = "新建歌单", tint = colors.accentSignal)
                }
            }
        }

        AnimatedContent(
            targetState = detailTitle,
            transitionSpec = {
                if (targetState != null) {
                    (slideInHorizontally { it / 3 } + fadeIn()) togetherWith (slideOutHorizontally { -it / 5 } + fadeOut())
                } else {
                    (slideInHorizontally { -it / 3 } + fadeIn()) togetherWith (slideOutHorizontally { it / 3 } + fadeOut())
                }
            },
            label = "playlistDetail",
            modifier = Modifier.weight(1f),
        ) { activeTitle ->
            if (activeTitle != null) {
                LazyColumn(contentPadding = PaddingValues(bottom = 148.dp)) {
                    itemsIndexed(detailTracks, key = { _, t -> t.id }) { idx, track ->
                        val pid = detailPlaylistId
                        TrackRowItem(
                            track = track,
                            isPlaying = track.id == currentTrackId,
                            onClick = { onPlayTracks(detailTracks, idx) },
                            onToggleFavorite = { onToggleFavorite(track.id) },
                            onPlayNext = { onPlayNext(track) },
                            onAddToQueue = { onAddToQueue(track) },
                            onEditTags = { onEditTags(track) },
                            onShowTrackInfo = { onShowTrackInfo(track) },
                            onFetchOnlineMetadata = { onFetchOnlineMetadata(track) },
                            onAddToPlaylist = { onAddToPlaylist(track) },
                            onRemoveFromPlaylist = if (pid != null) {
                                {
                                    onRemoveTrackFromPlaylist(pid, track.id)
                                    detailTracks = detailTracks.filterNot { it.id == track.id }
                                }
                            } else null,
                        )
                    }
                }
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 148.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    // Smart Lists (Favorites + Listening Stats)
                    item {
                        SmartPlaylistCard(
                            icon = Icons.Rounded.Favorite,
                            title = "我喜欢的音乐",
                            subtitle = "$favoritesCount 首收藏",
                            accent = true,
                            onClick = {
                                detailTitle = "我喜欢的音乐"
                                detailTracks = onLoadSmartTracks("favorites")
                            },
                        )
                    }
                    item {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                            StatChipCard(
                                icon = Icons.Rounded.History,
                                label = "最近播放",
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    detailTitle = "最近播放"
                                    detailTracks = onLoadSmartTracks("recent")
                                },
                            )
                            StatChipCard(
                                icon = Icons.Rounded.TrendingUp,
                                label = "最多播放",
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    detailTitle = "最多播放"
                                    detailTracks = onLoadSmartTracks("most")
                                },
                            )
                            StatChipCard(
                                icon = Icons.Rounded.NewReleases,
                                label = "最近添加",
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    detailTitle = "最近添加"
                                    detailTracks = onLoadSmartTracks("added")
                                },
                            )
                        }
                    }

                    item {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "自建歌单（支持导出 .m3u8 备份）",
                            style = MaterialTheme.typography.titleMedium,
                            color = colors.contentSecondary,
                        )
                    }

                    items(playlists, key = { it.id }) { pl ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(colors.surfaceSecondary)
                                .clickable {
                                    detailTitle = pl.name
                                    detailPlaylistId = pl.id
                                    detailTracks = onLoadPlaylistTracks(pl.id)
                                }
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TrackArtwork(coverPath = pl.coverPath, size = 48.dp, cornerRadius = 8.dp)
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(pl.name, style = MaterialTheme.typography.titleMedium, color = colors.contentPrimary)
                                Text("${pl.trackCount} 首歌曲", style = MaterialTheme.typography.bodyMedium, color = colors.contentSecondary)
                            }
                            IconButton(onClick = { onExportM3u(pl) }) {
                                Icon(
                                    imageVector = Icons.Rounded.FileDownload,
                                    contentDescription = "导出 M3U 备份",
                                    tint = colors.contentSecondary,
                                )
                            }
                            IconButton(onClick = { deletingPlaylist = pl }) {
                                Icon(
                                    imageVector = Icons.Rounded.DeleteOutline,
                                    contentDescription = "删除歌单",
                                    tint = colors.contentSecondary,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCreateDialog) {
        AlertDialog(
            onDismissRequest = { showCreateDialog = false },
            title = { Text("新建歌单") },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    placeholder = { Text("例如：夜跑歌单 / 无损精选") },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (newName.isNotBlank()) {
                            onCreatePlaylist(newName.trim())
                            newName = ""
                            showCreateDialog = false
                        }
                    },
                ) { Text("创建") }
            },
            dismissButton = {
                TextButton(onClick = { showCreateDialog = false }) { Text("取消") }
            },
        )
    }

    deletingPlaylist?.let { pl ->
        AlertDialog(
            onDismissRequest = { deletingPlaylist = null },
            title = { Text("删除歌单") },
            text = { Text("确定删除自建歌单「${pl.name}」吗？（不会删除本地音频文件）") },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeletePlaylist(pl.id)
                        deletingPlaylist = null
                    },
                ) { Text("删除", color = colors.accentSignal) }
            },
            dismissButton = {
                TextButton(onClick = { deletingPlaylist = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun SmartPlaylistCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    accent: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalRustTuneColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surfaceSecondary)
            .clickable(onClick = onClick)
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .background(if (accent) colors.accentSignal.copy(alpha = 0.16f) else colors.surfaceElevated)
                .padding(12.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (accent) colors.accentSignal else colors.contentPrimary,
            )
        }
        Spacer(modifier = Modifier.width(14.dp))
        Column {
            Text(title, style = MaterialTheme.typography.titleMedium, color = colors.contentPrimary)
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = colors.contentSecondary)
        }
    }
}

@Composable
private fun StatChipCard(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val colors = LocalRustTuneColors.current
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(colors.surfaceSecondary)
            .clickable(onClick = onClick)
            .padding(vertical = 14.dp, horizontal = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, contentDescription = null, tint = colors.accentSignal)
        Spacer(modifier = Modifier.height(6.dp))
        Text(label, style = MaterialTheme.typography.labelMedium, color = colors.contentPrimary)
    }
}
