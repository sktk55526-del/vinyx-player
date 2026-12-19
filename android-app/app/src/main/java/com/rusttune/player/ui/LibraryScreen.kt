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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.AddCircleOutline
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.PlaylistRemove
import androidx.compose.material.icons.rounded.QueuePlayNext
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rusttune.player.ui.theme.LocalRustTuneColors
import com.rusttune.player.ui.theme.TrackArtwork
import com.rusttune.player.ui.theme.formatDurationMs
import uniffi.rusttune_core.GroupSummary
import uniffi.rusttune_core.TrackInfo

enum class LibrarySortOption(val label: String) {
    TITLE("按歌名"),
    ARTIST("按歌手"),
    ADDED("最近添加"),
    PLAY_COUNT("播放次数"),
}

@Composable
fun LibraryScreen(
    tracks: List<TrackInfo>,
    albums: List<GroupSummary>,
    artists: List<GroupSummary>,
    folders: List<GroupSummary>,
    currentTrackId: Long?,
    scanStatusText: String?,
    onScanClick: () -> Unit,
    onImportFilesClick: () -> Unit,
    onPlayTracks: (List<TrackInfo>, Int) -> Unit,
    onShufflePlayTracks: (List<TrackInfo>) -> Unit,
    onPlayNext: (TrackInfo) -> Unit,
    onAddToQueue: (TrackInfo) -> Unit,
    onToggleFavorite: (Long) -> Unit,
    onEditTags: (TrackInfo) -> Unit,
    onShowTrackInfo: (TrackInfo) -> Unit,
    onFetchOnlineMetadata: (TrackInfo) -> Unit,
    onAddToPlaylist: (TrackInfo) -> Unit,
    onLoadGroupTracks: (String, String) -> List<TrackInfo>,
) {
    val colors = LocalRustTuneColors.current
    val segments = listOf("歌曲", "专辑", "歌手", "文件夹")
    var selectedSegment by remember { mutableIntStateOf(0) }
    var activeGroup by remember { mutableStateOf<Pair<String, String>?>(null) }
    var sortOption by remember { mutableStateOf(LibrarySortOption.TITLE) }

    BackHandler(enabled = activeGroup != null) {
        activeGroup = null
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.surfacePrimary)
    ) {
        // Top Header (Apple HIG LargeTitle + single clean action)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (activeGroup != null) {
                IconButton(onClick = { activeGroup = null }) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "返回",
                        tint = colors.contentPrimary,
                    )
                }
                Text(
                    text = activeGroup!!.second,
                    style = MaterialTheme.typography.headlineMedium,
                    color = colors.contentPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            } else {
                Text(
                    text = "曲库",
                    style = MaterialTheme.typography.headlineLarge,
                    color = colors.contentPrimary,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onImportFilesClick) {
                    Icon(
                        imageVector = Icons.Rounded.AddCircleOutline,
                        contentDescription = "手动导入本地歌曲",
                        tint = colors.contentPrimary,
                    )
                }
                IconButton(onClick = onScanClick) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "扫描本地音乐",
                        tint = colors.accentSignal,
                    )
                }
            }
        }

        if (scanStatusText != null) {
            Text(
                text = scanStatusText,
                style = MaterialTheme.typography.labelMedium,
                color = colors.contentSecondary,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 2.dp),
            )
        }

        if (activeGroup == null) {
            // Capsule Segmented Filter
            LazyRow(
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(segments) { idx, label ->
                    val selected = idx == selectedSegment
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(20.dp))
                            .background(if (selected) colors.contentPrimary else colors.surfaceSecondary)
                            .clickable { selectedSegment = idx }
                            .padding(horizontal = 18.dp, vertical = 10.dp),
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (selected) colors.surfacePrimary else colors.contentPrimary,
                        )
                    }
                }
            }
        }

        AnimatedContent(
            targetState = activeGroup to selectedSegment,
            transitionSpec = {
                val enteringDetail = targetState.first != null && initialState.first == null
                val leavingDetail = targetState.first == null && initialState.first != null
                when {
                    enteringDetail -> (slideInHorizontally { it / 3 } + fadeIn()) togetherWith (slideOutHorizontally { -it / 5 } + fadeOut())
                    leavingDetail -> (slideInHorizontally { -it / 3 } + fadeIn()) togetherWith (slideOutHorizontally { it / 3 } + fadeOut())
                    else -> fadeIn() togetherWith fadeOut()
                }
            },
            label = "libraryContent",
            modifier = Modifier.weight(1f),
        ) { (groupFilter, seg) ->
            val rawTracks = remember(groupFilter, tracks) {
                if (groupFilter != null) onLoadGroupTracks(groupFilter.first, groupFilter.second) else tracks
            }
            val displayedTracks = remember(rawTracks, sortOption) {
                when (sortOption) {
                    LibrarySortOption.TITLE -> rawTracks.sortedBy { it.title.lowercase() }
                    LibrarySortOption.ARTIST -> rawTracks.sortedWith(
                        compareBy<TrackInfo> { it.artist.lowercase() }.thenBy { it.title.lowercase() }
                    )
                    LibrarySortOption.ADDED -> rawTracks.sortedByDescending { it.addedAt }
                    LibrarySortOption.PLAY_COUNT -> rawTracks.sortedByDescending { it.playCount }
                }
            }

            if (groupFilter != null || seg == 0) {
                if (displayedTracks.isEmpty()) {
                    EmptyLibraryNotice(onScanClick = onScanClick, onImportFilesClick = onImportFilesClick)
                } else {
                    LazyColumn(
                        contentPadding = PaddingValues(bottom = 148.dp, top = 4.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        item(key = "library_quick_actions") {
                            LibraryQuickActionBar(
                                trackCount = displayedTracks.size,
                                sortOption = sortOption,
                                onSortChange = { sortOption = it },
                                onPlayAll = { onPlayTracks(displayedTracks, 0) },
                                onShuffleAll = { onShufflePlayTracks(displayedTracks) },
                            )
                        }
                        itemsIndexed(displayedTracks, key = { _, t -> t.id }) { index, track ->
                            TrackRowItem(
                                track = track,
                                isPlaying = track.id == currentTrackId,
                                onClick = { onPlayTracks(displayedTracks, index) },
                                onToggleFavorite = { onToggleFavorite(track.id) },
                                onPlayNext = { onPlayNext(track) },
                                onAddToQueue = { onAddToQueue(track) },
                                onEditTags = { onEditTags(track) },
                                onShowTrackInfo = { onShowTrackInfo(track) },
                                onFetchOnlineMetadata = { onFetchOnlineMetadata(track) },
                                onAddToPlaylist = { onAddToPlaylist(track) },
                            )
                        }
                    }
                }
            } else {
                val (kind, groups) = when (seg) {
                    1 -> "album" to albums
                    2 -> "artist" to artists
                    else -> "folder" to folders
                }
                if (groups.isEmpty()) {
                    EmptyLibraryNotice(onScanClick = onScanClick, onImportFilesClick = onImportFilesClick)
                } else {
                    LazyColumn(
                        contentPadding = PaddingValues(bottom = 148.dp, top = 4.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(groups, key = { it.name }) { group ->
                            GroupRowItem(
                                group = group,
                                onClick = { activeGroup = kind to group.name },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LibraryQuickActionBar(
    trackCount: Int,
    sortOption: LibrarySortOption,
    onSortChange: (LibrarySortOption) -> Unit,
    onPlayAll: () -> Unit,
    onShuffleAll: () -> Unit,
) {
    val colors = LocalRustTuneColors.current
    var sortMenuExpanded by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(20.dp))
                .background(colors.accentSignal)
                .clickable(onClick = onPlayAll)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Rounded.PlayArrow,
                contentDescription = "全部播放",
                tint = androidx.compose.ui.graphics.Color.White,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = "全部播放 ($trackCount)",
                style = MaterialTheme.typography.labelLarge,
                color = androidx.compose.ui.graphics.Color.White,
            )
        }

        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(20.dp))
                .background(colors.surfaceSecondary)
                .clickable(onClick = onShuffleAll)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Rounded.Shuffle,
                contentDescription = "随机播放全部",
                tint = colors.contentPrimary,
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = "随机",
                style = MaterialTheme.typography.labelLarge,
                color = colors.contentPrimary,
            )
        }

        Spacer(modifier = Modifier.weight(1f))

        Box {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .background(colors.surfaceSecondary)
                    .clickable { sortMenuExpanded = true }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.Sort,
                    contentDescription = "排序方式",
                    tint = colors.contentSecondary,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = sortOption.label,
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.contentPrimary,
                )
            }
            DropdownMenu(expanded = sortMenuExpanded, onDismissRequest = { sortMenuExpanded = false }) {
                LibrarySortOption.entries.forEach { opt ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = opt.label,
                                color = if (opt == sortOption) colors.accentSignal else colors.contentPrimary,
                            )
                        },
                        onClick = {
                            sortMenuExpanded = false
                            onSortChange(opt)
                        },
                    )
                }
            }
        }
    }
}

@Composable
fun TrackRowItem(
    track: TrackInfo,
    isPlaying: Boolean,
    onClick: () -> Unit,
    onToggleFavorite: () -> Unit,
    onEditTags: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onPlayNext: (() -> Unit)? = null,
    onAddToQueue: (() -> Unit)? = null,
    onRemoveFromPlaylist: (() -> Unit)? = null,
    onShowTrackInfo: (() -> Unit)? = null,
    onFetchOnlineMetadata: (() -> Unit)? = null,
) {
    val colors = LocalRustTuneColors.current
    var menuExpanded by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TrackArtwork(coverPath = track.coverPath, size = 48.dp, cornerRadius = 8.dp)
        Spacer(modifier = Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (isPlaying) {
                    Icon(
                        imageVector = Icons.Rounded.GraphicEq,
                        contentDescription = "正在播放",
                        tint = colors.accentSignal,
                        modifier = Modifier.size(16.dp).padding(end = 4.dp),
                    )
                }
                Text(
                    text = track.title,
                    style = MaterialTheme.typography.titleMedium,
                    color = if (isPlaying) colors.accentSignal else colors.contentPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "${track.artist} · ${track.album} · ${formatDurationMs(track.durationMs.toLong())}",
                style = MaterialTheme.typography.bodyMedium,
                color = colors.contentSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = onToggleFavorite) {
            Icon(
                imageVector = if (track.isFavorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                contentDescription = if (track.isFavorite) "取消收藏" else "收藏歌曲",
                tint = if (track.isFavorite) colors.accentSignal else colors.contentSecondary,
            )
        }
        Box {
            IconButton(onClick = { menuExpanded = true }) {
                Icon(
                    imageVector = Icons.Rounded.MoreVert,
                    contentDescription = "更多操作",
                    tint = colors.contentSecondary,
                )
            }
            DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                if (onPlayNext != null) {
                    DropdownMenuItem(
                        text = { Text("下一首播放 (插播)") },
                        leadingIcon = { Icon(Icons.Rounded.QueuePlayNext, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            onPlayNext()
                        },
                    )
                }
                if (onAddToQueue != null) {
                    DropdownMenuItem(
                        text = { Text("加入播放队列") },
                        leadingIcon = { Icon(Icons.AutoMirrored.Rounded.QueueMusic, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            onAddToQueue()
                        },
                    )
                }
                DropdownMenuItem(
                    text = { Text("加入歌单") },
                    leadingIcon = { Icon(Icons.Rounded.PlaylistAdd, contentDescription = null) },
                    onClick = {
                        menuExpanded = false
                        onAddToPlaylist()
                    },
                )
                if (onRemoveFromPlaylist != null) {
                    DropdownMenuItem(
                        text = { Text("从歌单移除") },
                        leadingIcon = { Icon(Icons.Rounded.PlaylistRemove, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            onRemoveFromPlaylist()
                        },
                    )
                }
                DropdownMenuItem(
                    text = { Text("编辑标签与封面") },
                    leadingIcon = { Icon(Icons.Rounded.Edit, contentDescription = null) },
                    onClick = {
                        menuExpanded = false
                        onEditTags()
                    },
                )
                if (onFetchOnlineMetadata != null) {
                    DropdownMenuItem(
                        text = { Text("联网匹配封面与歌词") },
                        leadingIcon = { Icon(Icons.Rounded.CloudDownload, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            onFetchOnlineMetadata()
                        },
                    )
                }
                if (onShowTrackInfo != null) {
                    DropdownMenuItem(
                        text = { Text("歌曲详情") },
                        leadingIcon = { Icon(Icons.Rounded.Info, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            onShowTrackInfo()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun GroupRowItem(group: GroupSummary, onClick: () -> Unit) {
    val colors = LocalRustTuneColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TrackArtwork(coverPath = group.coverPath, size = 52.dp, cornerRadius = 10.dp)
        Spacer(modifier = Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = group.name,
                style = MaterialTheme.typography.titleMedium,
                color = colors.contentPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "${group.subtitle} · ${group.trackCount} 首",
                style = MaterialTheme.typography.bodyMedium,
                color = colors.contentSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun EmptyLibraryNotice(onScanClick: () -> Unit, onImportFilesClick: () -> Unit) {
    val colors = LocalRustTuneColors.current
    Box(modifier = Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = "曲库还是空的",
                style = MaterialTheme.typography.headlineMedium,
                color = colors.contentPrimary,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "点击扫描自动发现手机里的本地无损音乐，或直接手动选择音频文件导入",
                style = MaterialTheme.typography.bodyMedium,
                color = colors.contentSecondary,
            )
            Spacer(modifier = Modifier.height(20.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(24.dp))
                        .background(colors.accentSignal)
                        .clickable(onClick = onScanClick)
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                ) {
                    Text(text = "一键扫描曲库", color = androidx.compose.ui.graphics.Color.White)
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(24.dp))
                        .background(colors.surfaceSecondary)
                        .clickable(onClick = onImportFilesClick)
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                ) {
                    Text(text = "手动导入歌曲", color = colors.contentPrimary)
                }
            }
        }
    }
}
