package com.rusttune.player.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.rusttune.player.PlayerStateHolder
import com.rusttune.player.RustTuneApp
import com.rusttune.player.widget.RustTuneWidget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import uniffi.rusttune_core.PlaybackStatus
import uniffi.rusttune_core.RustTuneCore
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@UnstableApi
class RustAudioTrackPlayer(
    private val context: Context,
    private val core: RustTuneCore,
    looper: Looper,
) : SimpleBasePlayer(looper) {

    private val mainHandler = Handler(looper)
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val wakeLock: PowerManager.WakeLock = powerManager.newWakeLock(
        PowerManager.PARTIAL_WAKE_LOCK,
        "Vinyx::AudioPlaybackLock",
    ).apply { setReferenceCounted(false) }

    private val running = AtomicBoolean(true)
    private val flushRequested = AtomicBoolean(false)
    private val myGeneration = ACTIVE_GENERATION.incrementAndGet()
    @Volatile
    private var audioTrack: AudioTrack? = null
    private var audioThread: Thread? = null
    private var resumeOnFocusGain = false

    companion object {
        // Strict process-wide generation token: guarantees ZERO duplicate audio threads can ever pull from Rust simultaneously!
        private val ACTIVE_GENERATION = AtomicLong(0L)
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                resumeOnFocusGain = false
                pauseInternal()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                resumeOnFocusGain = core.playbackStatus() == PlaybackStatus.PLAYING
                pauseInternal()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                audioTrack?.setVolume(0.25f)
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                audioTrack?.setVolume(1.0f)
                if (resumeOnFocusGain) {
                    resumeOnFocusGain = false
                    playInternal()
                }
            }
        }
    }

    private val focusRequest: AudioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
        )
        .setOnAudioFocusChangeListener(focusListener)
        .build()

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                pauseInternal()
            }
        }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            detectAndApplyDeviceEq()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            detectAndApplyDeviceEq()
        }
    }

    init {
        context.registerReceiver(noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler)
        detectAndApplyDeviceEq()
        startAudioThread()
    }

    private fun detectAndApplyDeviceEq() {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val bt = outputs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
        }
        val wired = outputs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_USB_DEVICE
        }
        val key = when {
            bt != null -> "bt:${bt.productName}"
            wired != null -> "wired:${wired.productName}"
            else -> "speaker"
        }
        val profile = core.onAudioDeviceChanged(key)
        PlayerStateHolder.update {
            it.copy(
                activeDeviceKey = profile.deviceKey,
                eqEnabled = profile.enabled,
                eqBands = profile.bandsDb,
                autoeqName = profile.autoeqName,
            )
        }
    }

    private fun buildAudioTrack(): AudioTrack {
        val sampleRate = 48000
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(16384)
        // Generous ~340ms hardware ring buffer to completely eliminate underruns/stuttering
        val bufferSizeBytes = maxOf(minBuf * 4, 65536)

        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setBufferSizeInBytes(bufferSizeBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    private fun releaseTrackSafely(track: AudioTrack?) {
        if (track == null) return
        runCatching {
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                track.pause()
            }
            track.flush()
            track.stop()
            track.release()
        }
    }

    private fun startAudioThread() {
        audioThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            var track: AudioTrack? = null
            var lastUiPushMs = 0L

            try {
                while (running.get() && ACTIVE_GENERATION.get() == myGeneration) {
                    val statusNow = core.playbackStatus()
                    if (statusNow != PlaybackStatus.PLAYING) {
                        // Release AudioTrack completely while paused so lock-screen audio suspension can never corrupt it!
                        if (track != null) {
                            releaseTrackSafely(track)
                            track = null
                            audioTrack = null
                        }
                        if (wakeLock.isHeld) {
                            runCatching { wakeLock.release() }
                        }
                        Thread.sleep(45)
                        continue
                    }

                    // Ensure WakeLock is held while actively playing so screen-off/on never throttles CPU
                    if (!wakeLock.isHeld) {
                        runCatching { wakeLock.acquire(6 * 60 * 60 * 1000L) }
                    }

                    // Recreate a fresh, clean AudioTrack whenever resuming from pause/lockscreen
                    if (track == null || track.state != AudioTrack.STATE_INITIALIZED) {
                        releaseTrackSafely(track)
                        track = buildAudioTrack().also {
                            audioTrack = it
                            it.play()
                        }
                    }

                    // Instant buffer flush on seek/skip/track-switch for 0ms stale audio tail
                    if (flushRequested.getAndSet(false) && track != null) {
                        runCatching {
                            track.pause()
                            track.flush()
                            track.play()
                        }
                    }

                    // Single batched UniFFI call pulling 4096 stereo frames (~85ms at 48kHz)
                    val chunk = core.pullPcmI16(4096u)
                    if (chunk.status == PlaybackStatus.PLAYING && chunk.pcmBytes.isNotEmpty()) {
                        val written = track.write(chunk.pcmBytes, 0, chunk.pcmBytes.size, AudioTrack.WRITE_BLOCKING)
                        if (written < 0) {
                            // Self-heal immediately on ERROR_DEAD_OBJECT / hardware reroute after screen lock
                            releaseTrackSafely(track)
                            track = null
                            audioTrack = null
                        }
                    }

                    val now = android.os.SystemClock.elapsedRealtime()
                    if (chunk.trackChanged || chunk.sleepTimerTriggered || now - lastUiPushMs >= 100L) {
                        lastUiPushMs = now
                        PlayerStateHolder.updateProgress {
                            it.copy(
                                positionMs = chunk.positionMs.toLong(),
                                durationMs = chunk.durationMs.toLong(),
                                spectrumBars = chunk.spectrumBars,
                                sleepTimerSecs = chunk.sleepTimerRemainingSecs.toLong(),
                            )
                        }
                        if (chunk.trackChanged || chunk.sleepTimerTriggered || PlayerStateHolder.state.value.status != chunk.status) {
                            val curTrack = if (chunk.trackChanged) {
                                chunk.currentTrackId?.let { runCatching { core.getTrack(it) }.getOrNull() }
                            } else {
                                PlayerStateHolder.state.value.currentTrack
                            }
                            PlayerStateHolder.update { old ->
                                old.copy(
                                    currentTrack = curTrack,
                                    status = chunk.status,
                                    sleepAfterTrack = if (chunk.sleepTimerTriggered) false else old.sleepAfterTrack,
                                    abLoopAMs = if (chunk.trackChanged) null else old.abLoopAMs,
                                    abLoopBMs = if (chunk.trackChanged) null else old.abLoopBMs,
                                )
                            }
                            mainHandler.post { invalidateState() }
                            updateWidgetAsync()
                        }
                    }
                }
            } finally {
                releaseTrackSafely(track)
                audioTrack = null
                if (wakeLock.isHeld) {
                    runCatching { wakeLock.release() }
                }
            }
        }, "Vinyx-AudioOut-$myGeneration").apply { start() }
    }

    fun playTracks(trackIds: List<Long>, startIndex: Int) {
        if (requestFocus()) {
            runCatching { core.playTracks(trackIds, startIndex.toUInt()) }
            flushRequested.set(true)
            RustTuneApp.instance.refreshSnapshotFromCore()
            mainHandler.post { invalidateState() }
            updateWidgetAsync()
        }
    }

    fun playInternal() {
        if (requestFocus()) {
            core.play()
            RustTuneApp.instance.refreshSnapshotFromCore()
            mainHandler.post { invalidateState() }
            updateWidgetAsync()
        }
    }

    fun pauseInternal() {
        core.pause()
        RustTuneApp.instance.refreshSnapshotFromCore()
        mainHandler.post { invalidateState() }
        updateWidgetAsync()
    }

    fun skipNextInternal() {
        runCatching { core.nextTrack() }
        flushRequested.set(true)
        RustTuneApp.instance.refreshSnapshotFromCore()
        mainHandler.post { invalidateState() }
        updateWidgetAsync()
    }

    fun skipPrevInternal() {
        runCatching { core.prevTrack() }
        flushRequested.set(true)
        RustTuneApp.instance.refreshSnapshotFromCore()
        mainHandler.post { invalidateState() }
        updateWidgetAsync()
    }

    fun seekToInternal(ms: Long) {
        val clamped = ms.coerceAtLeast(0L)
        runCatching { core.seekMs(clamped.toULong()) }
        flushRequested.set(true)
        PlayerStateHolder.updateProgress { it.copy(positionMs = clamped) }
        mainHandler.post { invalidateState() }
    }

    private fun requestFocus(): Boolean {
        return audioManager.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun updateWidgetAsync() {
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { RustTuneWidget.refreshAll(context) }
        }
    }

    override fun getState(): State {
        val ui = PlayerStateHolder.state.value
        val cur = ui.currentTrack
        val isPlaying = ui.status == PlaybackStatus.PLAYING

        val commands = Player.Commands.Builder()
            .addAll(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_STOP,
                Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_METADATA,
                Player.COMMAND_GET_TIMELINE,
            )
            .build()

        val mediaItems = if (cur != null) {
            val metaBuilder = MediaMetadata.Builder()
                .setTitle(cur.title)
                .setArtist(cur.artist)
                .setAlbumTitle(cur.album)
            cur.coverPath?.let { path ->
                val f = File(path)
                if (f.exists() && f.length() in 1L..512_000L) {
                    runCatching { f.readBytes() }.getOrNull()?.let { bytes ->
                        metaBuilder.setArtworkData(bytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    }
                }
            }
            val item = MediaItem.Builder()
                .setMediaId(cur.id.toString())
                .setMediaMetadata(metaBuilder.build())
                .build()
            listOf(
                MediaItemData.Builder(cur.id)
                    .setMediaItem(item)
                    .setDurationUs(cur.durationMs.toLong().coerceAtLeast(1L) * 1000L)
                    .setIsSeekable(true)
                    .build()
            )
        } else {
            emptyList()
        }

        val playbackState = when {
            cur == null -> Player.STATE_IDLE
            ui.status == PlaybackStatus.STOPPED -> Player.STATE_ENDED
            else -> Player.STATE_READY
        }

        return State.Builder()
            .setAvailableCommands(commands)
            .setPlayWhenReady(isPlaying, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(playbackState)
            .setPlaylist(mediaItems)
            .setCurrentMediaItemIndex(if (mediaItems.isEmpty()) 0 else 0)
            .setContentPositionMs { PlayerStateHolder.progress.value.positionMs }
            .build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (playWhenReady) playInternal() else pauseInternal()
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        core.stop()
        RustTuneApp.instance.refreshSnapshotFromCore()
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(
        mediaItemIndex: Int,
        positionMs: Long,
        seekCommand: Int,
    ): ListenableFuture<*> {
        when (seekCommand) {
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> skipNextInternal()
            Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> skipPrevInternal()
            else -> seekToInternal(positionMs)
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleRelease(): ListenableFuture<*> {
        running.set(false)
        runCatching { audioThread?.join(600) }
        audioThread = null
        runCatching { context.unregisterReceiver(noisyReceiver) }
        runCatching { audioManager.unregisterAudioDeviceCallback(deviceCallback) }
        runCatching { audioManager.abandonAudioFocusRequest(focusRequest) }
        releaseTrackSafely(audioTrack)
        audioTrack = null
        if (wakeLock.isHeld) {
            runCatching { wakeLock.release() }
        }
        return Futures.immediateVoidFuture()
    }
}
