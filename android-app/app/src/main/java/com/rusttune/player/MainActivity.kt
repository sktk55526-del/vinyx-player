package com.rusttune.player

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.rusttune.player.online.MetadataFetcher
import com.rusttune.player.service.PlaybackService
import com.rusttune.player.ui.EqualizerSheet
import com.rusttune.player.ui.LibraryScreen
import com.rusttune.player.ui.NowPlayingScreen
import com.rusttune.player.ui.PlaylistsScreen
import com.rusttune.player.ui.QueueSheet
import com.rusttune.player.ui.SearchScreen
import com.rusttune.player.ui.SettingsScreen
import com.rusttune.player.ui.TagEditorSheet
import com.rusttune.player.ui.theme.LocalRustTuneColors
import com.rusttune.player.ui.theme.RustTuneTheme
import com.rusttune.player.ui.theme.TrackArtwork
import com.rusttune.player.ui.theme.formatDurationMs
import com.rusttune.player.updater.AppUpdater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.rusttune_core.GroupSummary
import uniffi.rusttune_core.LyricLine
import uniffi.rusttune_core.PlaybackStatus
import uniffi.rusttune_core.PlaylistSummary
import uniffi.rusttune_core.RepeatMode
import uniffi.rusttune_core.TrackInfo
import uniffi.rusttune_core.TrackTagUpdate
import java.io.File

@UnstableApi
class MainActivity : ComponentActivity() {

    private var mediaControllerFuture: com.google.common.util.concurrent.ListenableFuture<MediaController>? = null

    override fun onStart() {
        super.onStart()
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        mediaControllerFuture = MediaController.Builder(this, token).buildAsync()
    }

    override fun onStop() {
        mediaControllerFuture?.let { MediaController.releaseFuture(it) }
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        startService(Intent(this, PlaybackService::class.java))

        setContent {
            RustTuneTheme {
                RustTuneRootScreen(activity = this)
            }
        }
    }

    fun copyUriToTempFile(uri: Uri, name: String): String? {
        return runCatching {
            val out = File(cacheDir, name)
            contentResolver.openInputStream(uri)?.use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            }
            out.absolutePath
        }.getOrNull()
    }

    fun readTextFromUri(uri: Uri): String? {
        return runCatching {
            contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        }.getOrNull()
    }

    fun getDisplayName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) {
                    val name = cursor.getString(idx)
                    if (!name.isNullOrBlank()) return name
                }
            }
        }
        return "imported_${System.currentTimeMillis()}.mp3"
    }

    fun importAudioUrisToLocalFolder(uris: List<Uri>): Pair<File, Int> {
        val importDir = File(filesDir, "imported_music").apply { mkdirs() }
        var copied = 0
        for (uri in uris) {
            runCatching {
                val rawName = getDisplayName(uri).replace(Regex("[\\\\/:*?\"<>|]"), "_")
                val dest = File(importDir, rawName)
                contentResolver.openInputStream(uri)?.use { input ->
                    dest.outputStream().use { output -> input.copyTo(output) }
                }
                copied++
            }
        }
        return importDir to copied
    }

    fun resolveTreeUriToPath(treeUri: Uri): String? {
        return runCatching {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val parts = docId.split(":")
            val volume = parts.getOrNull(0) ?: return null
            val relative = parts.getOrNull(1).orEmpty()
            if (volume.equals("primary", ignoreCase = true)) {
                val base = Environment.getExternalStorageDirectory().absolutePath
                if (relative.isEmpty()) base else "$base/$relative"
            } else {
                "/storage/$volume/$relative"
            }
        }.getOrNull()
    }

    fun loadCustomScanFolders(): List<String> {
        val prefs = getSharedPreferences("rusttune_prefs", Context.MODE_PRIVATE)
        return prefs.getStringSet("custom_scan_folders", emptySet())?.toList()?.sorted() ?: emptyList()
    }

    fun saveCustomScanFolders(folders: List<String>) {
        val prefs = getSharedPreferences("rusttune_prefs", Context.MODE_PRIVATE)
        prefs.edit().putStringSet("custom_scan_folders", folders.toSet()).apply()
    }

    fun loadUpdateUrl(): String {
        val prefs = getSharedPreferences("rusttune_prefs", Context.MODE_PRIVATE)
        return prefs.getString(
            "update_manifest_url",
            "https://raw.githubusercontent.com/sktk55526-del/vinyx-player/main/version.json",
        ) ?: "https://raw.githubusercontent.com/sktk55526-del/vinyx-player/main/version.json"
    }

    fun saveUpdateUrl(url: String) {
        val prefs = getSharedPreferences("rusttune_prefs", Context.MODE_PRIVATE)
        prefs.edit().putString("update_manifest_url", url.trim()).apply()
    }

    fun loadUseChinaMirror(): Boolean {
        val prefs = getSharedPreferences("rusttune_prefs", Context.MODE_PRIVATE)
        return prefs.getBoolean("use_china_mirror", true)
    }

    fun saveUseChinaMirror(enabled: Boolean) {
        val prefs = getSharedPreferences("rusttune_prefs", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("use_china_mirror", enabled).apply()
    }

    fun loadMinDurationSecs(): Int {
        val prefs = getSharedPreferences("rusttune_prefs", Context.MODE_PRIVATE)
        return prefs.getInt("min_duration_secs", 30).coerceIn(0, 90)
    }

    fun saveMinDurationSecs(secs: Int) {
        val prefs = getSharedPreferences("rusttune_prefs", Context.MODE_PRIVATE)
        prefs.edit().putInt("min_duration_secs", secs.coerceIn(0, 90)).apply()
    }

    fun loadShakeToSkip(): Boolean {
        val prefs = getSharedPreferences("rusttune_prefs", Context.MODE_PRIVATE)
        return prefs.getBoolean("shake_to_skip", false)
    }

    fun saveShakeToSkip(enabled: Boolean) {
        val prefs = getSharedPreferences("rusttune_prefs", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("shake_to_skip", enabled).apply()
    }

    fun loadAllowOnlineMatch(): Boolean {
        val prefs = getSharedPreferences("rusttune_prefs", Context.MODE_PRIVATE)
        return prefs.getBoolean("allow_online_match", true)
    }

    fun saveAllowOnlineMatch(enabled: Boolean) {
        val prefs = getSharedPreferences("rusttune_prefs", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("allow_online_match", enabled).apply()
    }

    fun currentVersionCode(): Int {
        return runCatching {
            val info = packageManager.getPackageInfo(packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode.toInt() else @Suppress("DEPRECATION") info.versionCode
        }.getOrDefault(1)
    }

    fun currentVersionName(): String {
        return runCatching { packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0.1" }.getOrDefault("1.0.1")
    }
}

@UnstableApi
@Composable
private fun RustTuneRootScreen(activity: MainActivity) {
    val app = RustTuneApp.instance
    val core = app.core
    val colors = LocalRustTuneColors.current
    val scope = rememberCoroutineScope()
    val playerState by PlayerStateHolder.state.collectAsState()

    var selectedTab by remember { mutableIntStateOf(0) }
    var showNowPlaying by remember { mutableStateOf(false) }
    var showEqSheet by remember { mutableStateOf(false) }
    var showQueueSheet by remember { mutableStateOf(false) }
    var editingTrack by remember { mutableStateOf<TrackInfo?>(null) }
    var inspectingTrack by remember { mutableStateOf<TrackInfo?>(null) }
    var pickedCoverPath by remember { mutableStateOf<String?>(null) }
    var addingToPlaylistTrack by remember { mutableStateOf<TrackInfo?>(null) }

    var tracks by remember { mutableStateOf<List<TrackInfo>>(emptyList()) }
    var albums by remember { mutableStateOf<List<GroupSummary>>(emptyList()) }
    var artists by remember { mutableStateOf<List<GroupSummary>>(emptyList()) }
    var folders by remember { mutableStateOf<List<GroupSummary>>(emptyList()) }
    var playlists by remember { mutableStateOf<List<PlaylistSummary>>(emptyList()) }
    var customScanFolders by remember { mutableStateOf(activity.loadCustomScanFolders()) }
    var excludedFolders by remember { mutableStateOf<List<String>>(emptyList()) }
    var minDurationSecs by remember {
        val fromCore = runCatching { (core.minDurationMs().toLong() / 1000L).toInt() }.getOrNull()
        mutableIntStateOf((fromCore ?: activity.loadMinDurationSecs()).coerceIn(0, 90))
    }
    var shakeToSkip by remember { mutableStateOf(activity.loadShakeToSkip()) }
    var allowOnlineMatch by remember { mutableStateOf(activity.loadAllowOnlineMatch()) }
    var isFetchingLyrics by remember { mutableStateOf(false) }
    var batchMatchStatus by remember { mutableStateOf<String?>(null) }
    var batchMatchProgress by remember { mutableStateOf<Float?>(null) }
    var batchMatchJob by remember { mutableStateOf<Job?>(null) }
    var scanStatus by remember { mutableStateOf<String?>(null) }
    var updateUrl by remember { mutableStateOf(activity.loadUpdateUrl()) }
    var useChinaMirror by remember { mutableStateOf(activity.loadUseChinaMirror()) }
    var updateStatus by remember { mutableStateOf<String?>(null) }
    var updateProgress by remember { mutableStateOf<Float?>(null) }
    var lyrics by remember { mutableStateOf<List<LyricLine>>(emptyList()) }

    fun reloadLibrary() {
        scope.launch(Dispatchers.IO) {
            val t = runCatching { core.listTracks() }.getOrDefault(emptyList())
            val al = runCatching { core.listAlbums() }.getOrDefault(emptyList())
            val ar = runCatching { core.listArtists() }.getOrDefault(emptyList())
            val fo = runCatching { core.listFolders() }.getOrDefault(emptyList())
            val pl = runCatching { core.listPlaylists() }.getOrDefault(emptyList())
            val ex = runCatching { core.listExcludedFolders() }.getOrDefault(emptyList())
            withContext(Dispatchers.Main) {
                tracks = t
                albums = al
                artists = ar
                folders = fo
                playlists = pl
                excludedFolders = ex
            }
        }
    }

    fun runScan(extraFolders: List<String> = customScanFolders) {
        scanStatus = "正在用 Rust 引擎扫描本地曲库…"
        scope.launch(Dispatchers.IO) {
            val importDir = File(activity.filesDir, "imported_music").apply { mkdirs() }
            val roots = buildList {
                add(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC).absolutePath)
                add(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).absolutePath)
                add(importDir.absolutePath)
                addAll(extraFolders)
            }.map { p -> runCatching { File(p).canonicalPath }.getOrDefault(p) }.distinct()
            val report = runCatching { core.scanMusicFolders(roots, minDurationSecs.toLong().toULong() * 1000u) }.getOrNull()
            withContext(Dispatchers.Main) {
                scanStatus = if (report != null) {
                    "已导入 ${report.importedTracks} 首（跳过短音频 ${report.skippedShort} 首、黑名单 ${report.skippedExcluded} 首）"
                } else {
                    "扫描完成"
                }
                reloadLibrary()
            }
        }
    }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching {
                activity.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val path = activity.resolveTreeUriToPath(uri)
            if (path != null) {
                val updated = (customScanFolders + path).distinct().sorted()
                customScanFolders = updated
                activity.saveCustomScanFolders(updated)
                Toast.makeText(activity, "已添加扫描目录：$path", Toast.LENGTH_SHORT).show()
                runScan(updated)
            } else {
                Toast.makeText(activity, "无法解析该目录路径，请尝试选择内部存储中的文件夹", Toast.LENGTH_SHORT).show()
            }
        }
    }

    val audioFilesPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            scanStatus = "正在导入选中的 ${uris.size} 个音频文件…"
            scope.launch(Dispatchers.IO) {
                val (importDir, copied) = activity.importAudioUrisToLocalFolder(uris)
                val report = runCatching { core.scanMusicFolders(listOf(importDir.absolutePath), 0u) }.getOrNull()
                withContext(Dispatchers.Main) {
                    val count = report?.importedTracks?.toInt() ?: copied
                    scanStatus = "已手动导入 $count 首歌曲"
                    Toast.makeText(activity, "成功导入 $copied 首歌曲到曲库", Toast.LENGTH_SHORT).show()
                    reloadLibrary()
                }
            }
        }
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        if (granted.values.any { it }) {
            runScan()
        }
    }

    val coverPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            pickedCoverPath = activity.copyUriToTempFile(uri, "picked_cover_${System.currentTimeMillis()}.jpg")
        }
    }

    val autoeqPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val txt = activity.readTextFromUri(uri)
            if (txt != null) {
                runCatching {
                    val label = core.importAutoeqTxt("Custom AutoEQ", txt)
                    app.refreshSnapshotFromCore()
                    Toast.makeText(activity, "已加载 AutoEQ: $label", Toast.LENGTH_SHORT).show()
                }.onFailure {
                    Toast.makeText(activity, "AutoEQ 解析失败：${it.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    val m3uImportPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch(Dispatchers.IO) {
                val displayName = activity.getDisplayName(uri).substringBeforeLast('.')
                val tempPath = activity.copyUriToTempFile(uri, "import_${System.currentTimeMillis()}.m3u8")
                val importedCount = if (tempPath != null) {
                    runCatching { core.importPlaylistM3u(tempPath, displayName.ifBlank { "导入歌单" }) }.getOrDefault(0u).toInt()
                } else 0
                withContext(Dispatchers.Main) {
                    Toast.makeText(activity, "已从 M3U 导入 $importedCount 首歌曲到「$displayName」", Toast.LENGTH_SHORT).show()
                    reloadLibrary()
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        reloadLibrary()
        val audioPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        val hasAudio = ContextCompat.checkSelfPermission(activity, audioPerm) == PackageManager.PERMISSION_GRANTED
        if (hasAudio) {
            runScan()
        } else {
            val req = buildList {
                add(audioPerm)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    add(Manifest.permission.POST_NOTIFICATIONS)
                }
            }.toTypedArray()
            permLauncher.launch(req)
        }
    }

    // Reload synced lyrics whenever current track changes
    LaunchedEffect(playerState.currentTrack?.id) {
        val tid = playerState.currentTrack?.id
        lyrics = if (tid != null) {
            withContext(Dispatchers.IO) { runCatching { core.loadLyrics(tid) }.getOrDefault(emptyList()) }
        } else {
            emptyList()
        }
    }

    // Shake-to-Skip accelerometer listener (strictly foreground-only, zero battery when off/backgrounded)
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(shakeToSkip, lifecycleOwner) {
        if (!shakeToSkip) {
            onDispose { }
        } else {
            val sensorManager = activity.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            val accel = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            var lastShakeMs = 0L
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    val x = event.values[0] / SensorManager.GRAVITY_EARTH
                    val y = event.values[1] / SensorManager.GRAVITY_EARTH
                    val z = event.values[2] / SensorManager.GRAVITY_EARTH
                    val gForce = kotlin.math.sqrt(x * x + y * y + z * z)
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (gForce > 2.35f && now - lastShakeMs >= 1200L) {
                        if (PlayerStateHolder.state.value.status == PlaybackStatus.PLAYING) {
                            lastShakeMs = now
                            PlaybackService.runWithPlayer(activity) { it.skipNextInternal() }
                            Toast.makeText(activity, "已摇一摇切换下一首", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }

            fun register() {
                if (accel != null) {
                    sensorManager.registerListener(listener, accel, SensorManager.SENSOR_DELAY_UI)
                }
            }
            fun unregister() {
                sensorManager?.unregisterListener(listener)
            }

            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_RESUME -> register()
                    Lifecycle.Event.ON_PAUSE -> unregister()
                    else -> Unit
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                register()
            }
            onDispose {
                lifecycleOwner.lifecycle.removeObserver(observer)
                unregister()
            }
        }
    }

    // Back on non-home tab smoothly returns to Library tab instead of exiting app
    BackHandler(enabled = selectedTab != 0 && !showNowPlaying) {
        selectedTab = 0
    }

    val playTracksAction: (List<TrackInfo>, Int) -> Unit = { list, idx ->
        val ids = list.map { it.id }
        PlaybackService.runWithPlayer(activity) { player ->
            player.playTracks(ids, idx)
        }
    }

    val shufflePlayTracksAction: (List<TrackInfo>) -> Unit = { list ->
        if (list.isNotEmpty()) {
            core.setShuffle(true)
            val ids = list.map { it.id }
            val startIdx = list.indices.random()
            PlaybackService.runWithPlayer(activity) { player ->
                player.playTracks(ids, startIdx)
            }
        }
    }

    val playNextAction: (TrackInfo) -> Unit = { track ->
        runCatching { core.enqueueNext(track.id) }
            .onSuccess {
                app.refreshSnapshotFromCore()
                Toast.makeText(activity, "已插播下一首：${track.title}", Toast.LENGTH_SHORT).show()
            }
            .onFailure {
                Toast.makeText(activity, "插播失败：${it.message}", Toast.LENGTH_SHORT).show()
            }
    }

    val addToQueueAction: (TrackInfo) -> Unit = { track ->
        runCatching { core.enqueueEnd(track.id) }
            .onSuccess {
                app.refreshSnapshotFromCore()
                Toast.makeText(activity, "已加入播放队列：${track.title}", Toast.LENGTH_SHORT).show()
            }
            .onFailure {
                Toast.makeText(activity, "加入队列失败：${it.message}", Toast.LENGTH_SHORT).show()
            }
    }

    val toggleFavAction: (Long) -> Unit = { tid ->
        runCatching { core.toggleFavorite(tid) }
        app.refreshSnapshotFromCore()
        reloadLibrary()
    }

    val fetchOnlineLyricsAction: (TrackInfo) -> Unit = { track ->
        if (!allowOnlineMatch) {
            Toast.makeText(activity, "请先在「设置 → 在线封面与歌词匹配」中开启联网权限", Toast.LENGTH_SHORT).show()
        } else if (!isFetchingLyrics) {
            isFetchingLyrics = true
            scope.launch(Dispatchers.IO) {
                val lrc = MetadataFetcher.fetchLyrics(track.title, track.artist, track.album, track.durationMs.toLong())
                val parsed = if (!lrc.isNullOrBlank()) {
                    runCatching { core.saveDownloadedLyrics(track.id, lrc) }.getOrNull()
                } else null
                withContext(Dispatchers.Main) {
                    isFetchingLyrics = false
                    if (parsed != null && parsed.isNotEmpty()) {
                        if (PlayerStateHolder.state.value.currentTrack?.id == track.id) {
                            lyrics = parsed
                        }
                        Toast.makeText(activity, "已匹配并保存歌词（${parsed.size} 行）", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(activity, "未找到匹配的歌词", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    val fetchOnlineMetadataAction: (TrackInfo) -> Unit = { track ->
        if (!allowOnlineMatch) {
            Toast.makeText(activity, "请先在「设置 → 在线封面与歌词匹配」中开启联网权限", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(activity, "正在联网匹配「${track.title}」…", Toast.LENGTH_SHORT).show()
            scope.launch(Dispatchers.IO) {
                val coverBytes = MetadataFetcher.fetchCoverBytes(track.title, track.artist, track.album)
                val updatedTrack = if (coverBytes != null && coverBytes.isNotEmpty()) {
                    runCatching { core.saveDownloadedCover(track.id, coverBytes) }.getOrNull()
                } else null
                val lrc = MetadataFetcher.fetchLyrics(track.title, track.artist, track.album, track.durationMs.toLong())
                val parsedLyrics = if (!lrc.isNullOrBlank()) {
                    runCatching { core.saveDownloadedLyrics(track.id, lrc) }.getOrNull()
                } else null

                withContext(Dispatchers.Main) {
                    val gotCover = updatedTrack != null
                    val gotLyrics = parsedLyrics != null && parsedLyrics.isNotEmpty()
                    if (gotCover || gotLyrics) {
                        if (gotLyrics && PlayerStateHolder.state.value.currentTrack?.id == track.id) {
                            lyrics = parsedLyrics!!
                        }
                        if (updatedTrack != null && editingTrack?.id == track.id) {
                            editingTrack = updatedTrack
                            pickedCoverPath = updatedTrack.coverPath
                        }
                        app.refreshSnapshotFromCore()
                        reloadLibrary()
                        val msg = when {
                            gotCover && gotLyrics -> "已更新封面与歌词"
                            gotCover -> "已更新专辑封面"
                            else -> "已更新歌词"
                        }
                        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(activity, "未找到匹配结果", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    val startBatchMatchAction: () -> Unit = {
        if (!allowOnlineMatch) {
            Toast.makeText(activity, "请先开启「在线封面与歌词匹配」开关", Toast.LENGTH_SHORT).show()
        } else {
            batchMatchJob?.cancel()
            val snapshot = tracks.toList()
            batchMatchStatus = "正在检查缺失封面与歌词的歌曲…"
            batchMatchProgress = 0f
            batchMatchJob = scope.launch(Dispatchers.IO) {
                val pending = snapshot.filter { t ->
                    val missingCover = t.coverPath.isNullOrBlank() || !File(t.coverPath!!).exists()
                    val missingLyrics = !runCatching { core.hasLyrics(t.id) }.getOrDefault(false)
                    missingCover || missingLyrics
                }
                if (pending.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        batchMatchProgress = null
                        batchMatchStatus = "曲库中所有歌曲均已有封面与歌词，无需补全"
                    }
                    return@launch
                }

                var coversAdded = 0
                var lyricsAdded = 0
                var processed = 0
                for ((idx, t) in pending.withIndex()) {
                    if (!isActive) break
                    withContext(Dispatchers.Main) {
                        batchMatchStatus = "正在匹配 ${idx + 1} / ${pending.size}：${t.title}"
                        batchMatchProgress = (idx + 1).toFloat() / pending.size.toFloat()
                    }
                    val missingCover = t.coverPath.isNullOrBlank() || !File(t.coverPath!!).exists()
                    if (missingCover && isActive) {
                        val bytes = MetadataFetcher.fetchCoverBytes(t.title, t.artist, t.album)
                        if (bytes != null && bytes.isNotEmpty()) {
                            if (runCatching { core.saveDownloadedCover(t.id, bytes) }.isSuccess) {
                                coversAdded++
                            }
                        }
                    }
                    val missingLyrics = !runCatching { core.hasLyrics(t.id) }.getOrDefault(false)
                    if (missingLyrics && isActive) {
                        val lrc = MetadataFetcher.fetchLyrics(t.title, t.artist, t.album, t.durationMs.toLong())
                        if (!lrc.isNullOrBlank()) {
                            val parsed = runCatching { core.saveDownloadedLyrics(t.id, lrc) }.getOrNull()
                            if (parsed != null && parsed.isNotEmpty()) {
                                lyricsAdded++
                                if (PlayerStateHolder.state.value.currentTrack?.id == t.id) {
                                    withContext(Dispatchers.Main) { lyrics = parsed }
                                }
                            }
                        }
                    }
                    processed++
                }

                val cancelled = !isActive
                withContext(Dispatchers.Main) {
                    batchMatchProgress = null
                    batchMatchStatus = if (cancelled) {
                        "已停止（已处理 $processed / ${pending.size} 首：新增封面 $coversAdded 张、歌词 $lyricsAdded 首）"
                    } else {
                        "补全完成（共处理 ${pending.size} 首：新增封面 $coversAdded 张、歌词 $lyricsAdded 首）"
                    }
                    app.refreshSnapshotFromCore()
                    reloadLibrary()
                }
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(colors.surfacePrimary)) {
        Column(modifier = Modifier.fillMaxSize().statusBarsPadding()) {
            Box(modifier = Modifier.weight(1f)) {
                Crossfade(
                    targetState = selectedTab,
                    animationSpec = tween(durationMillis = 180),
                    label = "mainTabs",
                ) { tab ->
                when (tab) {
                    0 -> LibraryScreen(
                        tracks = tracks,
                        albums = albums,
                        artists = artists,
                        folders = folders,
                        currentTrackId = playerState.currentTrack?.id,
                        scanStatusText = scanStatus,
                        onScanClick = { runScan() },
                        onImportFilesClick = { audioFilesPicker.launch(arrayOf("audio/*")) },
                        onPlayTracks = playTracksAction,
                        onShufflePlayTracks = shufflePlayTracksAction,
                        onPlayNext = playNextAction,
                        onAddToQueue = addToQueueAction,
                        onToggleFavorite = toggleFavAction,
                        onEditTags = { editingTrack = it; pickedCoverPath = null },
                        onShowTrackInfo = { inspectingTrack = it },
                        onFetchOnlineMetadata = fetchOnlineMetadataAction,
                        onAddToPlaylist = { addingToPlaylistTrack = it },
                        onLoadGroupTracks = { kind, value -> runCatching { core.listTracksByFilter(kind, value) }.getOrDefault(emptyList()) },
                    )
                    1 -> PlaylistsScreen(
                        favoritesCount = tracks.count { it.isFavorite },
                        playlists = playlists,
                        currentTrackId = playerState.currentTrack?.id,
                        onCreatePlaylist = { name ->
                            runCatching { core.createPlaylist(name) }
                            reloadLibrary()
                        },
                        onDeletePlaylist = { pid ->
                            runCatching { core.deletePlaylist(pid) }
                            reloadLibrary()
                        },
                        onRemoveTrackFromPlaylist = { pid, tid ->
                            runCatching { core.removeTrackFromPlaylist(pid, tid) }
                            reloadLibrary()
                        },
                        onImportM3uClick = { m3uImportPicker.launch(arrayOf("audio/x-mpegurl", "application/vnd.apple.mpegurl", "text/plain", "*/*")) },
                        onExportM3u = { pl ->
                            val out = File(
                                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
                                "${pl.name}.m3u8"
                            )
                            runCatching {
                                val count = core.exportPlaylistM3u(pl.id, out.absolutePath)
                                Toast.makeText(activity, "已导出 $count 首到 ${out.name}", Toast.LENGTH_SHORT).show()
                            }.onFailure {
                                Toast.makeText(activity, "导出失败：${it.message}", Toast.LENGTH_SHORT).show()
                            }
                        },
                        onLoadSmartTracks = { kind ->
                            when (kind) {
                                "favorites" -> runCatching { core.listFavorites() }.getOrDefault(emptyList())
                                "recent" -> runCatching { core.listRecentlyPlayed(50u) }.getOrDefault(emptyList())
                                "most" -> runCatching { core.listMostPlayed(50u) }.getOrDefault(emptyList())
                                else -> runCatching { core.listRecentlyAdded(50u) }.getOrDefault(emptyList())
                            }
                        },
                        onLoadPlaylistTracks = { pid -> runCatching { core.listPlaylistTracks(pid) }.getOrDefault(emptyList()) },
                        onPlayTracks = playTracksAction,
                        onPlayNext = playNextAction,
                        onAddToQueue = addToQueueAction,
                        onToggleFavorite = toggleFavAction,
                        onEditTags = { editingTrack = it; pickedCoverPath = null },
                        onShowTrackInfo = { inspectingTrack = it },
                        onFetchOnlineMetadata = fetchOnlineMetadataAction,
                        onAddToPlaylist = { addingToPlaylistTrack = it },
                    )
                    2 -> SearchScreen(
                        currentTrackId = playerState.currentTrack?.id,
                        onSearch = { q -> runCatching { core.searchTracks(q) }.getOrDefault(emptyList()) },
                        onPlayTracks = playTracksAction,
                        onPlayNext = playNextAction,
                        onAddToQueue = addToQueueAction,
                        onToggleFavorite = toggleFavAction,
                        onEditTags = { editingTrack = it; pickedCoverPath = null },
                        onShowTrackInfo = { inspectingTrack = it },
                        onFetchOnlineMetadata = fetchOnlineMetadataAction,
                        onAddToPlaylist = { addingToPlaylistTrack = it },
                    )
                    3 -> SettingsScreen(
                        currentVersionText = "v${activity.currentVersionName()} (Build ${activity.currentVersionCode()})",
                        updateUrl = updateUrl,
                        useChinaMirror = useChinaMirror,
                        updateStatusText = updateStatus,
                        updateProgress = updateProgress,
                        minDurationSecs = minDurationSecs,
                        shakeToSkip = shakeToSkip,
                        allowOnlineMatch = allowOnlineMatch,
                        batchMatchStatus = batchMatchStatus,
                        batchMatchProgress = batchMatchProgress,
                        customScanFolders = customScanFolders,
                        excludedFolders = excludedFolders,
                        activeDeviceKey = playerState.activeDeviceKey,
                        onUpdateUrlChange = { url ->
                            updateUrl = url
                            activity.saveUpdateUrl(url)
                        },
                        onUseChinaMirrorChange = { enabled ->
                            useChinaMirror = enabled
                            activity.saveUseChinaMirror(enabled)
                        },
                        onCheckUpdateClick = { forceInstall ->
                            scope.launch {
                                updateStatus = if (useChinaMirror) "正在检查更新（已启用国内镜像加速）…" else "正在检查更新…"
                                val res = AppUpdater.fetchUpdateInfo(updateUrl, useChinaMirror)
                                res.onFailure { err ->
                                    updateStatus = "检查失败：${err.message}"
                                }.onSuccess { info ->
                                    val localCode = activity.currentVersionCode()
                                    if (!forceInstall && info.versionCode <= localCode) {
                                        updateStatus = "当前已是最新版（v${info.versionName} / Build ${info.versionCode}）"
                                    } else {
                                        var activeMirror = if (useChinaMirror) "镜像测速中" else "直连"
                                        updateStatus = "发现 v${info.versionName}：${info.notes}，正在连接下载…"
                                        updateProgress = 0f
                                        val dlRes = AppUpdater.downloadAndInstallApk(
                                            context = activity,
                                            apkUrl = info.apkUrl,
                                            useChinaMirror = useChinaMirror,
                                            onProgress = { p, speedMb ->
                                                scope.launch(Dispatchers.Main) {
                                                    updateProgress = p
                                                    val pct = (p * 100).toInt()
                                                    updateStatus = "正在通过 [$activeMirror] 下载 v${info.versionName}：$pct%（${"%.1f".format(speedMb)} MB/s）"
                                                }
                                            },
                                            onMirrorSelected = { label ->
                                                activeMirror = label
                                                scope.launch(Dispatchers.Main) {
                                                    updateStatus = "已连通 [$label]，正在下载 v${info.versionName}…"
                                                }
                                            },
                                        )
                                        updateProgress = null
                                        dlRes.onSuccess {
                                            updateStatus = "下载完成（源：$activeMirror），已拉起系统安装器！"
                                        }.onFailure { dlErr ->
                                            updateStatus = "下载失败：${dlErr.message}"
                                        }
                                    }
                                }
                            }
                        },
                        onAddScanFolderClick = { folderPicker.launch(null) },
                        onRemoveScanFolder = { path ->
                            val updated = customScanFolders.filterNot { it == path }
                            customScanFolders = updated
                            activity.saveCustomScanFolders(updated)
                        },
                        onImportFilesClick = { audioFilesPicker.launch(arrayOf("audio/*")) },
                        onMinDurationChange = { secs ->
                            minDurationSecs = secs
                            activity.saveMinDurationSecs(secs)
                            core.setMinDurationMs(secs.toLong().toULong() * 1000uL)
                        },
                        onShakeToSkipChange = { enabled ->
                            shakeToSkip = enabled
                            activity.saveShakeToSkip(enabled)
                        },
                        onAllowOnlineMatchChange = { enabled ->
                            allowOnlineMatch = enabled
                            activity.saveAllowOnlineMatch(enabled)
                        },
                        onBatchMatchClick = startBatchMatchAction,
                        onCancelBatchMatchClick = {
                            batchMatchJob?.cancel()
                            batchMatchJob = null
                            batchMatchProgress = null
                            batchMatchStatus = "已停止批量匹配（已匹配的封面与歌词均已保存）"
                            app.refreshSnapshotFromCore()
                            reloadLibrary()
                        },
                        onAddExcludedFolder = { pat ->
                            runCatching { core.addExcludedFolder(pat) }
                            reloadLibrary()
                        },
                        onRemoveExcludedFolder = { pat ->
                            runCatching { core.removeExcludedFolder(pat) }
                            reloadLibrary()
                        },
                    )
                }
                }

                // Signature Floating Mini-Player Pill (Apple HIG Functional Layer)
                val cur = playerState.currentTrack
                if (cur != null) {
                    FloatingMiniPlayerPill(
                        track = cur,
                        isPlaying = playerState.status == PlaybackStatus.PLAYING,
                        onClick = { showNowPlaying = true },
                        onPlayPause = {
                            PlaybackService.runWithPlayer(activity) { player ->
                                if (playerState.status == PlaybackStatus.PLAYING) {
                                    player.pauseInternal()
                                } else {
                                    player.playInternal()
                                }
                            }
                        },
                        onNext = { PlaybackService.runWithPlayer(activity) { it.skipNextInternal() } },
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                    )
                }
            }

            // 4-Tab Clean Bottom Navigation Bar
            NavigationBar(
                containerColor = colors.surfaceElevated.copy(alpha = 0.96f),
                tonalElevation = 0.dp,
                modifier = Modifier.navigationBarsPadding(),
            ) {
                val navItems = listOf(
                    Triple("曲库", Icons.Rounded.LibraryMusic, 0),
                    Triple("歌单", Icons.Rounded.QueueMusic, 1),
                    Triple("搜索", Icons.Rounded.Search, 2),
                    Triple("设置", Icons.Rounded.Settings, 3),
                )
                navItems.forEach { (label, icon, idx) ->
                    NavigationBarItem(
                        selected = selectedTab == idx,
                        onClick = { selectedTab = idx },
                        icon = { Icon(icon, contentDescription = label) },
                        label = { Text(label, style = MaterialTheme.typography.labelMedium) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = colors.accentSignal,
                            selectedTextColor = colors.accentSignal,
                            unselectedIconColor = colors.contentSecondary,
                            unselectedTextColor = colors.contentSecondary,
                            indicatorColor = colors.accentSignal.copy(alpha = 0.12f),
                        ),
                    )
                }
            }
        }

        // Fullscreen Now Playing Overlay with smooth spring slide-up / slide-down animation
        AnimatedVisibility(
            visible = showNowPlaying && playerState.currentTrack != null,
            enter = slideInVertically(
                initialOffsetY = { it },
                animationSpec = spring(dampingRatio = 0.88f, stiffness = Spring.StiffnessMediumLow),
            ) + fadeIn(tween(180)),
            exit = slideOutVertically(
                targetOffsetY = { it },
                animationSpec = spring(dampingRatio = 0.92f, stiffness = Spring.StiffnessMedium),
            ) + fadeOut(tween(150)),
        ) {
            NowPlayingScreen(
                state = playerState,
                lyrics = lyrics,
                isFetchingLyrics = isFetchingLyrics,
                onDismiss = { showNowPlaying = false },
                onPlayPause = {
                    PlaybackService.runWithPlayer(activity) { player ->
                        if (playerState.status == PlaybackStatus.PLAYING) {
                            player.pauseInternal()
                        } else {
                            player.playInternal()
                        }
                    }
                },
                onNext = { PlaybackService.runWithPlayer(activity) { it.skipNextInternal() } },
                onPrev = { PlaybackService.runWithPlayer(activity) { it.skipPrevInternal() } },
                onSeek = { ms -> PlaybackService.runWithPlayer(activity) { it.seekToInternal(ms) } },
                onToggleShuffle = {
                    core.setShuffle(!playerState.shuffle)
                    app.refreshSnapshotFromCore()
                },
                onCycleRepeat = {
                    val next = when (playerState.repeatMode) {
                        RepeatMode.ALL -> RepeatMode.ONE
                        RepeatMode.ONE -> RepeatMode.OFF
                        RepeatMode.OFF -> RepeatMode.ALL
                    }
                    core.setRepeatMode(next)
                    app.refreshSnapshotFromCore()
                },
                onToggleFavorite = toggleFavAction,
                onCycleSpeed = {
                    val speeds = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
                    val curIdx = speeds.indexOfFirst { kotlin.math.abs(it - playerState.playbackSpeed) < 0.05f }
                    val nextSpeed = speeds[(curIdx + 1) % speeds.size]
                    core.setPlaybackSpeed(nextSpeed)
                    app.refreshSnapshotFromCore()
                },
                onAbLoopTap = { posMs ->
                    val a = playerState.abLoopAMs
                    val b = playerState.abLoopBMs
                    when {
                        a == null -> {
                            core.setAbLoop(posMs.coerceAtLeast(0L).toULong(), null)
                            app.refreshSnapshotFromCore()
                            Toast.makeText(activity, "已设定 A 点：${formatDurationMs(posMs)}", Toast.LENGTH_SHORT).show()
                        }
                        b == null -> {
                            if (posMs > a + 500L) {
                                core.setAbLoop(a.toULong(), posMs.toULong())
                                app.refreshSnapshotFromCore()
                                Toast.makeText(activity, "已开启 A-B 复读：${formatDurationMs(a)} - ${formatDurationMs(posMs)}", Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(activity, "B 点需晚于 A 点至少 0.5 秒", Toast.LENGTH_SHORT).show()
                            }
                        }
                        else -> {
                            core.clearAbLoop()
                            app.refreshSnapshotFromCore()
                            Toast.makeText(activity, "已清除 A-B 复读", Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                onOpenEqSheet = { showEqSheet = true },
                onOpenQueueSheet = { showQueueSheet = true },
                onEditTags = { editingTrack = it; pickedCoverPath = null },
                onShowTrackInfo = { inspectingTrack = it },
                onFetchOnlineLyrics = fetchOnlineLyricsAction,
            )
        }
    }

    if (showEqSheet) {
        EqualizerSheet(
            state = playerState,
            onDismiss = { showEqSheet = false },
            onToggleEq = { core.setEqEnabled(it); app.refreshSnapshotFromCore() },
            onApplyPreset = { core.applyEqPreset(it); app.refreshSnapshotFromCore() },
            onBandChange = { band, gain -> core.setEqBand(band.toUInt(), gain); app.refreshSnapshotFromCore() },
            onPreampChange = { db -> core.setPreampDb(db); app.refreshSnapshotFromCore() },
            onBalanceChange = { bal -> core.setBalance(bal); app.refreshSnapshotFromCore() },
            onMonoChange = { enabled -> core.setMono(enabled); app.refreshSnapshotFromCore() },
            onImportAutoEqClick = { autoeqPicker.launch(arrayOf("text/plain", "*/*")) },
            onClearAutoEq = { core.clearAutoeq(); app.refreshSnapshotFromCore() },
            onCrossfadeChange = { core.setCrossfadeMs(it.toUInt()); app.refreshSnapshotFromCore() },
            onSetSleepMinutes = { core.setSleepTimerMinutes(it.toUInt()); app.refreshSnapshotFromCore() },
            onSetSleepAfterTrack = { core.setSleepAfterCurrentTrack(true); app.refreshSnapshotFromCore() },
        )
    }

    if (showQueueSheet) {
        val trackMap = remember(tracks) { tracks.associateBy { it.id } }
        QueueSheet(
            state = playerState,
            trackById = trackMap,
            onDismiss = { showQueueSheet = false },
            onCreateQueue = { name -> core.createQueue(name); app.refreshSnapshotFromCore() },
            onSwitchQueue = { qid -> runCatching { core.switchQueue(qid) }; app.refreshSnapshotFromCore() },
            onDeleteQueue = { qid -> runCatching { core.deleteQueue(qid) }; app.refreshSnapshotFromCore() },
            onMoveItem = { from, to -> core.moveQueueItem(from.toUInt(), to.toUInt()); app.refreshSnapshotFromCore() },
            onRemoveItem = { idx -> core.removeQueueItem(idx.toUInt()); app.refreshSnapshotFromCore() },
            onPlayAtIndex = { ids, idx -> PlaybackService.runWithPlayer(activity) { it.playTracks(ids, idx) } },
        )
    }

    editingTrack?.let { t ->
        TagEditorSheet(
            track = t,
            pickedCoverPath = pickedCoverPath,
            onPickCoverClick = {
                coverPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            },
            onFetchOnlineClick = { fetchOnlineMetadataAction(t) },
            onSave = { title, artist, album, year ->
                scope.launch(Dispatchers.IO) {
                    val res = runCatching {
                        core.updateTrackTags(
                            TrackTagUpdate(
                                trackId = t.id,
                                title = title,
                                artist = artist,
                                album = album,
                                year = year?.toUInt(),
                                newCoverImagePath = pickedCoverPath,
                            )
                        )
                    }
                    withContext(Dispatchers.Main) {
                        if (res.isSuccess) {
                            Toast.makeText(activity, "已写回音频文件", Toast.LENGTH_SHORT).show()
                            editingTrack = null
                            pickedCoverPath = null
                            app.refreshSnapshotFromCore()
                            reloadLibrary()
                        } else {
                            Toast.makeText(activity, "保存失败：${res.exceptionOrNull()?.message}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            },
            onDismiss = { editingTrack = null; pickedCoverPath = null },
        )
    }

    addingToPlaylistTrack?.let { track ->
        AlertDialog(
            onDismissRequest = { addingToPlaylistTrack = null },
            title = { Text("加入歌单") },
            text = {
                if (playlists.isEmpty()) {
                    Text("请先在「歌单」页创建一个歌单")
                } else {
                    Column {
                        playlists.forEach { pl ->
                            TextButton(
                                onClick = {
                                    runCatching { core.addTrackToPlaylist(pl.id, track.id) }
                                    Toast.makeText(activity, "已加入「${pl.name}」", Toast.LENGTH_SHORT).show()
                                    addingToPlaylistTrack = null
                                    reloadLibrary()
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(pl.name, modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { addingToPlaylistTrack = null }) { Text("关闭") } },
        )
    }

    inspectingTrack?.let { t ->
        val khz = "%.1f".format(t.sampleRate.toFloat() / 1000f)
        val hasCueRange = t.startMs > 0uL || t.endMs > 0uL
        val cueRangeText = if (hasCueRange) {
            val endStr = if (t.endMs > 0uL) formatDurationMs(t.endMs.toLong()) else "结尾"
            "${formatDurationMs(t.startMs.toLong())} - $endStr"
        } else null
        AlertDialog(
            onDismissRequest = { inspectingTrack = null },
            title = { Text("歌曲详情") },
            text = {
                Column {
                    Text("标题：${t.title}", style = MaterialTheme.typography.bodyMedium)
                    Text("歌手：${t.artist}", style = MaterialTheme.typography.bodyMedium)
                    Text("专辑：${t.album}${if (t.year > 0u) " (${t.year})" else ""}", style = MaterialTheme.typography.bodyMedium)
                    Spacer(modifier = Modifier.height(6.dp))
                    Text("格式：${t.formatLabel} · ${khz} kHz · ${t.bitDepth}-bit · ${t.bitrateKbps} kbps", style = MaterialTheme.typography.bodyMedium)
                    Text("时长：${formatDurationMs(t.durationMs.toLong())}", style = MaterialTheme.typography.bodyMedium)
                    Text("ReplayGain：${"%+.2f".format(t.replayGainDb)} dB", style = MaterialTheme.typography.bodyMedium)
                    Text("播放次数：${t.playCount} 次", style = MaterialTheme.typography.bodyMedium)
                    if (cueRangeText != null) {
                        Text("CUE 分轨区间：$cueRangeText", style = MaterialTheme.typography.bodyMedium)
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text("文件路径：${t.path}", style = MaterialTheme.typography.labelMedium, color = colors.contentSecondary)
                }
            },
            confirmButton = { TextButton(onClick = { inspectingTrack = null }) { Text("关闭") } },
        )
    }
}

@Composable
private fun FloatingMiniPlayerPill(
    track: TrackInfo,
    isPlaying: Boolean,
    onClick: () -> Unit,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalRustTuneColors.current
    val shape = RoundedCornerShape(18.dp)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .shadow(10.dp, shape)
            .clip(shape)
            .background(colors.surfaceElevated.copy(alpha = 0.95f))
            .border(1.dp, colors.hairlineBorder, shape)
            .clickable(onClick = onClick),
    ) {
        MiniPlayerProgressBar(accentColor = colors.accentSignal)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TrackArtwork(coverPath = track.coverPath, size = 42.dp, cornerRadius = 8.dp)
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = track.title,
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.contentPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = track.artist,
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.contentSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(onClick = onPlayPause) {
                Icon(
                    imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    contentDescription = if (isPlaying) "暂停" else "播放",
                    tint = colors.contentPrimary,
                )
            }
            IconButton(onClick = onNext) {
                Icon(
                    imageVector = Icons.Rounded.SkipNext,
                    contentDescription = "下一首",
                    tint = colors.contentPrimary,
                )
            }
        }
    }
}

@Composable
private fun MiniPlayerProgressBar(accentColor: Color) {
    val progress by PlayerStateHolder.progress.collectAsState()
    val fraction = if (progress.durationMs > 0L) {
        (progress.positionMs.toFloat() / progress.durationMs.toFloat()).coerceIn(0f, 1f)
    } else 0f
    LinearProgressIndicator(
        progress = { fraction },
        color = accentColor,
        trackColor = Color.Transparent,
        modifier = Modifier.fillMaxWidth().height(2.dp),
    )
}
