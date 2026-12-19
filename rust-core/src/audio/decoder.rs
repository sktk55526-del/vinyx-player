use std::fs::File;
use std::path::Path;
use symphonia::core::audio::SampleBuffer;
use symphonia::core::codecs::{Decoder, DecoderOptions, CODEC_TYPE_NULL};
use symphonia::core::errors::Error as SymphoniaError;
use symphonia::core::formats::{FormatOptions, FormatReader, SeekMode, SeekTo};
use symphonia::core::io::MediaSourceStream;
use symphonia::core::meta::MetadataOptions;
use symphonia::core::probe::Hint;
use symphonia::core::units::Time;
use thiserror::Error;

pub const OUTPUT_SAMPLE_RATE: u32 = 48_000;
pub const OUTPUT_CHANNELS: usize = 2;

#[derive(Debug, Error)]
pub enum DecodeError {
    #[error("Failed to open audio file: {0}")]
    Io(#[from] std::io::Error),
    #[error("Unsupported or invalid audio format: {0}")]
    Format(String),
    #[error("No playable audio track found")]
    NoTrack,
}

#[derive(Debug, Clone)]
pub struct AudioSpec {
    pub sample_rate: u32,
    pub channels: usize,
    pub duration_ms: u64,
}

/// Multi-format pure-Rust audio decoder powered by Symphonia.
/// Always outputs interleaved stereo `f32` samples resampled to `OUTPUT_SAMPLE_RATE` (48 kHz).
pub struct SymphoniaDecoder {
    format: Box<dyn FormatReader>,
    decoder: Box<dyn Decoder>,
    track_id: u32,
    src_sample_rate: u32,
    src_channels: usize,
    duration_ms: u64,
    /// Interleaved stereo samples already resampled to OUTPUT_SAMPLE_RATE.
    pending_stereo: Vec<f32>,
    pending_pos: usize,
    /// Resampler state (linear interpolation phase in source frames).
    resample_phase: f64,
    prev_l: f32,
    prev_r: f32,
    has_prev: bool,
    eof: bool,
    decoded_output_frames: u64,
}

impl SymphoniaDecoder {
    pub fn open<P: AsRef<Path>>(path: P) -> Result<Self, DecodeError> {
        let path_ref = path.as_ref();
        let file = File::open(path_ref)?;
        let mss = MediaSourceStream::new(Box::new(file), Default::default());

        let mut hint = Hint::new();
        if let Some(ext) = path_ref.extension().and_then(|e| e.to_str()) {
            hint.with_extension(ext);
        }

        let probed = symphonia::default::get_probe()
            .format(
                &hint,
                mss,
                &FormatOptions {
                    enable_gapless: true,
                    ..Default::default()
                },
                &MetadataOptions::default(),
            )
            .map_err(|e| DecodeError::Format(e.to_string()))?;

        let format = probed.format;
        let track = format
            .tracks()
            .iter()
            .find(|t| t.codec_params.codec != CODEC_TYPE_NULL)
            .ok_or(DecodeError::NoTrack)?;

        let track_id = track.id;
        let src_sample_rate = track.codec_params.sample_rate.unwrap_or(OUTPUT_SAMPLE_RATE);
        let src_channels = track
            .codec_params
            .channels
            .map(symphonia::core::audio::Channels::count)
            .unwrap_or(OUTPUT_CHANNELS)
            .max(1);

        let duration_ms = match (track.codec_params.n_frames, track.codec_params.time_base) {
            (Some(frames), Some(tb)) => {
                let t = tb.calc_time(frames);
                let frac_ms = (t.frac.clamp(0.0, 1.0) * 1000.0) as u64;
                t.seconds.saturating_mul(1000).saturating_add(frac_ms)
            }
            (Some(frames), None) if src_sample_rate > 0 => {
                frames.saturating_mul(1000) / u64::from(src_sample_rate)
            }
            _ => 0,
        };

        let decoder = symphonia::default::get_codecs()
            .make(&track.codec_params, &DecoderOptions::default())
            .map_err(|e| DecodeError::Format(e.to_string()))?;

        Ok(Self {
            format,
            decoder,
            track_id,
            src_sample_rate,
            src_channels,
            duration_ms,
            pending_stereo: Vec::with_capacity(8192),
            pending_pos: 0,
            resample_phase: 0.0,
            prev_l: 0.0,
            prev_r: 0.0,
            has_prev: false,
            eof: false,
            decoded_output_frames: 0,
        })
    }

    pub fn spec(&self) -> AudioSpec {
        AudioSpec {
            sample_rate: self.src_sample_rate,
            channels: self.src_channels,
            duration_ms: self.duration_ms,
        }
    }

    pub fn position_ms(&self) -> u64 {
        (self.decoded_output_frames * 1000) / (OUTPUT_SAMPLE_RATE as u64)
    }

    pub fn is_eof(&self) -> bool {
        self.eof && self.pending_pos >= self.pending_stereo.len()
    }

    pub fn seek_ms(&mut self, target_ms: u64) -> Result<(), DecodeError> {
        let secs = target_ms / 1000;
        let frac = (target_ms % 1000) as f64 / 1000.0;
        let seek_to = SeekTo::Time {
            time: Time::new(secs, frac),
            track_id: Some(self.track_id),
        };
        self.format
            .seek(SeekMode::Accurate, seek_to)
            .map_err(|e| DecodeError::Format(e.to_string()))?;
        self.decoder.reset();
        self.pending_stereo.clear();
        self.pending_pos = 0;
        self.resample_phase = 0.0;
        self.has_prev = false;
        self.eof = false;
        self.decoded_output_frames = (target_ms * OUTPUT_SAMPLE_RATE as u64) / 1000;
        Ok(())
    }

    /// Reads up to `max_frames` interleaved stereo `f32` frames into `out`.
    /// Returns the number of stereo frames written.
    pub fn read_frames(&mut self, out: &mut Vec<f32>, max_frames: usize) -> usize {
        let mut written = 0;
        while written < max_frames {
            if self.pending_pos < self.pending_stereo.len() {
                let avail_frames = (self.pending_stereo.len() - self.pending_pos) / 2;
                let take = avail_frames.min(max_frames - written);
                let end = self.pending_pos + take * 2;
                out.extend_from_slice(&self.pending_stereo[self.pending_pos..end]);
                self.pending_pos = end;
                written += take;
                self.decoded_output_frames += take as u64;
                continue;
            }

            if self.eof {
                break;
            }
            if !self.decode_next_packet() {
                break;
            }
        }
        written
    }

    fn decode_next_packet(&mut self) -> bool {
        self.pending_stereo.clear();
        self.pending_pos = 0;

        loop {
            let packet = match self.format.next_packet() {
                Ok(p) => p,
                Err(SymphoniaError::IoError(e))
                    if e.kind() == std::io::ErrorKind::UnexpectedEof =>
                {
                    self.eof = true;
                    return false;
                }
                Err(SymphoniaError::ResetRequired) => {
                    self.decoder.reset();
                    continue;
                }
                Err(_) => {
                    self.eof = true;
                    return false;
                }
            };

            if packet.track_id() != self.track_id {
                continue;
            }

            match self.decoder.decode(&packet) {
                Ok(audio_buf) => {
                    let spec = *audio_buf.spec();
                    let ch = spec.channels.count().max(1);
                    let src_rate = spec.rate.max(1);
                    self.src_sample_rate = src_rate;
                    self.src_channels = ch;

                    let mut sample_buf =
                        SampleBuffer::<f32>::new(audio_buf.capacity() as u64, spec);
                    sample_buf.copy_interleaved_ref(audio_buf);
                    let samples = sample_buf.samples();
                    self.push_and_resample(samples, ch, src_rate);
                    if !self.pending_stereo.is_empty() {
                        return true;
                    }
                }
                Err(SymphoniaError::DecodeError(_)) => continue,
                Err(_) => {
                    self.eof = true;
                    return false;
                }
            }
        }
    }

    fn push_and_resample(&mut self, samples: &[f32], ch: usize, src_rate: u32) {
        let frames = samples.len() / ch;
        if frames == 0 {
            return;
        }

        // Convert to stereo frames first.
        let mut stereo = Vec::with_capacity(frames * 2);
        if ch == 1 {
            for &s in samples {
                stereo.push(s);
                stereo.push(s);
            }
        } else {
            for i in 0..frames {
                stereo.push(samples[i * ch]);
                stereo.push(samples[i * ch + 1]);
            }
        }

        if src_rate == OUTPUT_SAMPLE_RATE {
            self.pending_stereo.extend_from_slice(&stereo);
            return;
        }

        // Smooth cross-packet linear resampler to OUTPUT_SAMPLE_RATE with zero packet-boundary clicks.
        let mut ext = Vec::with_capacity((frames + 1) * 2);
        if self.has_prev {
            ext.push(self.prev_l);
            ext.push(self.prev_r);
        } else {
            ext.push(stereo[0]);
            ext.push(stereo[1]);
        }
        ext.extend_from_slice(&stereo);
        let ext_frames = frames + 1;

        let step = (src_rate as f64) / (OUTPUT_SAMPLE_RATE as f64);
        let mut pos = self.resample_phase;

        while pos < (frames as f64) {
            let shifted = pos + 1.0; // index 1 corresponds to stereo[0], index 0 is prev frame
            let idx = (shifted.floor() as usize).min(ext_frames - 2);
            let frac = (shifted - idx as f64) as f32;

            let l0 = ext[idx * 2];
            let r0 = ext[idx * 2 + 1];
            let l1 = ext[(idx + 1) * 2];
            let r1 = ext[(idx + 1) * 2 + 1];

            self.pending_stereo.push(l0 + (l1 - l0) * frac);
            self.pending_stereo.push(r0 + (r1 - r0) * frac);
            pos += step;
        }

        self.prev_l = stereo[(frames - 1) * 2];
        self.prev_r = stereo[(frames - 1) * 2 + 1];
        self.has_prev = true;
        self.resample_phase = pos - (frames as f64);
    }
}
