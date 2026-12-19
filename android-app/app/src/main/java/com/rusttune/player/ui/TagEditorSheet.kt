package com.rusttune.player.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.rusttune.player.ui.theme.LocalRustTuneColors
import com.rusttune.player.ui.theme.TrackArtwork
import uniffi.rusttune_core.TrackInfo

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TagEditorSheet(
    track: TrackInfo,
    pickedCoverPath: String?,
    onPickCoverClick: () -> Unit,
    onFetchOnlineClick: () -> Unit,
    onSave: (title: String, artist: String, album: String, year: Int?) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalRustTuneColors.current
    var title by remember(track.id) { mutableStateOf(track.title) }
    var artist by remember(track.id) { mutableStateOf(track.artist) }
    var album by remember(track.id) { mutableStateOf(track.album) }
    var yearStr by remember(track.id) { mutableStateOf(if (track.year > 0u) track.year.toString() else "") }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = colors.surfaceElevated,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("编辑歌曲标签与封面", style = MaterialTheme.typography.headlineMedium, color = colors.contentPrimary)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                TrackArtwork(coverPath = pickedCoverPath ?: track.coverPath, size = 72.dp, cornerRadius = 12.dp)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = onPickCoverClick) {
                        Text("从相册更换专辑封面")
                    }
                    OutlinedButton(onClick = onFetchOnlineClick) {
                        Text("联网匹配封面与歌词")
                    }
                }
            }
            OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("歌曲名") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = artist, onValueChange = { artist = it }, label = { Text("歌手") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = album, onValueChange = { album = it }, label = { Text("专辑") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = yearStr, onValueChange = { yearStr = it }, label = { Text("年份") }, singleLine = true, modifier = Modifier.fillMaxWidth())

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = onDismiss, modifier = Modifier.weight(1f)) { Text("取消") }
                Button(
                    onClick = { onSave(title.trim(), artist.trim(), album.trim(), yearStr.trim().toIntOrNull()) },
                    modifier = Modifier.weight(1f),
                ) { Text("写回音频文件") }
            }
            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}
