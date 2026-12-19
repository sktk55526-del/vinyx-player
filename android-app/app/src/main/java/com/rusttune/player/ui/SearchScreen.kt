package com.rusttune.player.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.rusttune.player.ui.theme.LocalRustTuneColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.rusttune_core.TrackInfo

@Composable
fun SearchScreen(
    currentTrackId: Long?,
    onSearch: (String) -> List<TrackInfo>,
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
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<TrackInfo>>(emptyList()) }

    LaunchedEffect(query) {
        results = withContext(Dispatchers.IO) { onSearch(query) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.surfacePrimary),
    ) {
        Text(
            text = "搜索",
            style = MaterialTheme.typography.headlineLarge,
            color = colors.contentPrimary,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
        )
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("搜歌名、歌手、专辑或文件夹…") },
            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { query = "" }) {
                        Icon(Icons.Rounded.Clear, contentDescription = "清除搜索")
                    }
                }
            },
            singleLine = true,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp),
        )
        Spacer(modifier = Modifier.height(10.dp))
        LazyColumn(contentPadding = PaddingValues(bottom = 148.dp)) {
            itemsIndexed(results, key = { _, t -> t.id }) { idx, track ->
                TrackRowItem(
                    track = track,
                    isPlaying = track.id == currentTrackId,
                    onClick = { onPlayTracks(results, idx) },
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
}
