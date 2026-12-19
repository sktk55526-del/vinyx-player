use std::collections::VecDeque;
use std::f32::consts::PI;

/// True stereo WSOLA (Waveform Similarity Overlap-Add) time-stretcher.
/// Searches within a local tolerance window for the highest cross-correlation alignment
/// so 0.5x..2.0x speed changes stay clean and free of metallic phasing artifacts.
pub struct TimeStretcher {
    speed: f32,
    window_frames: usize,
    overlap_frames: usize,
    search_radius: usize,
    input_ring: VecDeque<f32>,  // interleaved stereo
    output_ring: VecDeque<f32>, // interleaved stereo
    prev_tail: Vec<f32>,        // overlap_frames * 2
    hann: Vec<f32>,
}

impl TimeStretcher {
    pub fn new(sample_rate: u32) -> Self {
        // ~36ms analysis window, 18ms overlap, +/-6ms WSOLA correlation search radius
        let window_frames = ((sample_rate as usize) * 36 / 1000).max(512);
        let overlap_frames = window_frames / 2;
        let search_radius = ((sample_rate as usize) * 6 / 1000).max(64);
        let hann: Vec<f32> = (0..overlap_frames)
            .map(|i| 0.5 * (1.0 - (PI * i as f32 / overlap_frames as f32).cos()))
            .collect();

        Self {
            speed: 1.0,
            window_frames,
            overlap_frames,
            search_radius,
            input_ring: VecDeque::with_capacity(window_frames * 10),
            output_ring: VecDeque::with_capacity(window_frames * 10),
            prev_tail: vec![0.0; overlap_frames * 2],
            hann,
        }
    }

    pub fn set_speed(&mut self, speed: f32) {
        let clamped = speed.clamp(0.5, 2.0);
        if (clamped - self.speed).abs() > 0.001 {
            self.speed = clamped;
            if (self.speed - 1.0).abs() < 0.005 {
                self.reset();
            }
        }
    }

    pub fn speed(&self) -> f32 {
        self.speed
    }

    pub fn reset(&mut self) {
        self.input_ring.clear();
        self.output_ring.clear();
        self.prev_tail.fill(0.0);
    }

    /// Processes interleaved stereo frames. When speed == 1.0, bypasses with zero latency.
    pub fn process(&mut self, input: &[f32], out: &mut Vec<f32>) {
        if (self.speed - 1.0).abs() < 0.005 {
            out.extend_from_slice(input);
            return;
        }

        self.input_ring.extend(input.iter().copied());

        let synth_hop = self.overlap_frames;
        let analysis_hop = ((synth_hop as f32) * self.speed).round().max(64.0) as usize;
        let max_offset = self.search_radius * 2;
        let needed_frames = self.window_frames + analysis_hop + max_offset;

        while self.input_ring.len() / 2 >= needed_frames {
            // Find best alignment offset in [0..=max_offset] via decimated mono cross-correlation
            let best_offset = self.find_best_offset(max_offset);

            // Overlap-add `overlap_frames` starting at `best_offset` with `prev_tail`
            for i in 0..self.overlap_frames {
                let fade_in = self.hann[i];
                let fade_out = 1.0 - fade_in;
                let idx = (best_offset + i) * 2;
                let in_l = self.input_ring[idx];
                let in_r = self.input_ring[idx + 1];
                let out_l = self.prev_tail[i * 2] * fade_out + in_l * fade_in;
                let out_r = self.prev_tail[i * 2 + 1] * fade_out + in_r * fade_in;
                self.output_ring.push_back(out_l);
                self.output_ring.push_back(out_r);
            }

            // Save second half of aligned window as `prev_tail` for next overlap
            for i in 0..self.overlap_frames {
                let src_idx = (best_offset + self.overlap_frames + i) * 2;
                self.prev_tail[i * 2] = self.input_ring[src_idx];
                self.prev_tail[i * 2 + 1] = self.input_ring[src_idx + 1];
            }

            // Advance input by nominal `analysis_hop` frames to maintain exact target speed
            let drain_samples = (analysis_hop * 2).min(self.input_ring.len());
            self.input_ring.drain(0..drain_samples);
        }

        while let Some(s) = self.output_ring.pop_front() {
            out.push(s);
        }
    }

    fn find_best_offset(&self, max_offset: usize) -> usize {
        let mut best_off = 0usize;
        let mut best_score = f32::NEG_INFINITY;
        // Stride by 4 samples for fast correlation while preserving phase accuracy
        let step_off = 2usize;
        let step_i = 4usize;

        let mut off = 0usize;
        while off <= max_offset {
            let mut dot = 0.0_f32;
            let mut energy = 1e-6_f32;
            let mut i = 0usize;
            while i < self.overlap_frames {
                let a = self.prev_tail[i * 2] + self.prev_tail[i * 2 + 1];
                let idx = (off + i) * 2;
                let b = self.input_ring[idx] + self.input_ring[idx + 1];
                dot += a * b;
                energy += b * b;
                i += step_i;
            }
            let score = dot / energy.sqrt();
            if score > best_score {
                best_score = score;
                best_off = off;
            }
            off += step_off;
        }
        best_off
    }
}
