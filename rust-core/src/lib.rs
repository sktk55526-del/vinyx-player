pub mod audio;
pub mod library;
pub mod lyrics;

uniffi::setup_scaffolding!();

use crate::audio::engine::{
    AbLoopState, PcmChunk, PlaybackEngine, PlaybackStatus, QueueState, RepeatMode, TrackPathEntry,
};
use crate::library::cue::strip_cue_virtual_path;
use crate::library::db::{DeviceEqProfile, GroupSummary, LibraryDb, PlaylistSummary, TrackInfo};
use crate::library::playlist_io::{export_playlist_m3u, import_playlist_m3u};
use crate::library::scanner::{scan_directories, ScanReport};
use crate::library::tag_editor::{update_track_tags, TrackTagUpdate};
use crate::lyrics::parser::{
    find_active_line, load_lyrics_for_track, parse_lrc_or_plain, LyricLine,
};
use parking_lot::Mutex;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::{SystemTime, UNIX_EPOCH};

const SETTING_REPEAT_MODE: &str = "repeat_mode";
const SETTING_SHUFFLE: &str = "shuffle";
const SETTING_PLAYBACK_SPEED: &str = "playback_speed";
const SETTING_CROSSFADE_MS: &str = "crossfade_ms";
const SETTING_MIN_DURATION_MS: &str = "min_duration_ms";
const SETTING_BALANCE: &str = "balance";
const SETTING_PREAMP_DB: &str = "preamp_db";
const SETTING_MONO: &str = "mono";
const DEFAULT_MIN_DURATION_MS: u64 = 30_000;

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum CoreError {
    #[error("{reason}")]
    Generic { reason: String },
}

impl From<String> for CoreError {
    fn from(reason: String) -> Self {
        Self::Generic { reason }
    }
}

/// Main UniFFI facade exposed to Android Kotlin.
/// Thread-safe singleton managing the Rust audio engine, SQLite FTS5 library, lyrics, EQ, and queues.
#[derive(uniffi::Object)]
pub struct RustTuneCore {
    db: Mutex<LibraryDb>,
    engine: Mutex<PlaybackEngine>,
    cover_cache_dir: PathBuf,
    autoeq_raw_by_device: Mutex<std::collections::HashMap<String, (String, String)>>,
    min_duration_ms: AtomicU64,
}

#[uniffi::export]
impl RustTuneCore {
    #[uniffi::constructor]
    pub fn new(db_path: String, cover_cache_dir: String) -> Result<Arc<Self>, CoreError> {
        let db = LibraryDb::open(&db_path)?;
        let mut engine = PlaybackEngine::new();

        // Register all existing tracks into playback engine
        let tracks = db.list_tracks()?;
        let entries = tracks
            .iter()
            .map(|t| TrackPathEntry {
                id: t.id,
                path: PathBuf::from(strip_cue_virtual_path(&t.path)),
                replay_gain_db: t.replay_gain_db,
                start_ms: t.start_ms,
                end_ms: t.end_ms,
            })
            .collect();
        engine.register_track_paths(entries);

        // Restore persisted multiple queues
        if let Ok((queues, active_id)) = db.load_queues() {
            engine.load_persisted_queues(queues, active_id.as_deref());
        }

        // Restore persisted playback preferences
        if let Ok(Some(raw)) = db.get_setting(SETTING_REPEAT_MODE) {
            if let Some(mode) = parse_repeat_mode(&raw) {
                engine.set_repeat_mode(mode);
            }
        }
        if let Ok(Some(raw)) = db.get_setting(SETTING_SHUFFLE) {
            if let Ok(enabled) = raw.parse::<bool>() {
                engine.set_shuffle(enabled);
            }
        }
        if let Ok(Some(raw)) = db.get_setting(SETTING_PLAYBACK_SPEED) {
            if let Ok(speed) = raw.parse::<f32>() {
                if speed.is_finite() {
                    engine.set_playback_speed(speed);
                }
            }
        }
        if let Ok(Some(raw)) = db.get_setting(SETTING_CROSSFADE_MS) {
            if let Ok(ms) = raw.parse::<u32>() {
                engine.set_crossfade_ms(ms);
            }
        }
        let min_duration_ms = db
            .get_setting(SETTING_MIN_DURATION_MS)
            .ok()
            .flatten()
            .and_then(|raw| raw.parse::<u64>().ok())
            .unwrap_or(DEFAULT_MIN_DURATION_MS);
        if let Ok(Some(raw)) = db.get_setting(SETTING_BALANCE) {
            if let Ok(val) = raw.parse::<f32>() {
                engine.set_balance(val);
            }
        }
        if let Ok(Some(raw)) = db.get_setting(SETTING_PREAMP_DB) {
            if let Ok(val) = raw.parse::<f32>() {
                engine.set_preamp_db(val);
            }
        }
        if let Ok(Some(raw)) = db.get_setting(SETTING_MONO) {
            if let Ok(val) = raw.parse::<bool>() {
                engine.set_mono(val);
            }
        }

        // Restore default speaker EQ if saved
        if let Ok(Some(eq)) = db.load_device_eq("speaker") {
            engine.set_eq_enabled(eq.enabled);
            engine.set_eq_all_bands(&eq.bands_db);
            if let (Some(name), Some(raw)) = (eq.autoeq_name, eq.autoeq_raw_txt) {
                let _ = engine.import_autoeq_txt(&name, &raw);
            }
        }

        Ok(Arc::new(Self {
            db: Mutex::new(db),
            engine: Mutex::new(engine),
            cover_cache_dir: PathBuf::from(cover_cache_dir),
            autoeq_raw_by_device: Mutex::new(std::collections::HashMap::new()),
            min_duration_ms: AtomicU64::new(min_duration_ms),
        }))
    }

    // --- Library Scanning & Queries ---
    pub fn scan_music_folders(
        &self,
        roots: Vec<String>,
        min_duration_ms: u64,
    ) -> Result<ScanReport, CoreError> {
        self.min_duration_ms
            .store(min_duration_ms, Ordering::Relaxed);
        let db = self.db.lock();
        let _ = db.set_setting(SETTING_MIN_DURATION_MS, &min_duration_ms.to_string());
        let report = scan_directories(&db, &roots, &self.cover_cache_dir, min_duration_ms)?;
        let tracks = db.list_tracks()?;
        drop(db);

        let entries = tracks
            .iter()
            .map(|t| TrackPathEntry {
                id: t.id,
                path: PathBuf::from(strip_cue_virtual_path(&t.path)),
                replay_gain_db: t.replay_gain_db,
                start_ms: t.start_ms,
                end_ms: t.end_ms,
            })
            .collect();
        self.engine.lock().register_track_paths(entries);
        Ok(report)
    }

    pub fn list_tracks(&self) -> Result<Vec<TrackInfo>, CoreError> {
        Ok(self.db.lock().list_tracks()?)
    }

    pub fn get_track(&self, track_id: i64) -> Result<Option<TrackInfo>, CoreError> {
        Ok(self.db.lock().get_track(track_id)?)
    }

    pub fn search_tracks(&self, query: String) -> Result<Vec<TrackInfo>, CoreError> {
        Ok(self.db.lock().search_tracks(&query)?)
    }

    pub fn list_albums(&self) -> Result<Vec<GroupSummary>, CoreError> {
        Ok(self.db.lock().list_albums()?)
    }

    pub fn list_artists(&self) -> Result<Vec<GroupSummary>, CoreError> {
        Ok(self.db.lock().list_artists()?)
    }

    pub fn list_folders(&self) -> Result<Vec<GroupSummary>, CoreError> {
        Ok(self.db.lock().list_folders()?)
    }

    pub fn list_tracks_by_filter(
        &self,
        kind: String,
        value: String,
    ) -> Result<Vec<TrackInfo>, CoreError> {
        Ok(self.db.lock().list_tracks_by_filter(&kind, &value)?)
    }

    pub fn toggle_favorite(&self, track_id: i64) -> Result<bool, CoreError> {
        Ok(self.db.lock().toggle_favorite(track_id)?)
    }

    pub fn list_favorites(&self) -> Result<Vec<TrackInfo>, CoreError> {
        Ok(self.db.lock().list_favorites()?)
    }

    pub fn list_recently_played(&self, limit: u32) -> Result<Vec<TrackInfo>, CoreError> {
        Ok(self.db.lock().list_recently_played(limit)?)
    }

    pub fn list_most_played(&self, limit: u32) -> Result<Vec<TrackInfo>, CoreError> {
        Ok(self.db.lock().list_most_played(limit)?)
    }

    pub fn list_recently_added(&self, limit: u32) -> Result<Vec<TrackInfo>, CoreError> {
        Ok(self.db.lock().list_recently_added(limit)?)
    }

    // --- Playlists & M3U ---
    pub fn create_playlist(&self, name: String) -> Result<i64, CoreError> {
        Ok(self.db.lock().create_playlist(&name, now_epoch())?)
    }

    pub fn delete_playlist(&self, playlist_id: i64) -> Result<(), CoreError> {
        Ok(self.db.lock().delete_playlist(playlist_id)?)
    }

    pub fn add_track_to_playlist(&self, playlist_id: i64, track_id: i64) -> Result<(), CoreError> {
        Ok(self
            .db
            .lock()
            .add_track_to_playlist(playlist_id, track_id)?)
    }

    pub fn remove_track_from_playlist(
        &self,
        playlist_id: i64,
        track_id: i64,
    ) -> Result<(), CoreError> {
        Ok(self
            .db
            .lock()
            .remove_track_from_playlist(playlist_id, track_id)?)
    }

    pub fn list_playlists(&self) -> Result<Vec<PlaylistSummary>, CoreError> {
        Ok(self.db.lock().list_playlists()?)
    }

    pub fn list_playlist_tracks(&self, playlist_id: i64) -> Result<Vec<TrackInfo>, CoreError> {
        Ok(self.db.lock().list_playlist_tracks(playlist_id)?)
    }

    pub fn export_playlist_m3u(
        &self,
        playlist_id: i64,
        output_path: String,
    ) -> Result<u32, CoreError> {
        Ok(export_playlist_m3u(
            &self.db.lock(),
            playlist_id,
            Path::new(&output_path),
        )?)
    }

    pub fn import_playlist_m3u(
        &self,
        m3u_path: String,
        playlist_name: String,
    ) -> Result<u32, CoreError> {
        Ok(import_playlist_m3u(
            &self.db.lock(),
            Path::new(&m3u_path),
            &playlist_name,
        )?)
    }

    // --- Tag & Cover Editor ---
    pub fn update_track_tags(&self, update: TrackTagUpdate) -> Result<TrackInfo, CoreError> {
        Ok(update_track_tags(
            &self.db.lock(),
            &self.cover_cache_dir,
            update,
        )?)
    }

    // --- Excluded Folders ---
    pub fn list_excluded_folders(&self) -> Result<Vec<String>, CoreError> {
        Ok(self.db.lock().list_excluded_folders()?)
    }

    pub fn add_excluded_folder(&self, pattern: String) -> Result<(), CoreError> {
        Ok(self.db.lock().add_excluded_folder(&pattern)?)
    }

    pub fn remove_excluded_folder(&self, pattern: String) -> Result<(), CoreError> {
        Ok(self.db.lock().remove_excluded_folder(&pattern)?)
    }

    // --- Playback & Multiple Queues ---
    pub fn play_tracks(&self, track_ids: Vec<i64>, start_index: u32) -> Result<(), CoreError> {
        let start_track_id = track_ids.get(start_index as usize).copied();
        let resume_ms = if let Some(tid) = start_track_id {
            let db = self.db.lock();
            let _ = db.record_play(tid, now_epoch());
            if let Ok(Some(t)) = db.get_track(tid) {
                // Auto-resume for long audio tracks (>= 10 min)
                if t.duration_ms >= 600_000
                    && t.resume_ms > 5_000
                    && t.resume_ms + 5_000 < t.duration_ms
                {
                    t.resume_ms
                } else {
                    0
                }
            } else {
                0
            }
        } else {
            0
        };

        let mut eng = self.engine.lock();
        eng.set_queue_tracks(track_ids, start_index, resume_ms)?;
        let queues = eng.queues();
        let active_id = eng.active_queue().id.clone();
        drop(eng);
        let _ = self.db.lock().save_queues(&queues, &active_id);
        Ok(())
    }

    pub fn list_queues(&self) -> Vec<QueueState> {
        self.engine.lock().queues()
    }

    pub fn active_queue_id(&self) -> String {
        self.engine.lock().active_queue().id.clone()
    }

    pub fn create_queue(&self, name: String) -> QueueState {
        let id = format!("q_{}", now_epoch());
        let mut eng = self.engine.lock();
        let q = eng.create_queue(id, name);
        let queues = eng.queues();
        let active_id = eng.active_queue().id.clone();
        drop(eng);
        let _ = self.db.lock().save_queues(&queues, &active_id);
        q
    }

    pub fn switch_queue(&self, queue_id: String) -> Result<(), CoreError> {
        let mut eng = self.engine.lock();
        eng.switch_queue(&queue_id)?;
        let queues = eng.queues();
        let active_id = eng.active_queue().id.clone();
        drop(eng);
        let _ = self.db.lock().save_queues(&queues, &active_id);
        Ok(())
    }

    pub fn delete_queue(&self, queue_id: String) -> Result<(), CoreError> {
        let mut eng = self.engine.lock();
        eng.delete_queue(&queue_id)?;
        let queues = eng.queues();
        let active_id = eng.active_queue().id.clone();
        drop(eng);
        let _ = self.db.lock().save_queues(&queues, &active_id);
        Ok(())
    }

    pub fn move_queue_item(&self, from_index: u32, to_index: u32) {
        let mut eng = self.engine.lock();
        eng.move_queue_item(from_index, to_index);
        let queues = eng.queues();
        let active_id = eng.active_queue().id.clone();
        drop(eng);
        let _ = self.db.lock().save_queues(&queues, &active_id);
    }

    pub fn remove_queue_item(&self, index: u32) {
        let mut eng = self.engine.lock();
        eng.remove_queue_item(index);
        let queues = eng.queues();
        let active_id = eng.active_queue().id.clone();
        drop(eng);
        let _ = self.db.lock().save_queues(&queues, &active_id);
    }

    pub fn enqueue_next(&self, track_id: i64) -> Result<(), CoreError> {
        let mut eng = self.engine.lock();
        eng.enqueue_next(track_id)?;
        let queues = eng.queues();
        let active_id = eng.active_queue().id.clone();
        drop(eng);
        let _ = self.db.lock().save_queues(&queues, &active_id);
        Ok(())
    }

    pub fn enqueue_end(&self, track_id: i64) -> Result<(), CoreError> {
        let mut eng = self.engine.lock();
        eng.enqueue_end(track_id)?;
        let queues = eng.queues();
        let active_id = eng.active_queue().id.clone();
        drop(eng);
        let _ = self.db.lock().save_queues(&queues, &active_id);
        Ok(())
    }

    pub fn play(&self) {
        self.engine.lock().play();
    }

    pub fn pause(&self) {
        let mut eng = self.engine.lock();
        eng.pause();
        let cur_id = eng.current_track_id();
        let pos = eng.position_ms();
        let dur = eng.duration_ms();
        let queues = eng.queues();
        let active_id = eng.active_queue().id.clone();
        drop(eng);

        let db = self.db.lock();
        let _ = db.save_queues(&queues, &active_id);
        if let Some(tid) = cur_id {
            if dur >= 600_000 {
                let _ = db.save_resume_position(tid, pos);
            }
        }
    }

    pub fn stop(&self) {
        self.engine.lock().stop();
    }

    pub fn seek_ms(&self, target_ms: u64) -> Result<(), CoreError> {
        Ok(self.engine.lock().seek_ms(target_ms)?)
    }

    pub fn next_track(&self) -> Result<bool, CoreError> {
        let mut eng = self.engine.lock();
        let ok = eng.next_track()?;
        let cur_id = eng.current_track_id();
        drop(eng);
        if ok {
            if let Some(tid) = cur_id {
                let _ = self.db.lock().record_play(tid, now_epoch());
            }
        }
        Ok(ok)
    }

    pub fn prev_track(&self) -> Result<bool, CoreError> {
        Ok(self.engine.lock().prev_track()?)
    }

    pub fn pull_pcm_i16(&self, frame_count: u32) -> PcmChunk {
        let chunk = self.engine.lock().pull_pcm_i16(frame_count);
        if chunk.track_changed {
            if let Some(tid) = chunk.current_track_id {
                let _ = self.db.lock().record_play(tid, now_epoch());
            }
        }
        chunk
    }

    pub fn playback_status(&self) -> PlaybackStatus {
        self.engine.lock().status()
    }

    pub fn current_track_id(&self) -> Option<i64> {
        self.engine.lock().current_track_id()
    }

    pub fn position_ms(&self) -> u64 {
        self.engine.lock().position_ms()
    }

    pub fn duration_ms(&self) -> u64 {
        self.engine.lock().duration_ms()
    }

    pub fn set_repeat_mode(&self, mode: RepeatMode) {
        self.engine.lock().set_repeat_mode(mode);
        let _ = self
            .db
            .lock()
            .set_setting(SETTING_REPEAT_MODE, repeat_mode_to_str(mode));
    }

    pub fn repeat_mode(&self) -> RepeatMode {
        self.engine.lock().repeat_mode()
    }

    pub fn set_shuffle(&self, enabled: bool) {
        self.engine.lock().set_shuffle(enabled);
        let _ = self
            .db
            .lock()
            .set_setting(SETTING_SHUFFLE, if enabled { "true" } else { "false" });
    }

    pub fn shuffle(&self) -> bool {
        self.engine.lock().shuffle()
    }

    pub fn set_playback_speed(&self, speed: f32) {
        let clamped = {
            let mut eng = self.engine.lock();
            eng.set_playback_speed(speed);
            eng.playback_speed()
        };
        let _ = self
            .db
            .lock()
            .set_setting(SETTING_PLAYBACK_SPEED, &clamped.to_string());
    }

    pub fn playback_speed(&self) -> f32 {
        self.engine.lock().playback_speed()
    }

    pub fn set_crossfade_ms(&self, ms: u32) {
        let clamped = {
            let mut eng = self.engine.lock();
            eng.set_crossfade_ms(ms);
            eng.crossfade_ms()
        };
        let _ = self
            .db
            .lock()
            .set_setting(SETTING_CROSSFADE_MS, &clamped.to_string());
    }

    pub fn crossfade_ms(&self) -> u32 {
        self.engine.lock().crossfade_ms()
    }

    pub fn set_min_duration_ms(&self, ms: u64) {
        self.min_duration_ms.store(ms, Ordering::Relaxed);
        let _ = self
            .db
            .lock()
            .set_setting(SETTING_MIN_DURATION_MS, &ms.to_string());
    }

    pub fn min_duration_ms(&self) -> u64 {
        self.min_duration_ms.load(Ordering::Relaxed)
    }

    // --- A-B Loop Repeat ---
    pub fn set_ab_loop(&self, a_ms: Option<u64>, b_ms: Option<u64>) {
        self.engine.lock().set_ab_loop(a_ms, b_ms);
    }

    pub fn clear_ab_loop(&self) {
        self.engine.lock().clear_ab_loop();
    }

    pub fn ab_loop_state(&self) -> AbLoopState {
        self.engine.lock().ab_loop_state()
    }

    // --- Audio Balance, Preamp & Mono Downmix ---
    pub fn set_balance(&self, balance: f32) {
        let clamped = {
            let mut eng = self.engine.lock();
            eng.set_balance(balance);
            eng.balance()
        };
        let _ = self
            .db
            .lock()
            .set_setting(SETTING_BALANCE, &clamped.to_string());
    }

    pub fn balance(&self) -> f32 {
        self.engine.lock().balance()
    }

    pub fn set_preamp_db(&self, db: f32) {
        let clamped = {
            let mut eng = self.engine.lock();
            eng.set_preamp_db(db);
            eng.preamp_db()
        };
        let _ = self
            .db
            .lock()
            .set_setting(SETTING_PREAMP_DB, &clamped.to_string());
    }

    pub fn preamp_db(&self) -> f32 {
        self.engine.lock().preamp_db()
    }

    pub fn set_mono(&self, enabled: bool) {
        self.engine.lock().set_mono(enabled);
        let _ = self
            .db
            .lock()
            .set_setting(SETTING_MONO, if enabled { "true" } else { "false" });
    }

    pub fn mono(&self) -> bool {
        self.engine.lock().mono()
    }

    // --- EQ, AutoEQ & Per-Device Automatic Switching ---
    pub fn on_audio_device_changed(&self, device_key: String) -> DeviceEqProfile {
        let saved = self.db.lock().load_device_eq(&device_key).ok().flatten();
        let mut eng = self.engine.lock();
        eng.set_device_key(device_key.clone());

        if let Some(profile) = saved {
            eng.set_eq_enabled(profile.enabled);
            eng.set_eq_all_bands(&profile.bands_db);
            if let (Some(ref name), Some(ref raw)) = (&profile.autoeq_name, &profile.autoeq_raw_txt)
            {
                let _ = eng.import_autoeq_txt(name, raw);
            } else {
                eng.clear_autoeq();
            }
            profile
        } else {
            eng.set_eq_enabled(true);
            eng.apply_eq_preset("flat");
            eng.clear_autoeq();
            DeviceEqProfile {
                device_key,
                enabled: true,
                bands_db: vec![0.0; 10],
                autoeq_name: None,
                autoeq_raw_txt: None,
            }
        }
    }

    pub fn set_eq_enabled(&self, enabled: bool) {
        self.engine.lock().set_eq_enabled(enabled);
        self.persist_current_device_eq();
    }

    pub fn set_eq_band(&self, band: u32, gain_db: f32) {
        self.engine.lock().set_eq_band(band, gain_db);
        self.persist_current_device_eq();
    }

    pub fn apply_eq_preset(&self, name: String) {
        self.engine.lock().apply_eq_preset(&name);
        self.persist_current_device_eq();
    }

    pub fn eq_bands(&self) -> Vec<f32> {
        self.engine.lock().eq_bands()
    }

    pub fn eq_enabled(&self) -> bool {
        self.engine.lock().eq_enabled()
    }

    pub fn import_autoeq_txt(&self, name: String, content: String) -> Result<String, CoreError> {
        let mut eng = self.engine.lock();
        let label = eng.import_autoeq_txt(&name, &content)?;
        let device_key = eng.current_device_key().to_string();
        drop(eng);
        self.autoeq_raw_by_device
            .lock()
            .insert(device_key, (name, content));
        self.persist_current_device_eq();
        Ok(label)
    }

    pub fn clear_autoeq(&self) {
        let mut eng = self.engine.lock();
        eng.clear_autoeq();
        let device_key = eng.current_device_key().to_string();
        drop(eng);
        self.autoeq_raw_by_device.lock().remove(&device_key);
        self.persist_current_device_eq();
    }

    pub fn autoeq_name(&self) -> Option<String> {
        self.engine.lock().autoeq_name()
    }

    pub fn set_sleep_timer_minutes(&self, minutes: u32) {
        self.engine.lock().set_sleep_timer_minutes(minutes);
    }

    pub fn set_sleep_after_current_track(&self, enabled: bool) {
        self.engine.lock().set_sleep_after_current_track(enabled);
    }

    pub fn sleep_after_current_track(&self) -> bool {
        self.engine.lock().sleep_after_current_track()
    }

    pub fn sleep_timer_remaining_secs(&self) -> u64 {
        self.engine.lock().sleep_timer_remaining_secs()
    }

    pub fn spectrum_bars(&self) -> Vec<f32> {
        self.engine.lock().spectrum_bars()
    }

    // --- Lyrics & Online Metadata Cache ---
    pub fn save_downloaded_cover(
        &self,
        track_id: i64,
        image_bytes: Vec<u8>,
    ) -> Result<TrackInfo, CoreError> {
        if image_bytes.is_empty() {
            return Err(CoreError::Generic {
                reason: "Image bytes cannot be empty".to_string(),
            });
        }
        let db = self.db.lock();
        if db.get_track(track_id)?.is_none() {
            return Err(CoreError::Generic {
                reason: format!("Track {track_id} not found"),
            });
        }
        std::fs::create_dir_all(&self.cover_cache_dir).map_err(|e| e.to_string())?;
        let out_path = self
            .cover_cache_dir
            .join(format!("cover_dl_{track_id}.img"));
        std::fs::write(&out_path, &image_bytes).map_err(|e| e.to_string())?;
        let cover_path_str = out_path.to_string_lossy().to_string();
        db.update_track_cover_path(track_id, &cover_path_str)?;
        db.get_track(track_id)?.ok_or_else(|| CoreError::Generic {
            reason: format!("Track {track_id} not found after update"),
        })
    }

    pub fn save_downloaded_lyrics(
        &self,
        track_id: i64,
        lrc_content: String,
    ) -> Result<Vec<LyricLine>, CoreError> {
        if lrc_content.trim().is_empty() {
            return Err(CoreError::Generic {
                reason: "Lyrics content cannot be empty".to_string(),
            });
        }
        let db = self.db.lock();
        if db.get_track(track_id)?.is_none() {
            return Err(CoreError::Generic {
                reason: format!("Track {track_id} not found"),
            });
        }
        db.save_cached_lyrics(track_id, &lrc_content)?;
        Ok(parse_lrc_or_plain(&lrc_content))
    }

    pub fn has_lyrics(&self, track_id: i64) -> bool {
        let track_path = {
            let db = self.db.lock();
            if let Ok(Some(cached)) = db.get_cached_lyrics(track_id) {
                if !cached.trim().is_empty() {
                    return true;
                }
            }
            db.get_track(track_id).ok().flatten().map(|t| t.path)
        };
        match track_path {
            Some(path) => !load_lyrics_for_track(strip_cue_virtual_path(&path)).is_empty(),
            None => false,
        }
    }

    pub fn load_lyrics(&self, track_id: i64) -> Result<Vec<LyricLine>, CoreError> {
        let (cached, track) = {
            let db = self.db.lock();
            (db.get_cached_lyrics(track_id)?, db.get_track(track_id)?)
        };
        if let Some(raw) = cached {
            let parsed = parse_lrc_or_plain(&raw);
            if !parsed.is_empty() {
                return Ok(parsed);
            }
        }
        if let Some(t) = track {
            Ok(load_lyrics_for_track(strip_cue_virtual_path(&t.path)))
        } else {
            Ok(Vec::new())
        }
    }

    pub fn find_active_lyric_index(&self, lines: Vec<LyricLine>, position_ms: u64) -> Option<u32> {
        find_active_line(&lines, position_ms)
    }
}

impl RustTuneCore {
    fn persist_current_device_eq(&self) {
        let eng = self.engine.lock();
        let device_key = eng.current_device_key().to_string();
        let enabled = eng.eq_enabled();
        let bands_db = eng.eq_bands();
        drop(eng);

        let autoeq = self.autoeq_raw_by_device.lock().get(&device_key).cloned();
        let (autoeq_name, autoeq_raw_txt) = match autoeq {
            Some((n, r)) => (Some(n), Some(r)),
            None => (None, None),
        };

        let _ = self.db.lock().save_device_eq(&DeviceEqProfile {
            device_key,
            enabled,
            bands_db,
            autoeq_name,
            autoeq_raw_txt,
        });
    }
}

fn repeat_mode_to_str(mode: RepeatMode) -> &'static str {
    match mode {
        RepeatMode::Off => "off",
        RepeatMode::All => "all",
        RepeatMode::One => "one",
    }
}

fn parse_repeat_mode(s: &str) -> Option<RepeatMode> {
    match s.trim() {
        "off" => Some(RepeatMode::Off),
        "all" => Some(RepeatMode::All),
        "one" => Some(RepeatMode::One),
        _ => None,
    }
}

fn now_epoch() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::audio::dsp::{parse_autoeq_txt, DspProcessor};
    use crate::lyrics::parser::parse_lrc;
    use std::f32::consts::PI;
    use std::fs::{self, File};
    use std::io::Write;
    use tempfile::tempdir;

    fn write_test_wav(path: &Path, freq_hz: f32, duration_secs: f32) {
        let sample_rate = 44_100u32;
        let num_samples = (sample_rate as f32 * duration_secs) as u32;
        let data_bytes = num_samples * 4; // stereo 16-bit
        let mut f = File::create(path).unwrap();
        f.write_all(b"RIFF").unwrap();
        f.write_all(&(36 + data_bytes).to_le_bytes()).unwrap();
        f.write_all(b"WAVEfmt ").unwrap();
        f.write_all(&16u32.to_le_bytes()).unwrap();
        f.write_all(&1u16.to_le_bytes()).unwrap(); // PCM
        f.write_all(&2u16.to_le_bytes()).unwrap(); // Stereo
        f.write_all(&sample_rate.to_le_bytes()).unwrap();
        f.write_all(&(sample_rate * 4).to_le_bytes()).unwrap();
        f.write_all(&4u16.to_le_bytes()).unwrap();
        f.write_all(&16u16.to_le_bytes()).unwrap();
        f.write_all(b"data").unwrap();
        f.write_all(&data_bytes.to_le_bytes()).unwrap();

        for i in 0..num_samples {
            let t = i as f32 / sample_rate as f32;
            let s = ((2.0 * PI * freq_hz * t).sin() * 0.5 * 32767.0) as i16;
            f.write_all(&s.to_le_bytes()).unwrap();
            f.write_all(&s.to_le_bytes()).unwrap();
        }
    }

    #[test]
    fn test_bilingual_lrc_parsing_and_offset() {
        let lrc = r#"
[ti:Test Song]
[offset:500]
[00:01.00]Hello world
[00:01.00]你好世界
[00:05.50][00:10.00]Chorus line
"#;
        let lines = parse_lrc(lrc);
        assert_eq!(lines.len(), 3);
        assert_eq!(lines[0].time_ms, 1500);
        assert_eq!(lines[0].text, "Hello world");
        assert_eq!(lines[0].translation.as_deref(), Some("你好世界"));
        assert_eq!(lines[1].time_ms, 6000);
        assert_eq!(lines[2].time_ms, 10500);
        assert_eq!(find_active_line(&lines, 7000), Some(1));
        assert_eq!(find_active_line(&lines, 500), None);
    }

    #[test]
    fn test_eq_and_autoeq_parser() {
        let txt = r#"
Preamp: -4.5 dB
Filter 1: ON PK Fc 105 Hz Gain 3.4 dB Q 0.70
Filter 2: ON LSC Fc 80 Hz Gain 2.0 dB Q 0.71
Filter 3: OFF PK Fc 500 Hz Gain -2.0 dB Q 1.0
"#;
        let profile = parse_autoeq_txt("Sony WH-1000XM5", txt).unwrap();
        assert_eq!(profile.bands.len(), 2);
        assert!((profile.preamp_db - (-4.5)).abs() < 0.01);

        let mut dsp = DspProcessor::new(44_100);
        dsp.apply_preset("bass");
        dsp.set_autoeq_profile(Some(profile));
        let mut samples = vec![0.4_f32; 2048];
        dsp.process_in_place(&mut samples);
        assert!(samples.iter().all(|s| s.is_finite() && s.abs() <= 1.0));
    }

    #[test]
    fn test_full_engine_scan_playback_gapless_queues_m3u() {
        let dir = tempdir().unwrap();
        let music_dir = dir.path().join("Music");
        fs::create_dir_all(&music_dir).unwrap();
        let wav1 = music_dir.join("01_track_a.wav");
        let wav2 = music_dir.join("02_track_b.wav");
        write_test_wav(&wav1, 440.0, 1.0);
        write_test_wav(&wav2, 880.0, 1.0);

        let db_path = dir.path().join("rusttune.db");
        let cache_dir = dir.path().join("covers");
        let core = RustTuneCore::new(
            db_path.to_string_lossy().to_string(),
            cache_dir.to_string_lossy().to_string(),
        )
        .unwrap();

        let report = core
            .scan_music_folders(vec![music_dir.to_string_lossy().to_string()], 0)
            .unwrap();
        assert_eq!(report.imported_tracks, 2);

        let tracks = core.list_tracks().unwrap();
        assert_eq!(tracks.len(), 2);

        // Search
        let found = core.search_tracks("track_b".to_string()).unwrap();
        assert_eq!(found.len(), 1);

        // Play & pull PCM + FFT spectrum
        let ids: Vec<i64> = tracks.iter().map(|t| t.id).collect();
        core.play_tracks(ids.clone(), 0).unwrap();
        let chunk = core.pull_pcm_i16(2048);
        assert!(!chunk.pcm_bytes.is_empty());
        assert_eq!(chunk.status, PlaybackStatus::Playing);
        let bars = core.spectrum_bars();
        assert_eq!(bars.len(), 24);

        // Multiple queues
        let q2 = core.create_queue("通勤队列".to_string());
        core.switch_queue(q2.id.clone()).unwrap();
        assert_eq!(core.active_queue_id(), q2.id);

        // Per-device EQ persistence
        let eq = core.on_audio_device_changed("bt:AirPods".to_string());
        assert_eq!(eq.device_key, "bt:AirPods");
        core.set_eq_band(0, 5.5);
        let eq_reloaded = core.on_audio_device_changed("bt:AirPods".to_string());
        assert!((eq_reloaded.bands_db[0] - 5.5).abs() < 0.01);

        // M3U export & import
        let pid = core.create_playlist("最爱".to_string()).unwrap();
        core.add_track_to_playlist(pid, ids[0]).unwrap();
        let m3u_path = dir.path().join("backup.m3u8");
        let exported = core
            .export_playlist_m3u(pid, m3u_path.to_string_lossy().to_string())
            .unwrap();
        assert_eq!(exported, 1);
        let imported = core
            .import_playlist_m3u(
                m3u_path.to_string_lossy().to_string(),
                "恢复歌单".to_string(),
            )
            .unwrap();
        assert_eq!(imported, 1);

        // Ghost file cleanup when a track is deleted from disk
        fs::remove_file(&wav2).unwrap();
        let _ = core
            .scan_music_folders(vec![music_dir.to_string_lossy().to_string()], 0)
            .unwrap();
        assert_eq!(core.list_tracks().unwrap().len(), 1);
    }

    #[test]
    fn test_malformed_and_utf8_lrc_never_panics() {
        let nasty =
            "[00:12.]Empty frac\n[00:15.中文]Non-ASCII frac\n[00:20.123456]Long frac\n[broken\n";
        let lines = parse_lrc(nasty);
        assert_eq!(lines.len(), 2);
        assert_eq!(lines[0].time_ms, 12_000);
        assert_eq!(lines[1].time_ms, 20_123);
    }

    #[test]
    fn test_wsola_timestretch_speeds_produce_clean_finite_audio() {
        use crate::audio::timestretch::TimeStretcher;
        let mut ts = TimeStretcher::new(48_000);
        let input: Vec<f32> = (0..16_384)
            .flat_map(|i| {
                let s = (2.0 * PI * 440.0 * (i as f32) / 48_000.0).sin() * 0.5;
                [s, s]
            })
            .collect();

        for speed in [0.5_f32, 1.25_f32, 2.0_f32] {
            ts.reset();
            ts.set_speed(speed);
            let mut out = Vec::new();
            ts.process(&input, &mut out);
            assert!(!out.is_empty(), "WSOLA produced empty output at {speed}x");
            assert!(
                out.iter().all(|s| s.is_finite() && s.abs() <= 1.2),
                "WSOLA produced invalid sample at {speed}x"
            );
        }
    }

    #[test]
    fn test_smart_filename_title_artist_split() {
        let dir = tempdir().unwrap();
        let music_dir = dir.path().join("Music");
        fs::create_dir_all(&music_dir).unwrap();
        let wav = music_dir.join("Dehors-曾舜晞.wav");
        write_test_wav(&wav, 440.0, 1.0);

        let db_path = dir.path().join("split.db");
        let cache_dir = dir.path().join("covers");
        let core = RustTuneCore::new(
            db_path.to_string_lossy().to_string(),
            cache_dir.to_string_lossy().to_string(),
        )
        .unwrap();
        core.scan_music_folders(vec![music_dir.to_string_lossy().to_string()], 0)
            .unwrap();
        let tracks = core.list_tracks().unwrap();
        assert_eq!(tracks.len(), 1);
        assert_eq!(tracks[0].title, "Dehors");
        assert_eq!(tracks[0].artist, "曾舜晞");
    }

    #[test]
    fn test_lrc_encoding_autodetect_gbk_utf8_bom_and_utf16() {
        use crate::lyrics::parser::decode_lrc_bytes;
        use encoding_rs::GB18030;

        let sample = "[00:01.00]夜空中最亮的星\n[00:05.50]能否听清\n";

        // 1. UTF-8 with BOM
        let mut utf8_bom = vec![0xEF, 0xBB, 0xBF];
        utf8_bom.extend_from_slice(sample.as_bytes());
        let parsed = parse_lrc(&decode_lrc_bytes(&utf8_bom));
        assert_eq!(parsed.len(), 2);
        assert_eq!(parsed[0].text, "夜空中最亮的星");
        assert_eq!(parsed[1].text, "能否听清");

        // 2. GBK / GB18030 (NetEase / QQ / KuGou Chinese LRC)
        let (gbk_bytes, _, had_errors) = GB18030.encode(sample);
        assert!(!had_errors);
        let parsed = parse_lrc(&decode_lrc_bytes(&gbk_bytes));
        assert_eq!(parsed.len(), 2);
        assert_eq!(parsed[0].text, "夜空中最亮的星");
        assert_eq!(parsed[1].text, "能否听清");

        // 3. UTF-16 LE with BOM and without BOM
        let mut utf16_le_nobom = Vec::new();
        for unit in sample.encode_utf16() {
            utf16_le_nobom.extend_from_slice(&unit.to_le_bytes());
        }
        let mut utf16_le_bom = vec![0xFF, 0xFE];
        utf16_le_bom.extend_from_slice(&utf16_le_nobom);
        assert_eq!(
            parse_lrc(&decode_lrc_bytes(&utf16_le_bom))[0].text,
            "夜空中最亮的星"
        );
        assert_eq!(
            parse_lrc(&decode_lrc_bytes(&utf16_le_nobom))[0].text,
            "夜空中最亮的星"
        );

        // 4. UTF-16 BE with BOM and without BOM
        let mut utf16_be_nobom = Vec::new();
        for unit in sample.encode_utf16() {
            utf16_be_nobom.extend_from_slice(&unit.to_be_bytes());
        }
        let mut utf16_be_bom = vec![0xFE, 0xFF];
        utf16_be_bom.extend_from_slice(&utf16_be_nobom);
        assert_eq!(
            parse_lrc(&decode_lrc_bytes(&utf16_be_bom))[1].text,
            "能否听清"
        );
        assert_eq!(
            parse_lrc(&decode_lrc_bytes(&utf16_be_nobom))[1].text,
            "能否听清"
        );

        // 5. End-to-end file load with companion GBK .lrc
        let dir = tempdir().unwrap();
        let wav_path = dir.path().join("star.wav");
        let lrc_path = dir.path().join("star.lrc");
        write_test_wav(&wav_path, 440.0, 0.5);
        fs::write(&lrc_path, &gbk_bytes).unwrap();
        let loaded = load_lyrics_for_track(&wav_path);
        assert_eq!(loaded.len(), 2);
        assert_eq!(loaded[0].text, "夜空中最亮的星");
    }

    #[test]
    fn test_enqueue_next_and_enqueue_end() {
        let dir = tempdir().unwrap();
        let music_dir = dir.path().join("Music");
        fs::create_dir_all(&music_dir).unwrap();
        let wav1 = music_dir.join("01_a.wav");
        let wav2 = music_dir.join("02_b.wav");
        let wav3 = music_dir.join("03_c.wav");
        let wav4 = music_dir.join("04_d.wav");
        write_test_wav(&wav1, 440.0, 0.5);
        write_test_wav(&wav2, 550.0, 0.5);
        write_test_wav(&wav3, 660.0, 0.5);
        write_test_wav(&wav4, 770.0, 0.5);

        let db_path = dir.path().join("queue.db");
        let cache_dir = dir.path().join("covers");
        let core = RustTuneCore::new(
            db_path.to_string_lossy().to_string(),
            cache_dir.to_string_lossy().to_string(),
        )
        .unwrap();
        core.scan_music_folders(vec![music_dir.to_string_lossy().to_string()], 0)
            .unwrap();
        let mut tracks = core.list_tracks().unwrap();
        tracks.sort_by(|a, b| a.path.cmp(&b.path));
        let [t1, t2, t3, t4] = [tracks[0].id, tracks[1].id, tracks[2].id, tracks[3].id];

        // Enqueue into an empty queue
        core.enqueue_end(t1).unwrap();
        assert_eq!(core.current_track_id(), Some(t1));
        assert_eq!(core.list_queues()[0].track_ids, vec![t1]);

        // Play [t1, t2] starting at t1, then enqueue_next(t3) and enqueue_end(t4)
        core.play_tracks(vec![t1, t2], 0).unwrap();
        core.enqueue_next(t3).unwrap();
        core.enqueue_end(t4).unwrap();

        let q = core.list_queues();
        assert_eq!(q[0].track_ids, vec![t1, t3, t2, t4]);
        assert_eq!(q[0].current_index, 0);

        // Next track should immediately be t3
        assert!(core.next_track().unwrap());
        assert_eq!(core.current_track_id(), Some(t3));

        // Shuffle mode: enqueue_next still plays immediately next
        core.set_shuffle(true);
        core.enqueue_next(t4).unwrap();
        assert!(core.next_track().unwrap());
        assert_eq!(core.current_track_id(), Some(t4));

        // Unknown track ID returns an error
        assert!(core.enqueue_next(999_999).is_err());
        assert!(core.enqueue_end(999_999).is_err());
    }

    #[test]
    fn test_persisted_playback_settings_reload() {
        let dir = tempdir().unwrap();
        let db_path = dir.path().join("prefs.db");
        let cache_dir = dir.path().join("covers");

        {
            let core = RustTuneCore::new(
                db_path.to_string_lossy().to_string(),
                cache_dir.to_string_lossy().to_string(),
            )
            .unwrap();
            assert_eq!(core.repeat_mode(), RepeatMode::All);
            assert!(!core.shuffle());
            assert!((core.playback_speed() - 1.0).abs() < 0.01);
            assert_eq!(core.crossfade_ms(), 0);
            assert_eq!(core.min_duration_ms(), DEFAULT_MIN_DURATION_MS);

            core.set_repeat_mode(RepeatMode::One);
            core.set_shuffle(true);
            core.set_playback_speed(1.5);
            core.set_crossfade_ms(2500);
            core.set_min_duration_ms(45_000);
        }

        // Reopen from the same SQLite DB and verify every preference was restored
        let reloaded = RustTuneCore::new(
            db_path.to_string_lossy().to_string(),
            cache_dir.to_string_lossy().to_string(),
        )
        .unwrap();
        assert_eq!(reloaded.repeat_mode(), RepeatMode::One);
        assert!(reloaded.shuffle());
        assert!((reloaded.playback_speed() - 1.5).abs() < 0.01);
        assert_eq!(reloaded.crossfade_ms(), 2500);
        assert_eq!(reloaded.min_duration_ms(), 45_000);
    }

    #[test]
    fn test_cold_start_queue_resume_and_shuffle_prev_and_playlist_queue_delete() {
        let dir = tempdir().unwrap();
        let music_dir = dir.path().join("Album");
        fs::create_dir_all(&music_dir).unwrap();
        let wav1 = music_dir.join("01_one.wav");
        let wav2 = music_dir.join("02_two.wav");
        let wav3 = music_dir.join("03_three.wav");
        write_test_wav(&wav1, 440.0, 0.5);
        write_test_wav(&wav2, 550.0, 0.5);
        write_test_wav(&wav3, 660.0, 0.5);
        // Folder cover art fallback
        fs::write(music_dir.join("Cover.JPG"), b"\xFF\xD8\xFF\xE0FAKEJPEG").unwrap();

        let db_path = dir.path().join("resume.db");
        let cache_dir = dir.path().join("covers");
        let ids: Vec<i64>;
        {
            let core = RustTuneCore::new(
                db_path.to_string_lossy().to_string(),
                cache_dir.to_string_lossy().to_string(),
            )
            .unwrap();
            core.scan_music_folders(vec![music_dir.to_string_lossy().to_string()], 0)
                .unwrap();
            let tracks = core.list_tracks().unwrap();
            assert_eq!(tracks.len(), 3);
            assert!(
                tracks.iter().all(|t| t.cover_path.is_some()),
                "Folder cover.jpg fallback should populate cover_path"
            );

            ids = tracks.iter().map(|t| t.id).collect();
            core.play_tracks(ids.clone(), 0).unwrap();
            let _ = core.pull_pcm_i16(1024);
            core.pause();

            // Playlist add & remove
            let pid = core.create_playlist("临时歌单".to_string()).unwrap();
            core.add_track_to_playlist(pid, ids[0]).unwrap();
            core.add_track_to_playlist(pid, ids[1]).unwrap();
            assert_eq!(core.list_playlist_tracks(pid).unwrap().len(), 2);
            core.remove_track_from_playlist(pid, ids[0]).unwrap();
            let remaining = core.list_playlist_tracks(pid).unwrap();
            assert_eq!(remaining.len(), 1);
            assert_eq!(remaining[0].id, ids[1]);

            // Queue delete (cannot delete "default", can delete custom queue)
            assert!(core.delete_queue("default".to_string()).is_err());
            let q2 = core.create_queue("驾驶队列".to_string());
            core.switch_queue(q2.id.clone()).unwrap();
            core.delete_queue(q2.id).unwrap();
            assert_eq!(core.active_queue_id(), "default");
        }

        // Cold-start reopen: pressing play() without play_tracks() must lazily open decoder
        let reopened = RustTuneCore::new(
            db_path.to_string_lossy().to_string(),
            cache_dir.to_string_lossy().to_string(),
        )
        .unwrap();
        assert_eq!(reopened.current_track_id(), Some(ids[0]));
        reopened.play();
        let chunk = reopened.pull_pcm_i16(1024);
        assert_eq!(chunk.status, PlaybackStatus::Playing);
        assert!(
            !chunk.pcm_bytes.is_empty(),
            "Cold-start play() should immediately produce PCM audio"
        );

        // Shuffle-aware prev_track() returns to the exact previous track in shuffle_order
        reopened.set_shuffle(true);
        let first = reopened.current_track_id().unwrap();
        assert!(reopened.next_track().unwrap());
        let second = reopened.current_track_id().unwrap();
        assert_ne!(first, second);
        assert!(reopened.prev_track().unwrap());
        assert_eq!(reopened.current_track_id(), Some(first));
    }

    #[test]
    fn test_cue_sheet_parsing_utf8_and_gbk_and_playback() {
        use crate::library::cue::parse_cue_bytes;
        use encoding_rs::GB18030;

        let cue_text = r#"REM GENRE Pop
PERFORMER "周杰伦"
TITLE "范特西"
FILE "fantasy.wav" WAVE
  TRACK 01 AUDIO
    TITLE "爱在西元前"
    PERFORMER "周杰伦"
    INDEX 01 00:00:00
  TRACK 02 AUDIO
    TITLE "爸我回来了"
    INDEX 01 00:01:00
"#;
        // UTF-8 CUE parsing
        let sheet_utf8 = parse_cue_bytes(cue_text.as_bytes()).unwrap();
        assert_eq!(sheet_utf8.album_title.as_deref(), Some("范特西"));
        assert_eq!(sheet_utf8.album_performer.as_deref(), Some("周杰伦"));
        assert_eq!(sheet_utf8.audio_file, "fantasy.wav");
        assert_eq!(sheet_utf8.tracks.len(), 2);
        assert_eq!(sheet_utf8.tracks[0].start_ms, 0);
        assert_eq!(sheet_utf8.tracks[0].end_ms, 1_000);
        assert_eq!(sheet_utf8.tracks[1].start_ms, 1_000);
        assert_eq!(sheet_utf8.tracks[1].end_ms, 0);

        // GBK / GB18030 CUE parsing
        let (gbk_bytes, _, had_err) = GB18030.encode(cue_text);
        assert!(!had_err);
        let sheet_gbk = parse_cue_bytes(&gbk_bytes).unwrap();
        assert_eq!(sheet_gbk, sheet_utf8);

        // End-to-end scan + playback of CUE sub-tracks
        let dir = tempdir().unwrap();
        let album_dir = dir.path().join("Fantasy");
        fs::create_dir_all(&album_dir).unwrap();
        write_test_wav(&album_dir.join("fantasy.wav"), 440.0, 2.5);
        fs::write(album_dir.join("fantasy.cue"), &gbk_bytes).unwrap();

        let db_path = dir.path().join("cue.db");
        let cache_dir = dir.path().join("covers");
        let core = RustTuneCore::new(
            db_path.to_string_lossy().to_string(),
            cache_dir.to_string_lossy().to_string(),
        )
        .unwrap();
        let report = core
            .scan_music_folders(vec![album_dir.to_string_lossy().to_string()], 0)
            .unwrap();
        assert_eq!(report.imported_tracks, 2);

        let mut tracks = core.list_tracks().unwrap();
        tracks.sort_by_key(|t| t.track_number);
        assert_eq!(tracks.len(), 2);
        assert_eq!(tracks[0].title, "爱在西元前");
        assert_eq!(tracks[0].start_ms, 0);
        assert_eq!(tracks[0].end_ms, 1_000);
        assert!(tracks[0].path.ends_with("#cue01"));
        assert_eq!(tracks[1].title, "爸我回来了");
        assert_eq!(tracks[1].start_ms, 1_000);
        assert!(tracks[1].end_ms >= 2_400);
        assert!(tracks[1].path.ends_with("#cue02"));

        // Play sub-track 1 and pull until it crosses 1000ms and transitions to sub-track 2
        let ids: Vec<i64> = tracks.iter().map(|t| t.id).collect();
        core.play_tracks(ids.clone(), 0).unwrap();
        assert_eq!(core.current_track_id(), Some(ids[0]));
        assert_eq!(core.duration_ms(), 1_000);

        let mut transitioned = false;
        for _ in 0..30 {
            let chunk = core.pull_pcm_i16(4096);
            if chunk.track_changed && chunk.current_track_id == Some(ids[1]) {
                transitioned = true;
                break;
            }
        }
        assert!(
            transitioned,
            "CUE sub-track 1 should seamlessly transition to sub-track 2 at end_ms"
        );
    }

    #[test]
    fn test_ab_loop_wraparound_and_clear_on_track_switch() {
        let dir = tempdir().unwrap();
        let music_dir = dir.path().join("Music");
        fs::create_dir_all(&music_dir).unwrap();
        write_test_wav(&music_dir.join("01_loop.wav"), 440.0, 3.0);
        write_test_wav(&music_dir.join("02_next.wav"), 660.0, 2.0);

        let db_path = dir.path().join("ab.db");
        let cache_dir = dir.path().join("covers");
        let core = RustTuneCore::new(
            db_path.to_string_lossy().to_string(),
            cache_dir.to_string_lossy().to_string(),
        )
        .unwrap();
        core.scan_music_folders(vec![music_dir.to_string_lossy().to_string()], 0)
            .unwrap();
        let mut tracks = core.list_tracks().unwrap();
        tracks.sort_by(|a, b| a.path.cmp(&b.path));
        let ids: Vec<i64> = tracks.iter().map(|t| t.id).collect();

        core.play_tracks(ids.clone(), 0).unwrap();
        core.set_ab_loop(Some(200), Some(800));
        assert_eq!(
            core.ab_loop_state(),
            AbLoopState {
                a_ms: Some(200),
                b_ms: Some(800),
            }
        );

        let mut wrapped = false;
        let mut prev_pos = 0u64;
        for _ in 0..30 {
            let chunk = core.pull_pcm_i16(4096);
            if prev_pos >= 600 && chunk.position_ms < prev_pos && chunk.position_ms < 500 {
                wrapped = true;
                break;
            }
            prev_pos = chunk.position_ms;
        }
        assert!(
            wrapped,
            "A-B loop should seek back to Point A when reaching Point B"
        );

        // Switching track automatically clears A-B loop
        assert!(core.next_track().unwrap());
        assert_eq!(
            core.ab_loop_state(),
            AbLoopState {
                a_ms: None,
                b_ms: None,
            }
        );
    }

    #[test]
    fn test_dsp_balance_preamp_mono_and_settings_persistence() {
        // 1. Unit DSP verification: stereo -> mono downmix
        let mut dsp = DspProcessor::new(48_000);
        dsp.set_mono(true);
        let mut buf = [0.8_f32, 0.2_f32, -0.6_f32, 0.4_f32];
        dsp.process_in_place(&mut buf);
        assert!((buf[0] - 0.5).abs() < 1e-4);
        assert!((buf[1] - 0.5).abs() < 1e-4);
        assert!((buf[2] - (-0.1)).abs() < 1e-4);
        assert!((buf[3] - (-0.1)).abs() < 1e-4);

        // 2. Unit DSP verification: hard-left (-1.0) and hard-right (+1.0) balance
        let mut dsp_left = DspProcessor::new(48_000);
        dsp_left.set_balance(-1.0);
        let mut buf_l = [0.5_f32, 0.5_f32];
        dsp_left.process_in_place(&mut buf_l);
        assert!((buf_l[0] - 0.5).abs() < 1e-4);
        assert!(buf_l[1].abs() < 1e-5);

        let mut dsp_right = DspProcessor::new(48_000);
        dsp_right.set_balance(1.0);
        let mut buf_r = [0.5_f32, 0.5_f32];
        dsp_right.process_in_place(&mut buf_r);
        assert!(buf_r[0].abs() < 1e-5);
        assert!((buf_r[1] - 0.5).abs() < 1e-4);

        // 3. Unit DSP verification: +6 dB preamp doubles amplitude (~2x, clamped safely)
        let mut dsp_pre = DspProcessor::new(48_000);
        dsp_pre.set_preamp_db(6.0);
        let mut buf_p = [0.25_f32, 0.25_f32];
        dsp_pre.process_in_place(&mut buf_p);
        assert!(buf_p[0] > 0.49 && buf_p[0] < 0.51);

        // 4. Persistence across RustTuneCore restart
        let dir = tempdir().unwrap();
        let db_path = dir.path().join("dsp_prefs.db");
        let cache_dir = dir.path().join("covers");
        {
            let core = RustTuneCore::new(
                db_path.to_string_lossy().to_string(),
                cache_dir.to_string_lossy().to_string(),
            )
            .unwrap();
            core.set_balance(-0.35);
            core.set_preamp_db(4.5);
            core.set_mono(true);
        }
        let reloaded = RustTuneCore::new(
            db_path.to_string_lossy().to_string(),
            cache_dir.to_string_lossy().to_string(),
        )
        .unwrap();
        assert!((reloaded.balance() - (-0.35)).abs() < 1e-4);
        assert!((reloaded.preamp_db() - 4.5).abs() < 1e-4);
        assert!(reloaded.mono());
    }

    #[test]
    fn test_downloaded_cover_and_lyrics_cache_and_fallback_order() {
        let dir = tempdir().unwrap();
        let music_dir = dir.path().join("Music");
        fs::create_dir_all(&music_dir).unwrap();
        let wav_path = music_dir.join("song.wav");
        let local_lrc_path = music_dir.join("song.lrc");
        write_test_wav(&wav_path, 440.0, 1.0);

        let db_path = dir.path().join("online_cache.db");
        let cache_dir = dir.path().join("covers");
        let core = RustTuneCore::new(
            db_path.to_string_lossy().to_string(),
            cache_dir.to_string_lossy().to_string(),
        )
        .unwrap();
        core.scan_music_folders(vec![music_dir.to_string_lossy().to_string()], 0)
            .unwrap();
        let track = core.list_tracks().unwrap().into_iter().next().unwrap();

        // Initially no cover and no lyrics
        assert!(track.cover_path.is_none());
        assert!(!core.has_lyrics(track.id));
        assert!(core.load_lyrics(track.id).unwrap().is_empty());

        // 1. Save downloaded cover
        let fake_jpg = b"\xFF\xD8\xFF\xE0ONLINECOVER".to_vec();
        let updated = core
            .save_downloaded_cover(track.id, fake_jpg.clone())
            .unwrap();
        let cover_path = updated.cover_path.as_deref().unwrap();
        assert!(cover_path.ends_with(&format!("cover_dl_{}.img", track.id)));
        assert_eq!(fs::read(cover_path).unwrap(), fake_jpg);

        // 2. Companion local .lrc works as fallback before cached_lyrics exists
        fs::write(&local_lrc_path, "[00:01.00]Local lyric line\n").unwrap();
        assert!(core.has_lyrics(track.id));
        let local_lines = core.load_lyrics(track.id).unwrap();
        assert_eq!(local_lines.len(), 1);
        assert_eq!(local_lines[0].text, "Local lyric line");

        // 3. Save downloaded bilingual lyrics -> takes precedence over local .lrc
        let bilingual = "[00:02.00]Hello\n[00:02.00]你好\n[00:06.50]World\n[00:06.50]世界\n";
        let saved_lines = core
            .save_downloaded_lyrics(track.id, bilingual.to_string())
            .unwrap();
        assert_eq!(saved_lines.len(), 2);
        assert_eq!(saved_lines[0].text, "Hello");
        assert_eq!(saved_lines[0].translation.as_deref(), Some("你好"));
        assert_eq!(saved_lines[1].text, "World");
        assert_eq!(saved_lines[1].translation.as_deref(), Some("世界"));

        // 4. Persists across restart and overrides local .lrc
        let reloaded = RustTuneCore::new(
            db_path.to_string_lossy().to_string(),
            cache_dir.to_string_lossy().to_string(),
        )
        .unwrap();
        assert!(reloaded.has_lyrics(track.id));
        let loaded = reloaded.load_lyrics(track.id).unwrap();
        assert_eq!(loaded.len(), 2);
        assert_eq!(loaded[0].text, "Hello");
        assert_eq!(loaded[0].translation.as_deref(), Some("你好"));
    }
}
