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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rusttune.player.PlayerUiState
import com.rusttune.player.ui.theme.LocalRustTuneColors
import uniffi.rusttune_core.TrackInfo

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QueueSheet(
    state: PlayerUiState,
    trackById: Map<Long, TrackInfo>,
    onDismiss: () -> Unit,
    onCreateQueue: (String) -> Unit,
    onSwitchQueue: (String) -> Unit,
    onDeleteQueue: (String) -> Unit,
    onMoveItem: (Int, Int) -> Unit,
    onRemoveItem: (Int) -> Unit,
    onPlayAtIndex: (List<Long>, Int) -> Unit,
) {
    val colors = LocalRustTuneColors.current
    var showCreate by remember { mutableStateOf(false) }
    var newQueueName by remember { mutableStateOf("") }
    val activeQueue = state.queues.firstOrNull { it.id == state.activeQueueId }
    val listState = rememberLazyListState()

    LaunchedEffect(state.activeQueueId, activeQueue?.currentIndex) {
        val target = ((activeQueue?.currentIndex?.toInt() ?: 0) - 1).coerceAtLeast(0)
        val total = activeQueue?.trackIds?.size ?: 0
        if (total > 0 && target < total) {
            listState.scrollToItem(target)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = colors.surfaceElevated,
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("多播放队列", style = MaterialTheme.typography.headlineMedium, color = colors.contentPrimary, modifier = Modifier.weight(1f))
                IconButton(onClick = { showCreate = true }) {
                    Icon(Icons.Rounded.Add, contentDescription = "新建播放队列", tint = colors.accentSignal)
                }
            }

            // Browser-tab style multi-queue switcher
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(vertical = 8.dp)) {
                items(state.queues, key = { it.id }) { q ->
                    val selected = q.id == state.activeQueueId
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(18.dp))
                            .background(if (selected) colors.accentSignal else colors.surfaceSecondary)
                            .clickable { onSwitchQueue(q.id) }
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "${q.name} (${q.trackIds.size})",
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (selected) androidx.compose.ui.graphics.Color.White else colors.contentPrimary,
                        )
                        if (q.id != "default") {
                            Spacer(modifier = Modifier.width(6.dp))
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "删除队列",
                                tint = if (selected) androidx.compose.ui.graphics.Color.White.copy(alpha = 0.85f) else colors.contentSecondary,
                                modifier = Modifier
                                    .size(16.dp)
                                    .clickable { onDeleteQueue(q.id) },
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            val ids = activeQueue?.trackIds ?: emptyList()
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxWidth().height(340.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                itemsIndexed(ids) { idx, tid ->
                    val track = trackById[tid]
                    val isCurrent = idx == activeQueue?.currentIndex?.toInt()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onPlayAtIndex(ids, idx) }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = track?.title ?: "Track #$tid",
                                style = MaterialTheme.typography.titleMedium,
                                color = if (isCurrent) colors.accentSignal else colors.contentPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = track?.artist ?: "",
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.contentSecondary,
                                maxLines = 1,
                            )
                        }
                        IconButton(onClick = { if (idx > 0) onMoveItem(idx, idx - 1) }, enabled = idx > 0) {
                            Icon(Icons.Rounded.ArrowUpward, contentDescription = "上移", tint = colors.contentSecondary)
                        }
                        IconButton(onClick = { if (idx + 1 < ids.size) onMoveItem(idx, idx + 1) }, enabled = idx + 1 < ids.size) {
                            Icon(Icons.Rounded.ArrowDownward, contentDescription = "下移", tint = colors.contentSecondary)
                        }
                        IconButton(onClick = { onRemoveItem(idx) }) {
                            Icon(Icons.Rounded.Close, contentDescription = "移出队列", tint = colors.contentSecondary)
                        }
                    }
                }
            }
        }
    }

    if (showCreate) {
        AlertDialog(
            onDismissRequest = { showCreate = false },
            title = { Text("新建播放队列") },
            text = {
                OutlinedTextField(
                    value = newQueueName,
                    onValueChange = { newQueueName = it },
                    placeholder = { Text("例如：通勤 / 睡前 / 运动") },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (newQueueName.isNotBlank()) {
                            onCreateQueue(newQueueName.trim())
                            newQueueName = ""
                            showCreate = false
                        }
                    },
                ) { Text("创建") }
            },
            dismissButton = { TextButton(onClick = { showCreate = false }) { Text("取消") } },
        )
    }
}
