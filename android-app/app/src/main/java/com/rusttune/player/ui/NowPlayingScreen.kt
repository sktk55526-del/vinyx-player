package com.rusttune.player.ui

import android.content.Context
import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode as AnimRepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Equalizer
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Lyrics
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.RepeatOne
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.palette.graphics.Palette
import com.rusttune.player.PlayerStateHolder
import com.rusttune.player.PlayerUiState
import com.rusttune.player.RustTuneApp
import com.rusttune.player.ui.theme.LocalRustTuneColors
import com.rusttune.player.ui.theme.TrackArtwork
import com.rusttune.player.ui.theme.formatDurationMs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.rusttune_core.LyricLine
import uniffi.rusttune_core.PlaybackStatus
import uniffi.rusttune_core.RepeatMode
import uniffi.rusttune_core.TrackInfo
import java.io.File
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

@Composable
fun NowPlayingScreen(
    state: PlayerUiState,
    lyrics: List<LyricLine>,
    isFetchingLyrics: Boolean,
    onDismiss: () -> Unit,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrev: () -> Unit,
    onSeek: (Long) -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    onToggleFavorite: (Long) -> Unit,
    onCycleSpeed: () -> Unit,
    onAbLoopTap: (Long) -> Unit,
    onOpenEqSheet: () -> Unit,
    onOpenQueueSheet: () -> Unit,
    onEditTags: (TrackInfo) -> Unit,
    onShowTrackInfo: (TrackInfo) -> Unit,
    onFetchOnlineLyrics: (TrackInfo) -> Unit,
) {
    val track = state.currentTrack ?: return
    val colors = LocalRustTuneColors.current
    val context = LocalContext.current
    val progress by PlayerStateHolder.progress.collectAsState()
    var showLyrics by remember { mutableStateOf(false) }
    var isDraggingSlider by remember { mutableStateOf(false) }
    var sliderDragPos by remember { mutableFloatStateOf(0f) }

    // Per-track lyrics timing offset (persisted in SharedPreferences so aligned .lrc stays synced)
    val prefs = remember(context) { context.getSharedPreferences("rusttune_prefs", Context.MODE_PRIVATE) }
    var lyricOffsetMs by remember(track.id) {
        mutableLongStateOf(prefs.getLong("lyric_offset_${track.id}", 0L))
    }
    fun updateLyricOffset(newOffsetMs: Long) {
        val clamped = newOffsetMs.coerceIn(-30_000L, 30_000L)
        lyricOffsetMs = clamped
        prefs.edit().putLong("lyric_offset_${track.id}", clamped).apply()
    }

    // System Back: close lyrics first if open, otherwise smoothly collapse Now Playing
    BackHandler {
        if (showLyrics) {
            showLyrics = false
        } else {
            onDismiss()
        }
    }

    val effectiveLyricPosMs = (progress.positionMs + lyricOffsetMs).coerceAtLeast(0L)
    val activeLyricIndex = remember(lyrics, effectiveLyricPosMs) {
        if (lyrics.isEmpty()) null else RustTuneApp.instance.core.findActiveLyricIndex(lyrics, effectiveLyricPosMs.toULong())?.toInt()
    }

    // Extract dominant ambient colors asynchronously on Default dispatcher (zero main-thread jank!)
    var targetColors by remember { mutableStateOf(Color(0xFF1E1B2E) to Color(0xFF101014)) }
    LaunchedEffect(track.coverPath) {
        val extracted = withContext(Dispatchers.Default) {
            val f = track.coverPath?.let { File(it) }?.takeIf { it.exists() }
            val bmp = f?.let { runCatching { BitmapFactory.decodeFile(it.absolutePath) }.getOrNull() }
            if (bmp != null) {
                val palette = Palette.from(bmp).generate()
                val c1 = Color(palette.getDarkVibrantColor(palette.getDarkMutedColor(0xFF1D1E2C.toInt())))
                val c2 = Color(palette.getMutedColor(palette.getDominantColor(0xFF121218.toInt())))
                c1 to c2
            } else {
                Color(0xFF1E1B2E) to Color(0xFF101014)
            }
        }
        targetColors = extracted
    }
    val ambientColor1 by animateColorAsState(targetColors.first, tween(600), label = "ambient1")
    val ambientColor2 by animateColorAsState(targetColors.second, tween(600), label = "ambient2")

    val infinite = rememberInfiniteTransition(label = "ambientFlow")
    val phase by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 6.28318f,
        animationSpec = infiniteRepeatable(tween(14000, easing = LinearEasing), AnimRepeatMode.Restart),
        label = "phase",
    )

    var swipeDragSum by remember { mutableFloatStateOf(0f) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0B0B0E))
            .pointerInput(Unit) {
                detectVerticalDragGestures(
                    onDragEnd = {
                        if (swipeDragSum > 140f) onDismiss()
                        swipeDragSum = 0f
                    },
                    onDragCancel = { swipeDragSum = 0f },
                    onVerticalDrag = { _, dragAmount ->
                        if (dragAmount > 0) swipeDragSum += dragAmount
                    },
                )
            },
    ) {
        // Subtle animated cover-flow backdrop + guaranteed 45% dark dimming veil
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cx = size.width * (0.5f + 0.18f * cos(phase))
            val cy = size.height * (0.35f + 0.12f * sin(phase))
            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(ambientColor1.copy(alpha = 0.72f), ambientColor2.copy(alpha = 0.35f), Color(0xFF0A0A0D)),
                    center = Offset(cx, cy),
                    radius = size.maxDimension * 0.85f,
                )
            )
            drawRect(Color.Black.copy(alpha = 0.45f))
        }

        val duration = progress.durationMs.coerceAtLeast(1L)
        val sliderValue = if (isDraggingSlider) sliderDragPos else progress.positionMs.toFloat().coerceIn(0f, duration.toFloat())

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            val isLandscape = maxWidth > maxHeight

            if (isLandscape) {
                // Landscape Car-Screen 2-column layout:
                // Left column = Cover + Hi-Res badge + 120Hz spectrum (or Lyrics)
                // Right column = Top bar + Title + Scrubber + Large driver-friendly controls + Utility bar
                val artSize = (maxHeight - 128.dp).coerceIn(136.dp, 240.dp)
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 24.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .weight(0.45f)
                            .fillMaxHeight(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Crossfade(targetState = showLyrics, label = "landscapeCoverLyrics") { lyricsMode ->
                            if (!lyricsMode) {
                                CoverAndSpectrumHero(
                                    track = track,
                                    artSize = artSize,
                                    spectrumBars = progress.spectrumBars,
                                    isPlaying = state.status == PlaybackStatus.PLAYING,
                                    accentColor = colors.accentSignal,
                                    onCoverClick = { showLyrics = true },
                                )
                            } else {
                                BilingualLyricsView(
                                    lyrics = lyrics,
                                    activeIndex = activeLyricIndex,
                                    lyricOffsetMs = lyricOffsetMs,
                                    isFetching = isFetchingLyrics,
                                    accentColor = colors.accentSignal,
                                    onAdjustOffset = { delta -> updateLyricOffset(lyricOffsetMs + delta) },
                                    onResetOffset = { updateLyricOffset(0L) },
                                    onFetchOnline = { onFetchOnlineLyrics(track) },
                                    onLineClick = { line -> onSeek((line.timeMs.toLong() - lyricOffsetMs).coerceAtLeast(0L)) },
                                    onEmptyTap = { showLyrics = false },
                                )
                            }
                        }
                    }

                    Column(
                        modifier = Modifier
                            .weight(0.55f)
                            .fillMaxHeight(),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        // Top bar
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconButton(onClick = onDismiss) {
                                Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = "收起播放页", tint = Color.White)
                            }
                            Text(
                                text = if (showLyrics) "同步歌词 · 车机横屏" else "正在播放 · 车机横屏",
                                style = MaterialTheme.typography.titleMedium,
                                color = Color.White.copy(alpha = 0.85f),
                                textAlign = TextAlign.Center,
                                modifier = Modifier.weight(1f),
                            )
                            SleepTimerBadge(
                                sleepTimerSecs = progress.sleepTimerSecs,
                                sleepAfterTrack = state.sleepAfterTrack,
                                accentColor = colors.accentSignal,
                                onClick = onOpenEqSheet,
                            )
                            IconButton(onClick = { onShowTrackInfo(track) }) {
                                Icon(Icons.Rounded.Info, contentDescription = "歌曲详情", tint = Color.White.copy(alpha = 0.85f))
                            }
                            IconButton(onClick = { onEditTags(track) }) {
                                Icon(Icons.Rounded.Edit, contentDescription = "编辑标签与封面", tint = Color.White.copy(alpha = 0.85f))
                            }
                        }

                        // Title + Artist + Favorite
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = track.title,
                                    style = MaterialTheme.typography.headlineMedium,
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${track.artist} · ${track.album}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = Color.White.copy(alpha = 0.72f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            IconButton(onClick = { onToggleFavorite(track.id) }, modifier = Modifier.size(52.dp)) {
                                Icon(
                                    imageVector = if (track.isFavorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                                    contentDescription = "收藏",
                                    tint = if (track.isFavorite) colors.accentSignal else Color.White.copy(alpha = 0.8f),
                                    modifier = Modifier.size(28.dp),
                                )
                            }
                        }

                        // Scrubber
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Slider(
                                value = sliderValue,
                                onValueChange = {
                                    isDraggingSlider = true
                                    sliderDragPos = it
                                },
                                onValueChangeFinished = {
                                    isDraggingSlider = false
                                    onSeek(sliderDragPos.toLong())
                                },
                                valueRange = 0f..duration.toFloat(),
                                colors = SliderDefaults.colors(
                                    thumbColor = Color.White,
                                    activeTrackColor = colors.accentSignal,
                                    inactiveTrackColor = Color.White.copy(alpha = 0.24f),
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(formatDurationMs(sliderValue.toLong()), style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = 0.72f))
                                Text(formatDurationMs(duration), style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = 0.72f))
                            }
                        }

                        // Large easy-to-tap driver controls
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconButton(onClick = onToggleShuffle, modifier = Modifier.size(54.dp)) {
                                Icon(
                                    imageVector = Icons.Rounded.Shuffle,
                                    contentDescription = "随机播放",
                                    tint = if (state.shuffle) colors.accentSignal else Color.White.copy(alpha = 0.72f),
                                    modifier = Modifier.size(26.dp),
                                )
                            }
                            IconButton(onClick = onPrev, modifier = Modifier.size(60.dp)) {
                                Icon(Icons.Rounded.SkipPrevious, contentDescription = "上一首", tint = Color.White, modifier = Modifier.size(40.dp))
                            }
                            Box(
                                modifier = Modifier
                                    .size(76.dp)
                                    .clip(CircleShape)
                                    .background(Color.White)
                                    .clickable(onClick = onPlayPause),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = if (state.status == PlaybackStatus.PLAYING) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                    contentDescription = if (state.status == PlaybackStatus.PLAYING) "暂停" else "播放",
                                    tint = Color(0xFF0D0D0F),
                                    modifier = Modifier.size(44.dp),
                                )
                            }
                            IconButton(onClick = onNext, modifier = Modifier.size(60.dp)) {
                                Icon(Icons.Rounded.SkipNext, contentDescription = "下一首", tint = Color.White, modifier = Modifier.size(40.dp))
                            }
                            IconButton(onClick = onCycleRepeat, modifier = Modifier.size(54.dp)) {
                                Icon(
                                    imageVector = if (state.repeatMode == RepeatMode.ONE) Icons.Rounded.RepeatOne else Icons.Rounded.Repeat,
                                    contentDescription = "循环模式",
                                    tint = if (state.repeatMode != RepeatMode.OFF) colors.accentSignal else Color.White.copy(alpha = 0.72f),
                                    modifier = Modifier.size(26.dp),
                                )
                            }
                        }

                        // Bottom Utility Toolbar
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceAround,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconButton(onClick = { showLyrics = !showLyrics }) {
                                Icon(
                                    imageVector = Icons.Rounded.Lyrics,
                                    contentDescription = "切换歌词",
                                    tint = if (showLyrics) colors.accentSignal else Color.White.copy(alpha = 0.78f),
                                )
                            }
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(Color.White.copy(alpha = 0.12f))
                                    .clickable(onClick = onCycleSpeed)
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Rounded.Speed, contentDescription = "倍速", tint = Color.White, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("${"%.2g".format(state.playbackSpeed)}x", style = MaterialTheme.typography.labelMedium, color = Color.White)
                            }
                            AbLoopPillButton(
                                aMs = state.abLoopAMs,
                                bMs = state.abLoopBMs,
                                accentColor = colors.accentSignal,
                                onClick = { onAbLoopTap(progress.positionMs) },
                            )
                            IconButton(onClick = onOpenEqSheet) {
                                Icon(Icons.Rounded.Equalizer, contentDescription = "音效与定时关闭", tint = Color.White.copy(alpha = 0.78f))
                            }
                            IconButton(onClick = onOpenQueueSheet) {
                                Icon(Icons.AutoMirrored.Rounded.QueueMusic, contentDescription = "多播放队列", tint = Color.White.copy(alpha = 0.78f))
                            }
                        }
                    }
                }
            } else {
                // Portrait layout
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    // Top grabber + controls
                    Spacer(modifier = Modifier.height(8.dp))
                    Box(
                        modifier = Modifier
                            .width(40.dp)
                            .height(4.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.32f)),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = "收起播放页", tint = Color.White)
                        }
                        Text(
                            text = if (showLyrics) "同步歌词" else "正在播放",
                            style = MaterialTheme.typography.titleMedium,
                            color = Color.White.copy(alpha = 0.85f),
                            textAlign = TextAlign.Center,
                            modifier = Modifier.weight(1f),
                        )
                        SleepTimerBadge(
                            sleepTimerSecs = progress.sleepTimerSecs,
                            sleepAfterTrack = state.sleepAfterTrack,
                            accentColor = colors.accentSignal,
                            onClick = onOpenEqSheet,
                        )
                        IconButton(onClick = { onShowTrackInfo(track) }) {
                            Icon(Icons.Rounded.Info, contentDescription = "歌曲详情", tint = Color.White.copy(alpha = 0.85f))
                        }
                        IconButton(onClick = { onEditTags(track) }) {
                            Icon(Icons.Rounded.Edit, contentDescription = "编辑标签与封面", tint = Color.White.copy(alpha = 0.85f))
                        }
                    }

                    // Center Hero: Tap cover <-> Bilingual Synced Lyrics
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Crossfade(targetState = showLyrics, label = "coverLyrics") { lyricsMode ->
                            if (!lyricsMode) {
                                CoverAndSpectrumHero(
                                    track = track,
                                    artSize = 268.dp,
                                    spectrumBars = progress.spectrumBars,
                                    isPlaying = state.status == PlaybackStatus.PLAYING,
                                    accentColor = colors.accentSignal,
                                    onCoverClick = { showLyrics = true },
                                )
                            } else {
                                BilingualLyricsView(
                                    lyrics = lyrics,
                                    activeIndex = activeLyricIndex,
                                    lyricOffsetMs = lyricOffsetMs,
                                    isFetching = isFetchingLyrics,
                                    accentColor = colors.accentSignal,
                                    onAdjustOffset = { delta -> updateLyricOffset(lyricOffsetMs + delta) },
                                    onResetOffset = { updateLyricOffset(0L) },
                                    onFetchOnline = { onFetchOnlineLyrics(track) },
                                    onLineClick = { line -> onSeek((line.timeMs.toLong() - lyricOffsetMs).coerceAtLeast(0L)) },
                                    onEmptyTap = { showLyrics = false },
                                )
                            }
                        }
                    }

                    // Track Title + Artist + Favorite
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = track.title,
                                style = MaterialTheme.typography.headlineMedium,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${track.artist} · ${track.album}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = Color.White.copy(alpha = 0.72f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        IconButton(onClick = { onToggleFavorite(track.id) }) {
                            Icon(
                                imageVector = if (track.isFavorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                                contentDescription = "收藏",
                                tint = if (track.isFavorite) colors.accentSignal else Color.White.copy(alpha = 0.8f),
                            )
                        }
                    }

                    // Scrub Slider + Tabular Timestamps
                    Slider(
                        value = sliderValue,
                        onValueChange = {
                            isDraggingSlider = true
                            sliderDragPos = it
                        },
                        onValueChangeFinished = {
                            isDraggingSlider = false
                            onSeek(sliderDragPos.toLong())
                        },
                        valueRange = 0f..duration.toFloat(),
                        colors = SliderDefaults.colors(
                            thumbColor = Color.White,
                            activeTrackColor = colors.accentSignal,
                            inactiveTrackColor = Color.White.copy(alpha = 0.24f),
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(formatDurationMs(sliderValue.toLong()), style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = 0.72f))
                        Text(formatDurationMs(duration), style = MaterialTheme.typography.labelMedium, color = Color.White.copy(alpha = 0.72f))
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    // Primary Playback Controls (spacious >= 48dp touch targets)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = onToggleShuffle, modifier = Modifier.size(48.dp)) {
                            Icon(
                                imageVector = Icons.Rounded.Shuffle,
                                contentDescription = "随机播放",
                                tint = if (state.shuffle) colors.accentSignal else Color.White.copy(alpha = 0.7f),
                            )
                        }
                        IconButton(onClick = onPrev, modifier = Modifier.size(52.dp)) {
                            Icon(Icons.Rounded.SkipPrevious, contentDescription = "上一首", tint = Color.White, modifier = Modifier.size(34.dp))
                        }
                        Box(
                            modifier = Modifier
                                .size(68.dp)
                                .clip(CircleShape)
                                .background(Color.White)
                                .clickable(onClick = onPlayPause),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = if (state.status == PlaybackStatus.PLAYING) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                contentDescription = if (state.status == PlaybackStatus.PLAYING) "暂停" else "播放",
                                tint = Color(0xFF0D0D0F),
                                modifier = Modifier.size(38.dp),
                            )
                        }
                        IconButton(onClick = onNext, modifier = Modifier.size(52.dp)) {
                            Icon(Icons.Rounded.SkipNext, contentDescription = "下一首", tint = Color.White, modifier = Modifier.size(34.dp))
                        }
                        IconButton(onClick = onCycleRepeat, modifier = Modifier.size(48.dp)) {
                            Icon(
                                imageVector = if (state.repeatMode == RepeatMode.ONE) Icons.Rounded.RepeatOne else Icons.Rounded.Repeat,
                                contentDescription = "循环模式",
                                tint = if (state.repeatMode != RepeatMode.OFF) colors.accentSignal else Color.White.copy(alpha = 0.7f),
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    // Bottom Utility Toolbar: Lyrics | Speed | EQ & Timer | Multi-Queue
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                        horizontalArrangement = Arrangement.SpaceAround,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = { showLyrics = !showLyrics }) {
                            Icon(
                                imageVector = Icons.Rounded.Lyrics,
                                contentDescription = "切换歌词",
                                tint = if (showLyrics) colors.accentSignal else Color.White.copy(alpha = 0.78f),
                            )
                        }
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .background(Color.White.copy(alpha = 0.12f))
                                .clickable(onClick = onCycleSpeed)
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Rounded.Speed, contentDescription = "倍速", tint = Color.White, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("${"%.2g".format(state.playbackSpeed)}x", style = MaterialTheme.typography.labelMedium, color = Color.White)
                        }
                        AbLoopPillButton(
                            aMs = state.abLoopAMs,
                            bMs = state.abLoopBMs,
                            accentColor = colors.accentSignal,
                            onClick = { onAbLoopTap(progress.positionMs) },
                        )
                        IconButton(onClick = onOpenEqSheet) {
                            Icon(Icons.Rounded.Equalizer, contentDescription = "音效与定时关闭", tint = Color.White.copy(alpha = 0.78f))
                        }
                        IconButton(onClick = onOpenQueueSheet) {
                            Icon(Icons.AutoMirrored.Rounded.QueueMusic, contentDescription = "多播放队列", tint = Color.White.copy(alpha = 0.78f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AbLoopPillButton(
    aMs: Long?,
    bMs: Long?,
    accentColor: Color,
    onClick: () -> Unit,
) {
    val isActive = aMs != null
    val label = when {
        aMs != null && bMs != null -> "A-B ${formatDurationMs(aMs)}-${formatDurationMs(bMs)}"
        aMs != null -> "A ${formatDurationMs(aMs)}"
        else -> "A-B"
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (isActive) accentColor.copy(alpha = 0.85f) else Color.White.copy(alpha = 0.12f))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = Color.White,
            maxLines = 1,
        )
    }
}

@Composable
private fun SleepTimerBadge(
    sleepTimerSecs: Long,
    sleepAfterTrack: Boolean,
    accentColor: Color,
    onClick: () -> Unit,
) {
    val label = when {
        sleepTimerSecs > 0L -> "%d:%02d".format(sleepTimerSecs / 60L, sleepTimerSecs % 60L)
        sleepAfterTrack -> "本曲后停"
        else -> null
    } ?: return

    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(accentColor.copy(alpha = 0.24f))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Rounded.Bedtime,
            contentDescription = "定时关闭",
            tint = Color.White,
            modifier = Modifier.size(14.dp),
        )
        Spacer(modifier = Modifier.width(4.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = Color.White,
        )
    }
}

@Composable
private fun CoverAndSpectrumHero(
    track: TrackInfo,
    artSize: Dp,
    spectrumBars: List<Float>,
    isPlaying: Boolean,
    accentColor: Color,
    onCoverClick: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        val coverFile = track.coverPath?.let { File(it) }?.takeIf { it.exists() }
        if (coverFile != null) {
            TrackArtwork(
                coverPath = track.coverPath,
                size = artSize,
                cornerRadius = 18.dp,
                modifier = Modifier.clickable(onClick = onCoverClick),
            )
        } else {
            Box(
                modifier = Modifier
                    .size(artSize)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color.White.copy(alpha = 0.08f))
                    .clickable(onClick = onCoverClick),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Lyrics,
                    contentDescription = "点击查看歌词",
                    tint = Color.White.copy(alpha = 0.28f),
                    modifier = Modifier.size(64.dp),
                )
            }
        }
        Spacer(modifier = Modifier.height(14.dp))
        val khz = "%.1f".format(track.sampleRate.toFloat() / 1000f)
        val specText = "${track.formatLabel} · ${khz} kHz · ${track.bitDepth}-bit"
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .background(Color.White.copy(alpha = 0.12f))
                .padding(horizontal = 12.dp, vertical = 5.dp),
        ) {
            Text(
                text = specText,
                style = MaterialTheme.typography.labelMedium,
                color = Color.White.copy(alpha = 0.90f),
            )
        }
        Spacer(modifier = Modifier.height(12.dp))
        SpectrumBarRow(
            targetBars = spectrumBars,
            isPlaying = isPlaying,
            accentColor = accentColor,
            modifier = Modifier.fillMaxWidth(0.84f).height(32.dp),
        )
        Spacer(modifier = Modifier.height(6.dp))
    }
}

@Composable
private fun SpectrumBarRow(
    targetBars: List<Float>,
    isPlaying: Boolean,
    accentColor: Color,
    modifier: Modifier = Modifier,
) {
    val barCount = 24
    val display = remember { FloatArray(barCount) { 0.08f } }
    val latestTargets = remember { FloatArray(barCount) { 0.08f } }
    var frameTick by remember { mutableLongStateOf(0L) }

    // Perceptual tilt compensation + soft compression so bass doesn't peg at 1.0 and highs dance smoothly
    for (i in 0 until barCount) {
        val raw = targetBars.getOrElse(i) { 0f }
        val tilt = 0.58f + 0.95f * (i.toFloat() / (barCount - 1).toFloat())
        val shaped = ((raw * tilt).coerceIn(0f, 1.3f) / 1.3f)
        latestTargets[i] = if (isPlaying) shaped.coerceIn(0.08f, 1.0f) else 0.08f
    }

    // VSync-locked 60/120Hz exponential smoothing loop (fast attack, silky gravity decay)
    LaunchedEffect(Unit) {
        var lastNanos = 0L
        while (true) {
            withFrameNanos { now ->
                val dt = if (lastNanos == 0L) 0.016f else ((now - lastNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
                lastNanos = now
                val attackAlpha = 1f - exp(-22f * dt)
                val decayAlpha = 1f - exp(-7.5f * dt)
                for (i in 0 until barCount) {
                    val cur = display[i]
                    val target = latestTargets[i]
                    val alpha = if (target > cur) attackAlpha else decayAlpha
                    display[i] = cur + (target - cur) * alpha
                }
                frameTick = now
            }
        }
    }

    Canvas(modifier = modifier) {
        // Read frameTick so ONLY Canvas draw phase invalidates at 60/120Hz (zero layout recomposition!)
        @Suppress("UNUSED_VARIABLE")
        val tick = frameTick
        val gap = 4.dp.toPx()
        val barWidth = ((size.width - gap * (barCount - 1)) / barCount).coerceAtLeast(2.5f)
        val centerY = size.height / 2f

        for (i in 0 until barCount) {
            val v = display[i].coerceIn(0.08f, 1.0f)
            val h = (size.height * v).coerceAtLeast(barWidth)
            val x = i * (barWidth + gap)
            val topY = centerY - h / 2f
            val blend = ((v - 0.25f) / 0.65f).coerceIn(0f, 1f)
            val barColor = Color(
                red = 1f * (1f - blend) + accentColor.red * blend,
                green = 1f * (1f - blend) + accentColor.green * blend,
                blue = 1f * (1f - blend) + accentColor.blue * blend,
                alpha = 0.42f + 0.56f * blend,
            )
            drawRoundRect(
                color = barColor,
                topLeft = Offset(x, topY),
                size = Size(barWidth, h),
                cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f),
            )
        }
    }
}

@Composable
private fun BilingualLyricsView(
    lyrics: List<LyricLine>,
    activeIndex: Int?,
    lyricOffsetMs: Long,
    isFetching: Boolean,
    accentColor: Color,
    onAdjustOffset: (Long) -> Unit,
    onResetOffset: () -> Unit,
    onFetchOnline: () -> Unit,
    onLineClick: (LyricLine) -> Unit,
    onEmptyTap: () -> Unit,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(activeIndex) {
        if (activeIndex != null && activeIndex >= 0 && activeIndex < lyrics.size) {
            listState.animateScrollToItem((activeIndex - 2).coerceAtLeast(0))
        }
    }

    if (lyrics.isEmpty()) {
        Box(
            modifier = Modifier.fillMaxSize().clickable(onClick = onEmptyTap),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = "暂无同步歌词\n将同名 .lrc 放到歌曲同目录，或点击下方一键联网匹配",
                    style = MaterialTheme.typography.bodyLarge,
                    color = Color.White.copy(alpha = 0.68f),
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(16.dp))
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(22.dp))
                        .background(if (isFetching) Color.White.copy(alpha = 0.16f) else accentColor)
                        .clickable(enabled = !isFetching, onClick = onFetchOnline)
                        .padding(horizontal = 18.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CloudDownload,
                        contentDescription = "联网匹配歌词",
                        tint = Color.White,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (isFetching) "正在联网匹配…" else "联网匹配歌词",
                        style = MaterialTheme.typography.labelLarge,
                        color = Color.White,
                    )
                }
            }
        }
        return
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Lyrics timing offset fine-tuning bar (-0.5s / 重置 / +0.5s) + Re-fetch button
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color.White.copy(alpha = 0.12f))
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.White.copy(alpha = 0.10f))
                        .clickable { onAdjustOffset(-500L) }
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text("-0.5s", style = MaterialTheme.typography.labelMedium, color = Color.White)
                }
                val offsetSecs = lyricOffsetMs / 1000f
                val offsetLabel = if (lyricOffsetMs == 0L) {
                    "偏移 0.0s"
                } else {
                    val sign = if (lyricOffsetMs > 0L) "+" else ""
                    "偏移 ${sign}${"%.1f".format(offsetSecs)}s · 重置"
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(enabled = lyricOffsetMs != 0L, onClick = onResetOffset)
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                ) {
                    Text(
                        text = offsetLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (lyricOffsetMs == 0L) Color.White.copy(alpha = 0.72f) else Color.White,
                    )
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.White.copy(alpha = 0.10f))
                        .clickable { onAdjustOffset(500L) }
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text("+0.5s", style = MaterialTheme.typography.labelMedium, color = Color.White)
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.White.copy(alpha = 0.10f))
                        .clickable(enabled = !isFetching, onClick = onFetchOnline)
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CloudDownload,
                        contentDescription = "重新联网匹配歌词",
                        tint = if (isFetching) Color.White.copy(alpha = 0.4f) else Color.White,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }

        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(vertical = 64.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            itemsIndexed(lyrics) { idx, line ->
                val isActive = idx == activeIndex
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { onLineClick(line) }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = line.text,
                        fontSize = if (isActive) 24.sp else 17.sp,
                        lineHeight = if (isActive) 32.sp else 24.sp,
                        fontWeight = if (isActive) FontWeight.Bold else FontWeight.Medium,
                        color = if (isActive) Color.White else Color.White.copy(alpha = 0.45f),
                    )
                    if (!line.translation.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = line.translation!!,
                            fontSize = if (isActive) 16.sp else 14.sp,
                            lineHeight = 22.sp,
                            color = if (isActive) Color.White.copy(alpha = 0.85f) else Color.White.copy(alpha = 0.35f),
                        )
                    }
                }
            }
        }
    }
}
