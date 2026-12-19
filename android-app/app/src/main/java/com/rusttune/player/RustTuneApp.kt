package com.rusttune.player

import android.app.Application
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import uniffi.rusttune_core.PlaybackStatus
import uniffi.rusttune_core.QueueState
import uniffi.rusttune_core.RepeatMode
import uniffi.rusttune_core.RustTuneCore
import uniffi.rusttune_core.TrackInfo
import java.io.File

/**
 * Low-frequency state: only changes on track switch, play/pause, EQ, or queue edits.
 * Collecting this never triggers recomposition during normal playback ticks!
 */
data class PlayerUiState(
    val currentTrack: TrackInfo? = null,
    val status: PlaybackStatus = PlaybackStatus.STOPPED,
    val repeatMode: RepeatMode = RepeatMode.ALL,
    val shuffle: Boolean = false,
    val playbackSpeed: Float = 1.0f,
    val crossfadeMs: Int = 0,
    val eqEnabled: Boolean = true,
    val eqBands: List<Float> = List(10) { 0f },
    val preampDb: Float = 0f,
    val balance: Float = 0f,
    val mono: Boolean = false,
    val autoeqName: String? = null,
    val activeDeviceKey: String = "speaker",
    val queues: List<QueueState> = emptyList(),
    val activeQueueId: String = "default",
    val sleepAfterTrack: Boolean = false,
    val abLoopAMs: Long? = null,
    val abLoopBMs: Long? = null,
)

/**
 * High-frequency playback tick state (10Hz): collected ONLY by the progress bar,
 * Now Playing scrubber/lyrics, and FFT spectrum canvas so song lists stay locked at 120Hz.
 */
data class PlaybackProgressState(
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val spectrumBars: List<Float> = List(24) { 0f },
    val sleepTimerSecs: Long = 0L,
)

object PlayerStateHolder {
    private val _state = MutableStateFlow(PlayerUiState())
    val state: StateFlow<PlayerUiState> = _state.asStateFlow()

    private val _progress = MutableStateFlow(PlaybackProgressState())
    val progress: StateFlow<PlaybackProgressState> = _progress.asStateFlow()

    fun update(block: (PlayerUiState) -> PlayerUiState) {
        _state.value = block(_state.value)
    }

    fun updateProgress(block: (PlaybackProgressState) -> PlaybackProgressState) {
        _progress.value = block(_progress.value)
    }
}

class RustTuneApp : Application() {
    lateinit var core: RustTuneCore
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        val dbFile = File(filesDir, "rusttune.db")
        val coverDir = File(cacheDir, "covers")
        coverDir.mkdirs()
        core = RustTuneCore(dbFile.absolutePath, coverDir.absolutePath)
        refreshSnapshotFromCore()
    }

    fun refreshSnapshotFromCore() {
        val curId = core.currentTrackId()
        val curTrack = curId?.let { runCatching { core.getTrack(it) }.getOrNull() }
        val ab = core.abLoopState()
        PlayerStateHolder.update { old ->
            old.copy(
                currentTrack = curTrack,
                status = core.playbackStatus(),
                repeatMode = core.repeatMode(),
                shuffle = core.shuffle(),
                playbackSpeed = core.playbackSpeed(),
                crossfadeMs = core.crossfadeMs().toInt(),
                eqEnabled = core.eqEnabled(),
                eqBands = core.eqBands(),
                preampDb = core.preampDb(),
                balance = core.balance(),
                mono = core.mono(),
                autoeqName = core.autoeqName(),
                queues = core.listQueues(),
                activeQueueId = core.activeQueueId(),
                sleepAfterTrack = core.sleepAfterCurrentTrack(),
                abLoopAMs = ab.aMs?.toLong(),
                abLoopBMs = ab.bMs?.toLong(),
            )
        }
        PlayerStateHolder.updateProgress { old ->
            old.copy(
                positionMs = core.positionMs().toLong(),
                durationMs = core.durationMs().toLong(),
                sleepTimerSecs = core.sleepTimerRemainingSecs().toLong(),
            )
        }
    }

    companion object {
        lateinit var instance: RustTuneApp
            private set
    }
}
