use crate::audio::decoder::{DecodeError, SymphoniaDecoder, OUTPUT_SAMPLE_RATE};
use std::f32::consts::FRAC_PI_2;
use std::path::PathBuf;

/// Handles gapless track-to-track transitions (0ms silence) and optional cosine Crossfade (0..12s).
pub struct GaplessCrossfadeMixer {
    current: Option<SymphoniaDecoder>,
    next_preloaded: Option<(PathBuf, SymphoniaDecoder)>,
    crossfade_ms: u32,
    crossfading: bool,
    crossfade_pos_frames: usize,
    crossfade_total_frames: usize,
}

pub struct MixOutput {
    pub frames_written: usize,
    pub transitioned_to_next: bool,
    pub reached_end_of_queue: bool,
}

impl Default for GaplessCrossfadeMixer {
    fn default() -> Self {
        Self::new()
    }
}

impl GaplessCrossfadeMixer {
    pub fn new() -> Self {
        Self {
            current: None,
            next_preloaded: None,
            crossfade_ms: 0,
            crossfading: false,
            crossfade_pos_frames: 0,
            crossfade_total_frames: 0,
        }
    }

    pub fn set_crossfade_ms(&mut self, ms: u32) {
        self.crossfade_ms = ms.min(12_000);
    }

    pub fn crossfade_ms(&self) -> u32 {
        self.crossfade_ms
    }

    pub fn open_current(&mut self, path: PathBuf) -> Result<u64, DecodeError> {
        let dec = SymphoniaDecoder::open(&path)?;
        let dur = dec.spec().duration_ms;
        self.current = Some(dec);
        self.next_preloaded = None;
        self.crossfading = false;
        self.crossfade_pos_frames = 0;
        Ok(dur)
    }

    pub fn preload_next(&mut self, path: Option<PathBuf>) {
        let Some(p) = path else {
            self.next_preloaded = None;
            return;
        };
        if let Some((ref existing, _)) = self.next_preloaded {
            if *existing == p {
                return;
            }
        }
        if let Ok(dec) = SymphoniaDecoder::open(&p) {
            self.next_preloaded = Some((p, dec));
        } else {
            self.next_preloaded = None;
        }
    }

    pub fn has_current(&self) -> bool {
        self.current.is_some()
    }

    pub fn clear(&mut self) {
        self.current = None;
        self.next_preloaded = None;
        self.crossfading = false;
        self.crossfade_pos_frames = 0;
    }

    pub fn seek_ms(&mut self, target_ms: u64) -> Result<(), DecodeError> {
        self.crossfading = false;
        self.crossfade_pos_frames = 0;
        if let Some(ref mut cur) = self.current {
            cur.seek_ms(target_ms)?;
        }
        Ok(())
    }

    pub fn position_ms(&self) -> u64 {
        self.current
            .as_ref()
            .map_or(0, SymphoniaDecoder::position_ms)
    }

    pub fn duration_ms(&self) -> u64 {
        self.current
            .as_ref()
            .map(|c| c.spec().duration_ms)
            .unwrap_or(0)
    }

    /// Reads `requested_frames` interleaved stereo `f32` samples into `out`.
    pub fn read_frames(&mut self, out: &mut Vec<f32>, requested_frames: usize) -> MixOutput {
        let mut total_written = 0;
        let mut transitioned = false;
        let mut reached_end = false;

        while total_written < requested_frames {
            let need = requested_frames - total_written;

            let Some(ref mut cur) = self.current else {
                reached_end = true;
                break;
            };

            // Check if we should begin crossfade (when crossfade_ms > 0 and next track is preloaded)
            if !self.crossfading && self.crossfade_ms > 0 && self.next_preloaded.is_some() {
                let dur = cur.spec().duration_ms;
                let pos = cur.position_ms();
                if dur > self.crossfade_ms as u64
                    && dur.saturating_sub(pos) <= self.crossfade_ms as u64
                {
                    self.crossfading = true;
                    self.crossfade_pos_frames = 0;
                    self.crossfade_total_frames =
                        ((self.crossfade_ms as u64 * OUTPUT_SAMPLE_RATE as u64) / 1000).max(1)
                            as usize;
                }
            }

            if self.crossfading {
                let mut buf_a = Vec::with_capacity(need * 2);
                let mut buf_b = Vec::with_capacity(need * 2);
                let got_a = cur.read_frames(&mut buf_a, need);
                let got_b = if let Some((_, ref mut nxt)) = self.next_preloaded {
                    nxt.read_frames(&mut buf_b, need)
                } else {
                    0
                };
                let frames = got_a.max(got_b);
                if frames == 0 {
                    // Promote next track
                    if let Some((_, nxt)) = self.next_preloaded.take() {
                        self.current = Some(nxt);
                        self.crossfading = false;
                        transitioned = true;
                        continue;
                    } else {
                        self.current = None;
                        reached_end = true;
                        break;
                    }
                }

                for i in 0..frames {
                    let t = ((self.crossfade_pos_frames + i) as f32
                        / self.crossfade_total_frames as f32)
                        .clamp(0.0, 1.0);
                    // Equal-power cosine crossfade
                    let gain_a = (t * FRAC_PI_2).cos();
                    let gain_b = (t * FRAC_PI_2).sin();

                    let (al, ar) = if i < got_a {
                        (buf_a[i * 2], buf_a[i * 2 + 1])
                    } else {
                        (0.0, 0.0)
                    };
                    let (bl, br) = if i < got_b {
                        (buf_b[i * 2], buf_b[i * 2 + 1])
                    } else {
                        (0.0, 0.0)
                    };

                    out.push(al * gain_a + bl * gain_b);
                    out.push(ar * gain_a + br * gain_b);
                }

                self.crossfade_pos_frames += frames;
                total_written += frames;

                if self.crossfade_pos_frames >= self.crossfade_total_frames || cur.is_eof() {
                    if let Some((_, nxt)) = self.next_preloaded.take() {
                        self.current = Some(nxt);
                        self.crossfading = false;
                        transitioned = true;
                    } else {
                        self.current = None;
                        self.crossfading = false;
                        reached_end = true;
                        break;
                    }
                }
            } else {
                // Pure gapless path
                let got = cur.read_frames(out, need);
                total_written += got;

                if got < need || cur.is_eof() {
                    if let Some((_, nxt)) = self.next_preloaded.take() {
                        self.current = Some(nxt);
                        transitioned = true;
                        // Continue loop immediately to fill remaining frames with 0ms gap!
                    } else {
                        self.current = None;
                        reached_end = true;
                        break;
                    }
                }
            }
        }

        MixOutput {
            frames_written: total_written,
            transitioned_to_next: transitioned,
            reached_end_of_queue: reached_end,
        }
    }
}
