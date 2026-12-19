package com.rusttune.player.service

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.rusttune.player.MainActivity
import com.rusttune.player.RustTuneApp
import uniffi.rusttune_core.PlaybackStatus
import uniffi.rusttune_core.TrackInfo
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Full AndroidX Media3 MediaLibraryService (also compatible with legacy MediaBrowserService).
 * Enables seamless integration with Xiaomi CarWith, OPPO Car+, vivo Jovi InCar, CarLife+,
 * Android Auto, lock screen, notifications, and steering-wheel media keys.
 */
@UnstableApi
class PlaybackService : MediaLibraryService() {

    private var mediaLibrarySession: MediaLibrarySession? = null
    private var rustPlayer: RustAudioTrackPlayer? = null

    override fun onCreate() {
        super.onCreate()
        val app = application as RustTuneApp
        val player = RustAudioTrackPlayer(this, app.core, Looper.getMainLooper())
        rustPlayer = player
        activePlayer = player

        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        mediaLibrarySession = MediaLibrarySession.Builder(this, player, CarLibraryCallback())
            .setSessionActivity(openAppIntent)
            .build()

        // Drain any playback command queued while service was restarting after OS kill
        while (true) {
            val action = pendingActions.poll() ?: break
            action(player)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY_PAUSE -> {
                val core = (application as RustTuneApp).core
                if (core.playbackStatus() == PlaybackStatus.PLAYING) {
                    rustPlayer?.pauseInternal()
                } else {
                    rustPlayer?.playInternal()
                }
            }
            ACTION_NEXT -> rustPlayer?.skipNextInternal()
            ACTION_PREV -> rustPlayer?.skipPrevInternal()
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        return mediaLibrarySession
    }

    override fun onDestroy() {
        activePlayer = null
        mediaLibrarySession?.run {
            player.release()
            release()
            mediaLibrarySession = null
        }
        super.onDestroy()
    }

    private inner class CarLibraryCallback : MediaLibrarySession.Callback {

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val rootItem = buildBrowsableItem(ROOT_ID, "留声 · 本地无损", MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
            return Futures.immediateFuture(LibraryResult.ofItem(rootItem, params))
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val core = (application as RustTuneApp).core
            val items: List<MediaItem> = when {
                parentId == ROOT_ID -> listOf(
                    buildBrowsableItem(CAT_ALL, "全部歌曲", MediaMetadata.MEDIA_TYPE_FOLDER_MIXED),
                    buildBrowsableItem(CAT_FAV, "我喜欢的", MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS),
                    buildBrowsableItem(CAT_RECENT, "最近播放", MediaMetadata.MEDIA_TYPE_FOLDER_MIXED),
                    buildBrowsableItem(CAT_PLAYLISTS, "我的歌单", MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS),
                )
                parentId == CAT_ALL -> {
                    runCatching { core.listTracks() }.getOrDefault(emptyList())
                        .take(200)
                        .map { trackToMediaItem(it, CAT_ALL) }
                }
                parentId == CAT_FAV -> {
                    runCatching { core.listFavorites() }.getOrDefault(emptyList())
                        .map { trackToMediaItem(it, CAT_FAV) }
                }
                parentId == CAT_RECENT -> {
                    runCatching { core.listRecentlyPlayed(50u) }.getOrDefault(emptyList())
                        .map { trackToMediaItem(it, CAT_RECENT) }
                }
                parentId == CAT_PLAYLISTS -> {
                    runCatching { core.listPlaylists() }.getOrDefault(emptyList())
                        .map { pl ->
                            buildBrowsableItem("pl_${pl.id}", "${pl.name} (${pl.trackCount})", MediaMetadata.MEDIA_TYPE_PLAYLIST)
                        }
                }
                parentId.startsWith("pl_") -> {
                    val pid = parentId.removePrefix("pl_").toLongOrNull()
                    if (pid != null) {
                        runCatching { core.listPlaylistTracks(pid) }.getOrDefault(emptyList())
                            .map { trackToMediaItem(it, parentId) }
                    } else emptyList()
                }
                else -> emptyList()
            }
            return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val trackId = parseTrackId(mediaId)
            if (trackId != null) {
                val track = runCatching { (application as RustTuneApp).core.getTrack(trackId) }.getOrNull()
                if (track != null) {
                    return Futures.immediateFuture(LibraryResult.ofItem(trackToMediaItem(track, CAT_ALL), null))
                }
            }
            return Futures.immediateFuture(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE))
        }

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val firstId = mediaItems.getOrNull(startIndex.coerceAtLeast(0))?.mediaId
                ?: mediaItems.firstOrNull()?.mediaId
            if (firstId != null) {
                handleCarPlayMediaId(firstId)
            }
            return super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> {
            val firstId = mediaItems.firstOrNull()?.mediaId
            if (firstId != null) {
                handleCarPlayMediaId(firstId)
            }
            return Futures.immediateFuture(mediaItems)
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> {
            val count = runCatching { (application as RustTuneApp).core.searchTracks(query).size }.getOrDefault(0)
            session.notifySearchResultChanged(browser, query, count, params)
            return Futures.immediateFuture(LibraryResult.ofVoid(params))
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val results = runCatching { (application as RustTuneApp).core.searchTracks(query) }
                .getOrDefault(emptyList())
                .take(50)
                .map { trackToMediaItem(it, CAT_ALL) }
            return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(results), params))
        }
    }

    private fun handleCarPlayMediaId(mediaId: String) {
        val core = (application as RustTuneApp).core
        val player = rustPlayer ?: return
        val parts = mediaId.split(":")
        val category = if (parts.size == 2) parts[0] else CAT_ALL
        val trackId = parseTrackId(mediaId) ?: return

        val tracks: List<TrackInfo> = when {
            category == CAT_FAV -> runCatching { core.listFavorites() }.getOrDefault(emptyList())
            category == CAT_RECENT -> runCatching { core.listRecentlyPlayed(50u) }.getOrDefault(emptyList())
            category.startsWith("pl_") -> {
                val pid = category.removePrefix("pl_").toLongOrNull()
                if (pid != null) runCatching { core.listPlaylistTracks(pid) }.getOrDefault(emptyList()) else emptyList()
            }
            else -> runCatching { core.listTracks() }.getOrDefault(emptyList())
        }

        val ids = tracks.map { it.id }
        val idx = ids.indexOf(trackId)
        if (idx >= 0) {
            player.playTracks(ids, idx)
        } else {
            player.playTracks(listOf(trackId), 0)
        }
    }

    private fun parseTrackId(mediaId: String): Long? {
        return mediaId.substringAfterLast(':').toLongOrNull()
    }

    private fun buildBrowsableItem(id: String, title: String, mediaType: Int): MediaItem {
        val meta = MediaMetadata.Builder()
            .setTitle(title)
            .setIsBrowsable(true)
            .setIsPlayable(false)
            .setMediaType(mediaType)
            .build()
        return MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(meta)
            .build()
    }

    private fun trackToMediaItem(track: TrackInfo, category: String): MediaItem {
        val metaBuilder = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
            .setAlbumTitle(track.album)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)

        // Embed compact artwork bytes directly over Binder so CarWith / CarLife+ always display album art
        track.coverPath?.let { path ->
            val file = File(path)
            if (file.exists() && file.length() in 1L..512_000L) {
                runCatching { file.readBytes() }.getOrNull()?.let { bytes ->
                    metaBuilder.setArtworkData(bytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                }
            }
        }

        return MediaItem.Builder()
            .setMediaId("$category:${track.id}")
            .setMediaMetadata(metaBuilder.build())
            .build()
    }

    companion object {
        const val ROOT_ID = "vinyx_root"
        const val CAT_ALL = "cat_all"
        const val CAT_FAV = "cat_fav"
        const val CAT_RECENT = "cat_recent"
        const val CAT_PLAYLISTS = "cat_playlists"

        const val ACTION_PLAY_PAUSE = "com.rusttune.player.ACTION_PLAY_PAUSE"
        const val ACTION_NEXT = "com.rusttune.player.ACTION_NEXT"
        const val ACTION_PREV = "com.rusttune.player.ACTION_PREV"

        @Volatile
        var activePlayer: RustAudioTrackPlayer? = null
            private set

        private val pendingActions = ConcurrentLinkedQueue<(RustAudioTrackPlayer) -> Unit>()

        /** Guarantees playback actions execute even if Android killed PlaybackService while paused. */
        fun runWithPlayer(context: Context, action: (RustAudioTrackPlayer) -> Unit) {
            val existing = activePlayer
            if (existing != null) {
                action(existing)
            } else {
                pendingActions.add(action)
                runCatching {
                    context.startService(Intent(context, PlaybackService::class.java))
                }
            }
        }
    }
}
