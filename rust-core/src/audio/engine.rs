use crate::audio::decoder::OUTPUT_SAMPLE_RATE;
use crate::audio::dsp::{parse_autoeq_txt, DspProcessor};
use crate::audio::gapless::GaplessCrossfadeMixer;
use crate::audio::spectrum::SpectrumAnalyzer;
use crate::audio::timestretch::TimeStretcher;
use std::path::PathBuf;
use std::time::{Duration, Instant};

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum RepeatMode {
    Off,
    All,
    One,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum PlaybackStatus {
    Stopped,
    Playing,
    Paused,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct QueueState {
    pub id: String,
    pub name: String,
    pub track_ids: Vec<i64>,
    pub current_index: u32,
    pub position_ms: u64,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct PcmChunk {
    /// Interleaved 16-bit signed PCM stereo bytes (little-endian) ready for Android AudioTrack.
    pub pcm_bytes: Vec<u8>,
    pub position_ms: u64,
    pub duration_ms: u64,
    pub track_changed: bool,
    pub current_track_id: Option<i64>,
    pub status: PlaybackStatus,
    pub sleep_timer_triggered: bool,
    pub sleep_timer_remaining_secs: u64,
    pub spectrum_bars: Vec<f32>,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, uniffi::Record)]
pub struct AbLoopState {
    pub a_ms: Option<u64>,
    pub b_ms: Option<u64>,
}

pub struct TrackPathEntry {
    pub id: i64,
    pub path: PathBuf,
    pub replay_gain_db: f32,
    pub start_ms: u64,
    pub end_ms: u64,
}

/// Core playback state machine supporting Multiple Queues, Gapless/Crossfade, Speed, 10-band/AutoEQ, FFT Spectrum, and Sleep Timer.
pub struct PlaybackEngine {
    queues: Vec<QueueState>,
    active_queue_idx: usize,
    track_lookup: std::collections::HashMap<i64, TrackPathEntry>,
    status: PlaybackStatus,
    repeat_mode: RepeatMode,
    shuffle: bool,
    shuffle_order: Vec<usize>,
    mixer: GaplessCrossfadeMixer,
    dsp: DspProcessor,
    stretcher: TimeStretcher,
    spectrum: SpectrumAnalyzer,
    sleep_deadline: Option<Instant>,
    sleep_after_current_track: bool,
    current_device_key: String,
    current_start_ms: u64,
    current_end_ms: u64,
    ab_loop: AbLoopState,
    scratch_f32: Vec<f32>,
    stretched_f32: Vec<f32>,
}

impl Default for PlaybackEngine {
    fn default() -> Self {
        Self::new()
    }
}

impl PlaybackEngine {
    pub fn new() -> Self {
        Self {
            queues: vec![QueueState {
                id: "default".to_string(),
                name: "默认队列".to_string(),
                track_ids: Vec::new(),
                current_index: 0,
                position_ms: 0,
            }],
            active_queue_idx: 0,
            track_lookup: std::collections::HashMap::new(),
            status: PlaybackStatus::Stopped,
            repeat_mode: RepeatMode::All,
            shuffle: false,
            shuffle_order: Vec::new(),
            mixer: GaplessCrossfadeMixer::new(),
            dsp: DspProcessor::new(OUTPUT_SAMPLE_RATE),
            stretcher: TimeStretcher::new(OUTPUT_SAMPLE_RATE),
            spectrum: SpectrumAnalyzer::new(),
            sleep_deadline: None,
            sleep_after_current_track: false,
            current_device_key: "speaker".to_string(),
            current_start_ms: 0,
            current_end_ms: 0,
            ab_loop: AbLoopState::default(),
            scratch_f32: Vec::with_capacity(8192),
            stretched_f32: Vec::with_capacity(8192),
        }
    }

    pub fn register_track_paths(&mut self, entries: Vec<TrackPathEntry>) {
        for e in entries {
            self.track_lookup.insert(e.id, e);
        }
    }

    pub fn load_persisted_queues(&mut self, queues: Vec<QueueState>, active_id: Option<&str>) {
        if !queues.is_empty() {
            self.queues = queues;
            self.active_queue_idx = active_id
                .and_then(|id| self.queues.iter().position(|q| q.id == id))
                .unwrap_or(0);
            self.rebuild_shuffle_order();
        }
    }

    pub fn queues(&self) -> Vec<QueueState> {
        self.queues.clone()
    }

    pub fn active_queue(&self) -> &QueueState {
        &self.queues[self.active_queue_idx]
    }

    pub fn create_queue(&mut self, id: String, name: String) -> QueueState {
        let q = QueueState {
            id,
            name,
            track_ids: Vec::new(),
            current_index: 0,
            position_ms: 0,
        };
        self.queues.push(q.clone());
        q
    }

    pub fn delete_queue(&mut self, queue_id: &str) -> Result<(), String> {
        if queue_id == "default" {
            return Err("Cannot delete the default queue".to_string());
        }
        let idx = self
            .queues
            .iter()
            .position(|q| q.id == queue_id)
            .ok_or_else(|| format!("Queue '{queue_id}' not found"))?;
        self.queues.remove(idx);

        if idx < self.active_queue_idx {
            self.active_queue_idx -= 1;
        } else if idx == self.active_queue_idx {
            self.active_queue_idx = self
                .queues
                .iter()
                .position(|q| q.id == "default")
                .unwrap_or(0);
            self.rebuild_shuffle_order();
            let q = &self.queues[self.active_queue_idx];
            if !q.track_ids.is_empty() {
                let target_idx = (q.current_index as usize).min(q.track_ids.len() - 1);
                let resume_ms = q.position_ms;
                let _ = self.open_track_at(target_idx, resume_ms);
            } else {
                self.mixer.clear();
                self.status = PlaybackStatus::Stopped;
            }
        }
        Ok(())
    }

    pub fn switch_queue(&mut self, queue_id: &str) -> Result<(), String> {
        let idx = self
            .queues
            .iter()
            .position(|q| q.id == queue_id)
            .ok_or_else(|| format!("Queue '{}' not found", queue_id))?;
        if idx == self.active_queue_idx {
            return Ok(());
        }
        // Save current track-relative position of leaving queue
        let pos = self.position_ms();
        self.queues[self.active_queue_idx].position_ms = pos;

        self.active_queue_idx = idx;
        let target_idx = self.queues[idx].current_index as usize;
        let resume_ms = self.queues[idx].position_ms;
        if !self.queues[idx].track_ids.is_empty() {
            self.open_track_at(target_idx, resume_ms)?;
        } else {
            self.mixer.clear();
            self.status = PlaybackStatus::Stopped;
        }
        Ok(())
    }

    pub fn set_queue_tracks(
        &mut self,
        track_ids: Vec<i64>,
        start_index: u32,
        start_ms: u64,
    ) -> Result<(), String> {
        let q = &mut self.queues[self.active_queue_idx];
        q.track_ids = track_ids;
        q.current_index = start_index.min(q.track_ids.len().saturating_sub(1) as u32);
        q.position_ms = start_ms;

        if q.track_ids.is_empty() {
            self.mixer.clear();
            self.status = PlaybackStatus::Stopped;
            return Ok(());
        }

        let idx = q.current_index as usize;
        self.rebuild_shuffle_order();
        self.open_track_at(idx, start_ms)?;
        self.status = PlaybackStatus::Playing;
        Ok(())
    }

    pub fn move_queue_item(&mut self, from_index: u32, to_index: u32) {
        let q = &mut self.queues[self.active_queue_idx];
        let len = q.track_ids.len();
        let from = from_index as usize;
        let to = to_index as usize;
        if from >= len || to >= len || from == to {
            return;
        }
        let item = q.track_ids.remove(from);
        q.track_ids.insert(to, item);

        let cur = q.current_index as usize;
        if cur == from {
            q.current_index = to as u32;
        } else if from < cur && cur <= to {
            q.current_index = (cur - 1) as u32;
        } else if to <= cur && cur < from {
            q.current_index = (cur + 1) as u32;
        }
        self.preload_next_track();
    }

    pub fn remove_queue_item(&mut self, index: u32) {
        let q = &mut self.queues[self.active_queue_idx];
        let idx = index as usize;
        if idx >= q.track_ids.len() {
            return;
        }
        q.track_ids.remove(idx);
        if q.track_ids.is_empty() {
            q.current_index = 0;
            self.mixer.clear();
            self.status = PlaybackStatus::Stopped;
            return;
        }
        if idx < q.current_index as usize {
            q.current_index -= 1;
        } else if idx == q.current_index as usize {
            let next_idx = idx.min(q.track_ids.len() - 1);
            q.current_index = next_idx as u32;
            let _ = self.open_track_at(next_idx, 0);
        }
        self.preload_next_track();
    }

    /// Inserts `track_id` immediately after the currently playing track ("插播下一首").
    /// If the active queue is empty, appends and opens it as the current track.
    pub fn enqueue_next(&mut self, track_id: i64) -> Result<(), String> {
        if !self.track_lookup.contains_key(&track_id) {
            return Err(format!("Track id {track_id} not found in engine"));
        }

        let q = &mut self.queues[self.active_queue_idx];
        if q.track_ids.is_empty() {
            q.track_ids.push(track_id);
            q.current_index = 0;
            q.position_ms = 0;
            self.rebuild_shuffle_order();
            self.open_track_at(0, 0)?;
            return Ok(());
        }

        let old_len = q.track_ids.len();
        let cur = q.current_index as usize;
        let insert_idx = (cur + 1).min(old_len);
        q.track_ids.insert(insert_idx, track_id);

        if self.shuffle && self.shuffle_order.len() == old_len {
            for idx in &mut self.shuffle_order {
                if *idx >= insert_idx {
                    *idx += 1;
                }
            }
            if let Some(pos) = self.shuffle_order.iter().position(|&x| x == cur) {
                self.shuffle_order.insert(pos + 1, insert_idx);
            } else {
                self.shuffle_order.push(insert_idx);
            }
        } else {
            self.rebuild_shuffle_order();
        }

        self.preload_next_track();
        Ok(())
    }

    /// Appends `track_id` to the end of the active queue ("加入播放队列末尾").
    /// If the active queue is empty, appends and opens it as the current track.
    pub fn enqueue_end(&mut self, track_id: i64) -> Result<(), String> {
        if !self.track_lookup.contains_key(&track_id) {
            return Err(format!("Track id {track_id} not found in engine"));
        }

        let q = &mut self.queues[self.active_queue_idx];
        if q.track_ids.is_empty() {
            q.track_ids.push(track_id);
            q.current_index = 0;
            q.position_ms = 0;
            self.rebuild_shuffle_order();
            self.open_track_at(0, 0)?;
            return Ok(());
        }

        let old_len = q.track_ids.len();
        q.track_ids.push(track_id);

        if self.shuffle && self.shuffle_order.len() == old_len {
            self.shuffle_order.push(old_len);
        } else {
            self.rebuild_shuffle_order();
        }

        self.preload_next_track();
        Ok(())
    }

    pub fn play(&mut self) {
        if self.current_track_id().is_none() {
            return;
        }
        if !self.mixer.has_current() {
            let idx = self.queues[self.active_queue_idx].current_index as usize;
            let resume_ms = self.queues[self.active_queue_idx].position_ms;
            if self.open_track_at(idx, resume_ms).is_err() {
                return;
            }
        }
        self.status = PlaybackStatus::Playing;
    }

    pub fn pause(&mut self) {
        if self.status == PlaybackStatus::Playing {
            self.status = PlaybackStatus::Paused;
            let pos = self.position_ms();
            self.queues[self.active_queue_idx].position_ms = pos;
        }
    }

    pub fn stop(&mut self) {
        self.status = PlaybackStatus::Stopped;
        self.ab_loop = AbLoopState::default();
        self.current_start_ms = 0;
        self.current_end_ms = 0;
        self.mixer.clear();
    }

    pub fn status(&self) -> PlaybackStatus {
        self.status
    }

    pub fn current_track_id(&self) -> Option<i64> {
        let q = &self.queues[self.active_queue_idx];
        q.track_ids.get(q.current_index as usize).copied()
    }

    pub fn position_ms(&self) -> u64 {
        self.mixer
            .position_ms()
            .saturating_sub(self.current_start_ms)
    }

    pub fn duration_ms(&self) -> u64 {
        if self.current_end_ms > self.current_start_ms {
            self.current_end_ms - self.current_start_ms
        } else {
            self.mixer
                .duration_ms()
                .saturating_sub(self.current_start_ms)
        }
    }

    pub fn seek_ms(&mut self, target_ms: u64) -> Result<(), String> {
        self.stretcher.reset();
        let clamped_rel = if self.current_end_ms > self.current_start_ms {
            target_ms.min(self.current_end_ms - self.current_start_ms)
        } else {
            target_ms
        };
        let abs_ms = self.current_start_ms.saturating_add(clamped_rel);
        self.mixer.seek_ms(abs_ms).map_err(|e| e.to_string())?;
        self.queues[self.active_queue_idx].position_ms = clamped_rel;
        Ok(())
    }

    pub fn next_track(&mut self) -> Result<bool, String> {
        if let Some(next_idx) = self.compute_next_index(true) {
            self.queues[self.active_queue_idx].current_index = next_idx as u32;
            self.open_track_at(next_idx, 0)?;
            Ok(true)
        } else {
            self.status = PlaybackStatus::Stopped;
            Ok(false)
        }
    }

    pub fn prev_track(&mut self) -> Result<bool, String> {
        // If > 3 seconds into track, restart current track first (standard player convention)
        if self.position_ms() > 3000 {
            self.seek_ms(0)?;
            return Ok(true);
        }
        let q = &mut self.queues[self.active_queue_idx];
        let len = q.track_ids.len();
        if len == 0 {
            return Ok(false);
        }
        let cur = q.current_index as usize;
        let prev_idx = if self.shuffle && self.shuffle_order.len() == len {
            if let Some(pos) = self.shuffle_order.iter().position(|&x| x == cur) {
                if pos > 0 {
                    self.shuffle_order[pos - 1]
                } else if self.repeat_mode == RepeatMode::All {
                    self.shuffle_order[len - 1]
                } else {
                    cur
                }
            } else {
                cur.saturating_sub(1)
            }
        } else if cur > 0 {
            cur - 1
        } else if self.repeat_mode == RepeatMode::All {
            len - 1
        } else {
            0
        };
        q.current_index = prev_idx as u32;
        self.open_track_at(prev_idx, 0)?;
        Ok(true)
    }

    pub fn set_repeat_mode(&mut self, mode: RepeatMode) {
        self.repeat_mode = mode;
        self.preload_next_track();
    }

    pub fn repeat_mode(&self) -> RepeatMode {
        self.repeat_mode
    }

    pub fn set_shuffle(&mut self, enabled: bool) {
        self.shuffle = enabled;
        self.rebuild_shuffle_order();
        self.preload_next_track();
    }

    pub fn shuffle(&self) -> bool {
        self.shuffle
    }

    pub fn set_playback_speed(&mut self, speed: f32) {
        self.stretcher.set_speed(speed);
    }

    pub fn playback_speed(&self) -> f32 {
        self.stretcher.speed()
    }

    pub fn set_crossfade_ms(&mut self, ms: u32) {
        self.mixer.set_crossfade_ms(ms);
    }

    pub fn crossfade_ms(&self) -> u32 {
        self.mixer.crossfade_ms()
    }

    pub fn set_ab_loop(&mut self, a_ms: Option<u64>, b_ms: Option<u64>) {
        self.ab_loop = AbLoopState { a_ms, b_ms };
    }

    pub fn clear_ab_loop(&mut self) {
        self.ab_loop = AbLoopState::default();
    }

    pub fn ab_loop_state(&self) -> AbLoopState {
        self.ab_loop
    }

    pub fn set_balance(&mut self, balance: f32) {
        self.dsp.set_balance(balance);
    }

    pub fn balance(&self) -> f32 {
        self.dsp.balance
    }

    pub fn set_preamp_db(&mut self, db: f32) {
        self.dsp.set_preamp_db(db);
    }

    pub fn preamp_db(&self) -> f32 {
        self.dsp.preamp_db
    }

    pub fn set_mono(&mut self, enabled: bool) {
        self.dsp.set_mono(enabled);
    }

    pub fn mono(&self) -> bool {
        self.dsp.mono
    }

    pub fn set_eq_enabled(&mut self, enabled: bool) {
        self.dsp.enabled = enabled;
    }

    pub fn set_eq_band(&mut self, band: u32, gain_db: f32) {
        self.dsp.set_band_gain(band as usize, gain_db);
    }

    pub fn set_eq_all_bands(&mut self, gains: &[f32]) {
        self.dsp.set_all_bands(gains);
    }

    pub fn eq_bands(&self) -> Vec<f32> {
        self.dsp.graphic_gains_db.to_vec()
    }

    pub fn eq_enabled(&self) -> bool {
        self.dsp.enabled
    }

    pub fn apply_eq_preset(&mut self, name: &str) {
        self.dsp.apply_preset(name);
    }

    pub fn import_autoeq_txt(&mut self, name: &str, content: &str) -> Result<String, String> {
        let profile = parse_autoeq_txt(name, content)?;
        let label = format!("{} ({} bands)", profile.name, profile.bands.len());
        self.dsp.set_autoeq_profile(Some(profile));
        Ok(label)
    }

    pub fn clear_autoeq(&mut self) {
        self.dsp.set_autoeq_profile(None);
    }

    pub fn autoeq_name(&self) -> Option<String> {
        self.dsp.autoeq_name()
    }

    pub fn set_device_key(&mut self, key: String) {
        self.current_device_key = key;
    }

    pub fn current_device_key(&self) -> &str {
        &self.current_device_key
    }

    pub fn set_sleep_timer_minutes(&mut self, minutes: u32) {
        self.sleep_after_current_track = false;
        if minutes == 0 {
            self.sleep_deadline = None;
        } else {
            self.sleep_deadline = Some(Instant::now() + Duration::from_secs(minutes as u64 * 60));
        }
    }

    pub fn set_sleep_after_current_track(&mut self, enabled: bool) {
        self.sleep_deadline = None;
        self.sleep_after_current_track = enabled;
    }

    pub fn sleep_after_current_track(&self) -> bool {
        self.sleep_after_current_track
    }

    pub fn sleep_timer_remaining_secs(&self) -> u64 {
        if let Some(deadline) = self.sleep_deadline {
            deadline.saturating_duration_since(Instant::now()).as_secs()
        } else {
            0
        }
    }

    pub fn spectrum_bars(&self) -> Vec<f32> {
        self.spectrum.bars()
    }

    /// Pulls `frame_count` stereo frames as 16-bit little-endian PCM bytes for Android AudioTrack.
    pub fn pull_pcm_i16(&mut self, frame_count: u32) -> PcmChunk {
        let frames = frame_count.clamp(256, 8192) as usize;
        let mut sleep_triggered = false;

        if let Some(deadline) = self.sleep_deadline {
            if Instant::now() >= deadline {
                self.sleep_deadline = None;
                self.status = PlaybackStatus::Paused;
                sleep_triggered = true;
            }
        }

        if self.status != PlaybackStatus::Playing {
            self.spectrum.decay_silence();
            return PcmChunk {
                pcm_bytes: Vec::new(),
                position_ms: self.position_ms(),
                duration_ms: self.duration_ms(),
                track_changed: false,
                current_track_id: self.current_track_id(),
                status: self.status,
                sleep_timer_triggered: sleep_triggered,
                sleep_timer_remaining_secs: self.sleep_timer_remaining_secs(),
                spectrum_bars: self.spectrum.bars(),
            };
        }

        self.scratch_f32.clear();
        let mix_res = self.mixer.read_frames(&mut self.scratch_f32, frames);
        let mut track_changed = false;

        if mix_res.transitioned_to_next {
            self.ab_loop = AbLoopState::default();
            if self.sleep_after_current_track {
                self.sleep_after_current_track = false;
                self.status = PlaybackStatus::Paused;
                sleep_triggered = true;
            }
            if let Some(next_idx) = self.compute_next_index(false) {
                self.queues[self.active_queue_idx].current_index = next_idx as u32;
                if let Some(tid) = self.current_track_id() {
                    if let Some(entry) = self.track_lookup.get(&tid) {
                        self.dsp.replay_gain_db = entry.replay_gain_db;
                        self.current_start_ms = entry.start_ms;
                        self.current_end_ms = entry.end_ms;
                    }
                }
                self.preload_next_track();
                track_changed = true;
            }
        } else if mix_res.reached_end_of_queue {
            self.ab_loop = AbLoopState::default();
            self.status = PlaybackStatus::Stopped;
            track_changed = true;
        } else if self.current_end_ms > self.current_start_ms
            && self.mixer.position_ms() >= self.current_end_ms
        {
            // Reached the end of a CUE virtual sub-track: transition seamlessly to next track
            self.ab_loop = AbLoopState::default();
            if self.sleep_after_current_track {
                self.sleep_after_current_track = false;
                self.status = PlaybackStatus::Paused;
                sleep_triggered = true;
            }
            if let Some(next_idx) = self.compute_next_index(false) {
                self.queues[self.active_queue_idx].current_index = next_idx as u32;
                if self.open_track_at(next_idx, 0).is_err() {
                    self.status = PlaybackStatus::Stopped;
                }
                track_changed = true;
            } else {
                self.status = PlaybackStatus::Stopped;
                track_changed = true;
            }
        }

        // A-B Loop Repeat: seamlessly jump back to Point A once playback reaches Point B
        if !track_changed && self.status == PlaybackStatus::Playing {
            if let (Some(a_ms), Some(b_ms)) = (self.ab_loop.a_ms, self.ab_loop.b_ms) {
                if b_ms > a_ms.saturating_add(500) && self.position_ms() >= b_ms {
                    let _ = self.seek_ms(a_ms);
                }
            }
        }

        self.stretched_f32.clear();
        self.stretcher
            .process(&self.scratch_f32, &mut self.stretched_f32);
        self.dsp.process_in_place(&mut self.stretched_f32);

        // Smooth 8-second cosine fade-out before the sleep timer pauses playback
        if let Some(deadline) = self.sleep_deadline {
            let remaining_secs = deadline
                .saturating_duration_since(Instant::now())
                .as_secs_f32();
            const SLEEP_FADE_SECS: f32 = 8.0;
            if remaining_secs < SLEEP_FADE_SECS {
                let progress = (remaining_secs / SLEEP_FADE_SECS).clamp(0.0, 1.0);
                let gain = (progress * std::f32::consts::FRAC_PI_2).sin();
                for sample in &mut self.stretched_f32 {
                    *sample *= gain;
                }
            }
        }

        self.spectrum.push_stereo(&self.stretched_f32);

        let mut pcm_bytes = Vec::with_capacity(self.stretched_f32.len() * 2);
        for &sample in &self.stretched_f32 {
            let s16 = (sample.clamp(-1.0, 1.0) * 32767.0) as i16;
            pcm_bytes.extend_from_slice(&s16.to_le_bytes());
        }

        let pos = self.position_ms();
        self.queues[self.active_queue_idx].position_ms = pos;

        PcmChunk {
            pcm_bytes,
            position_ms: pos,
            duration_ms: self.duration_ms(),
            track_changed,
            current_track_id: self.current_track_id(),
            status: self.status,
            sleep_timer_triggered: sleep_triggered,
            sleep_timer_remaining_secs: self.sleep_timer_remaining_secs(),
            spectrum_bars: self.spectrum.bars(),
        }
    }

    fn open_track_at(&mut self, index: usize, resume_ms: u64) -> Result<(), String> {
        let tid = *self.queues[self.active_queue_idx]
            .track_ids
            .get(index)
            .ok_or_else(|| "Track index out of range".to_string())?;
        let entry = self
            .track_lookup
            .get(&tid)
            .ok_or_else(|| format!("Track id {} not found in engine", tid))?;
        let path = entry.path.clone();
        let rg = entry.replay_gain_db;
        let start_ms = entry.start_ms;
        let end_ms = entry.end_ms;

        self.stretcher.reset();
        self.ab_loop = AbLoopState::default();
        self.mixer.open_current(path).map_err(|e| e.to_string())?;
        self.dsp.replay_gain_db = rg;
        self.current_start_ms = start_ms;
        self.current_end_ms = end_ms;

        let target_abs_ms = start_ms.saturating_add(resume_ms);
        if target_abs_ms > 0 {
            let _ = self.mixer.seek_ms(target_abs_ms);
        }
        self.preload_next_track();
        Ok(())
    }

    fn rebuild_shuffle_order(&mut self) {
        let q = &self.queues[self.active_queue_idx];
        let len = q.track_ids.len();
        self.shuffle_order = (0..len).collect();
        if len <= 1 || !self.shuffle {
            return;
        }
        // True Fisher-Yates shuffle seeded from current monotonic time
        let mut seed = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos() as u64)
            .unwrap_or(0x9E3779B97F4A7C15);
        for i in (1..len).rev() {
            seed = seed
                .wrapping_mul(6364136223846793005)
                .wrapping_add(1442695040888963407);
            let j = ((seed >> 33) as usize) % (i + 1);
            self.shuffle_order.swap(i, j);
        }
        // Keep currently playing track at position 0 of the shuffled cycle
        let cur = q.current_index as usize;
        if let Some(pos) = self.shuffle_order.iter().position(|&x| x == cur) {
            self.shuffle_order.swap(0, pos);
        }
    }

    fn compute_next_index(&self, manual_skip: bool) -> Option<usize> {
        let q = &self.queues[self.active_queue_idx];
        let len = q.track_ids.len();
        if len == 0 {
            return None;
        }
        let cur = q.current_index as usize;
        if !manual_skip && self.repeat_mode == RepeatMode::One {
            return Some(cur);
        }
        if self.shuffle && self.shuffle_order.len() == len {
            if let Some(pos) = self.shuffle_order.iter().position(|&x| x == cur) {
                if pos + 1 < len {
                    return Some(self.shuffle_order[pos + 1]);
                } else if self.repeat_mode == RepeatMode::All {
                    return Some(self.shuffle_order[0]);
                } else {
                    return None;
                }
            }
        }
        if cur + 1 < len {
            Some(cur + 1)
        } else if self.repeat_mode == RepeatMode::All {
            Some(0)
        } else {
            None
        }
    }

    fn preload_next_track(&mut self) {
        // CUE sub-tracks transition at `current_end_ms`, so disable raw EOF preloading when bounded.
        if self.current_end_ms > self.current_start_ms {
            self.mixer.preload_next(None);
            return;
        }
        let next_path = self
            .compute_next_index(false)
            .and_then(|idx| self.queues[self.active_queue_idx].track_ids.get(idx))
            .and_then(|tid| self.track_lookup.get(tid))
            .filter(|e| e.start_ms == 0 && e.end_ms == 0)
            .map(|e| e.path.clone());
        self.mixer.preload_next(next_path);
    }
}
