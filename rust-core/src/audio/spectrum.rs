use rustfft::{num_complex::Complex, Fft, FftPlanner};
use std::f32::consts::PI;
use std::sync::Arc;

pub const FFT_SIZE: usize = 512;
pub const SPECTRUM_BARS: usize = 24;

/// Real-time audio FFT spectrum analyzer outputting 24 smooth normalized bars (0.0..=1.0).
pub struct SpectrumAnalyzer {
    fft: Arc<dyn Fft<f32>>,
    hann: [f32; FFT_SIZE],
    mono_buf: [f32; FFT_SIZE],
    write_pos: usize,
    smoothed: [f32; SPECTRUM_BARS],
}

impl Default for SpectrumAnalyzer {
    fn default() -> Self {
        Self::new()
    }
}

impl SpectrumAnalyzer {
    pub fn new() -> Self {
        let mut planner = FftPlanner::<f32>::new();
        let fft = planner.plan_fft_forward(FFT_SIZE);
        let mut hann = [0.0_f32; FFT_SIZE];
        for (i, h) in hann.iter_mut().enumerate() {
            *h = 0.5 * (1.0 - (2.0 * PI * i as f32 / (FFT_SIZE - 1) as f32).cos());
        }

        Self {
            fft,
            hann,
            mono_buf: [0.0; FFT_SIZE],
            write_pos: 0,
            smoothed: [0.0; SPECTRUM_BARS],
        }
    }

    pub fn push_stereo(&mut self, interleaved: &[f32]) {
        for frame in interleaved.as_chunks::<2>().0 {
            let mono = 0.5 * (frame[0] + frame[1]);
            self.mono_buf[self.write_pos] = mono;
            self.write_pos = (self.write_pos + 1) % FFT_SIZE;
        }
        self.compute_bars();
    }

    pub fn decay_silence(&mut self) {
        for bar in &mut self.smoothed {
            *bar *= 0.80;
            if *bar < 0.005 {
                *bar = 0.0;
            }
        }
    }

    pub fn bars(&self) -> Vec<f32> {
        self.smoothed.to_vec()
    }

    fn compute_bars(&mut self) {
        let mut complex = [Complex {
            re: 0.0_f32,
            im: 0.0,
        }; FFT_SIZE];
        for i in 0..FFT_SIZE {
            let idx = (self.write_pos + i) % FFT_SIZE;
            complex[i].re = self.mono_buf[idx] * self.hann[i];
        }
        self.fft.process(&mut complex);

        let usable_bins = FFT_SIZE / 2; // 256 bins covering 0..22.05kHz
        for (bar_idx, slot) in self.smoothed.iter_mut().enumerate() {
            // Logarithmic bin mapping so bass, mids, and treble look balanced
            let t0 = bar_idx as f32 / SPECTRUM_BARS as f32;
            let t1 = (bar_idx + 1) as f32 / SPECTRUM_BARS as f32;
            let b0 = ((usable_bins as f32).powf(t0) as usize).clamp(1, usable_bins - 1);
            let b1 = ((usable_bins as f32).powf(t1) as usize).clamp(b0 + 1, usable_bins);

            let mut max_mag = 0.0_f32;
            for c in &complex[b0..b1] {
                let mag = c.norm() / (FFT_SIZE as f32 * 0.25);
                if mag > max_mag {
                    max_mag = mag;
                }
            }

            // Convert to perceptual dB scale (-55 dB .. 0 dB -> 0.0 .. 1.0)
            let db = 20.0 * (max_mag.max(1e-6)).log10();
            let norm = ((db + 55.0) / 55.0).clamp(0.0, 1.0);

            // Fast attack, smooth release
            let prev = *slot;
            *slot = if norm > prev {
                prev * 0.35 + norm * 0.65
            } else {
                prev * 0.78 + norm * 0.22
            };
        }
    }
}
