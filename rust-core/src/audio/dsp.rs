use std::f64::consts::PI;

pub const EQ_FREQUENCIES: [f64; 10] = [
    31.0, 62.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0,
];

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FilterKind {
    Peaking,
    LowShelf,
    HighShelf,
}

#[derive(Debug, Clone)]
pub struct ParametricBand {
    pub kind: FilterKind,
    pub freq_hz: f64,
    pub gain_db: f64,
    pub q: f64,
}

#[derive(Debug, Clone)]
pub struct AutoEqProfile {
    pub name: String,
    pub preamp_db: f64,
    pub bands: Vec<ParametricBand>,
}

/// Second-order IIR Biquad filter (stereo, Direct Form II Transposed).
#[derive(Debug, Clone)]
struct BiquadStereo {
    b0: f64,
    b1: f64,
    b2: f64,
    a1: f64,
    a2: f64,
    z1_l: f64,
    z2_l: f64,
    z1_r: f64,
    z2_r: f64,
}

impl BiquadStereo {
    fn identity() -> Self {
        Self {
            b0: 1.0,
            b1: 0.0,
            b2: 0.0,
            a1: 0.0,
            a2: 0.0,
            z1_l: 0.0,
            z2_l: 0.0,
            z1_r: 0.0,
            z2_r: 0.0,
        }
    }

    fn from_band(band: &ParametricBand, sample_rate: f64) -> Self {
        if band.gain_db.abs() < 0.01 {
            return Self::identity();
        }
        let freq = band.freq_hz.clamp(15.0, sample_rate * 0.45);
        let q = band.q.clamp(0.1, 20.0);
        let a = 10.0_f64.powf(band.gain_db.clamp(-24.0, 24.0) / 40.0);
        let w0 = 2.0 * PI * freq / sample_rate;
        let cos_w0 = w0.cos();
        let sin_w0 = w0.sin();
        let alpha = sin_w0 / (2.0 * q);

        let (b0, b1, b2, a0, a1, a2) = match band.kind {
            FilterKind::Peaking => (
                1.0 + alpha * a,
                -2.0 * cos_w0,
                1.0 - alpha * a,
                1.0 + alpha / a,
                -2.0 * cos_w0,
                1.0 - alpha / a,
            ),
            FilterKind::LowShelf => {
                let two_sqrt_a_alpha = 2.0 * a.sqrt() * alpha;
                (
                    a * ((a + 1.0) - (a - 1.0) * cos_w0 + two_sqrt_a_alpha),
                    2.0 * a * ((a - 1.0) - (a + 1.0) * cos_w0),
                    a * ((a + 1.0) - (a - 1.0) * cos_w0 - two_sqrt_a_alpha),
                    (a + 1.0) + (a - 1.0) * cos_w0 + two_sqrt_a_alpha,
                    -2.0 * ((a - 1.0) + (a + 1.0) * cos_w0),
                    (a + 1.0) + (a - 1.0) * cos_w0 - two_sqrt_a_alpha,
                )
            }
            FilterKind::HighShelf => {
                let two_sqrt_a_alpha = 2.0 * a.sqrt() * alpha;
                (
                    a * ((a + 1.0) + (a - 1.0) * cos_w0 + two_sqrt_a_alpha),
                    -2.0 * a * ((a - 1.0) + (a + 1.0) * cos_w0),
                    a * ((a + 1.0) + (a - 1.0) * cos_w0 - two_sqrt_a_alpha),
                    (a + 1.0) - (a - 1.0) * cos_w0 + two_sqrt_a_alpha,
                    2.0 * ((a - 1.0) - (a + 1.0) * cos_w0),
                    (a + 1.0) - (a - 1.0) * cos_w0 - two_sqrt_a_alpha,
                )
            }
        };

        Self {
            b0: b0 / a0,
            b1: b1 / a0,
            b2: b2 / a0,
            a1: a1 / a0,
            a2: a2 / a0,
            z1_l: 0.0,
            z2_l: 0.0,
            z1_r: 0.0,
            z2_r: 0.0,
        }
    }

    #[inline]
    fn process_stereo(&mut self, l: f32, r: f32) -> (f32, f32) {
        let xl = l as f64;
        let yl = self.b0 * xl + self.z1_l;
        self.z1_l = self.b1 * xl - self.a1 * yl + self.z2_l;
        self.z2_l = self.b2 * xl - self.a2 * yl;

        let xr = r as f64;
        let yr = self.b0 * xr + self.z1_r;
        self.z1_r = self.b1 * xr - self.a1 * yr + self.z2_r;
        self.z2_r = self.b2 * xr - self.a2 * yr;

        (yl as f32, yr as f32)
    }
}

/// Complete DSP chain: Preamp + ReplayGain + 10-band Graphic EQ + Optional AutoEQ Parametric filters + Mono + L/R Balance + Soft Limiter.
pub struct DspProcessor {
    sample_rate: f64,
    pub enabled: bool,
    pub graphic_gains_db: [f32; 10],
    pub preamp_db: f32,
    pub replay_gain_db: f32,
    pub balance: f32,
    pub mono: bool,
    graphic_filters: Vec<BiquadStereo>,
    autoeq_profile: Option<AutoEqProfile>,
    autoeq_filters: Vec<BiquadStereo>,
}

impl DspProcessor {
    pub fn new(sample_rate: u32) -> Self {
        let mut dsp = Self {
            sample_rate: sample_rate as f64,
            enabled: true,
            graphic_gains_db: [0.0; 10],
            preamp_db: 0.0,
            replay_gain_db: 0.0,
            balance: 0.0,
            mono: false,
            graphic_filters: Vec::new(),
            autoeq_profile: None,
            autoeq_filters: Vec::new(),
        };
        dsp.rebuild_graphic_filters();
        dsp
    }

    pub fn set_balance(&mut self, balance: f32) {
        self.balance = if balance.is_finite() {
            balance.clamp(-1.0, 1.0)
        } else {
            0.0
        };
    }

    pub fn set_preamp_db(&mut self, db: f32) {
        self.preamp_db = if db.is_finite() {
            db.clamp(-12.0, 12.0)
        } else {
            0.0
        };
    }

    pub fn set_mono(&mut self, enabled: bool) {
        self.mono = enabled;
    }

    pub fn set_band_gain(&mut self, index: usize, gain_db: f32) {
        if index < 10 {
            self.graphic_gains_db[index] = gain_db.clamp(-12.0, 12.0);
            self.rebuild_graphic_filters();
        }
    }

    pub fn set_all_bands(&mut self, gains: &[f32]) {
        for (i, &g) in gains.iter().take(10).enumerate() {
            self.graphic_gains_db[i] = g.clamp(-12.0, 12.0);
        }
        self.rebuild_graphic_filters();
    }

    pub fn apply_preset(&mut self, name: &str) {
        let preset: [f32; 10] = match name.to_lowercase().as_str() {
            "flat" | "原声" => [0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0],
            "bass" | "bass boost" | "重低音" => {
                [6.0, 5.0, 3.5, 1.5, 0.0, 0.0, 0.5, 1.0, 1.5, 1.5]
            }
            "vocal" | "人声" => [-1.5, -1.0, 0.0, 2.0, 3.5, 4.0, 3.0, 1.5, 0.0, -0.5],
            "rock" | "摇滚" => [4.5, 3.0, 1.5, -0.5, -1.0, 0.5, 2.5, 3.5, 4.0, 3.5],
            "jazz" | "爵士" => [2.5, 2.0, 1.0, 1.5, -1.0, -0.5, 1.0, 2.0, 2.5, 2.0],
            "classical" | "古典" => [3.0, 2.0, 1.0, 0.5, 0.0, 0.0, 1.0, 2.5, 3.5, 4.0],
            _ => [0.0; 10],
        };
        self.graphic_gains_db = preset;
        self.rebuild_graphic_filters();
    }

    pub fn set_autoeq_profile(&mut self, profile: Option<AutoEqProfile>) {
        self.autoeq_filters.clear();
        if let Some(ref p) = profile {
            for b in &p.bands {
                self.autoeq_filters
                    .push(BiquadStereo::from_band(b, self.sample_rate));
            }
        }
        self.autoeq_profile = profile;
    }

    pub fn autoeq_name(&self) -> Option<String> {
        self.autoeq_profile.as_ref().map(|p| p.name.clone())
    }

    fn rebuild_graphic_filters(&mut self) {
        self.graphic_filters = EQ_FREQUENCIES
            .iter()
            .enumerate()
            .map(|(i, &freq)| {
                BiquadStereo::from_band(
                    &ParametricBand {
                        kind: FilterKind::Peaking,
                        freq_hz: freq,
                        gain_db: self.graphic_gains_db[i] as f64,
                        q: 1.41,
                    },
                    self.sample_rate,
                )
            })
            .collect();
    }

    /// Processes interleaved stereo `f32` samples in-place.
    pub fn process_in_place(&mut self, interleaved: &mut [f32]) {
        let has_graphic_eq = self.enabled && self.graphic_gains_db.iter().any(|g| g.abs() >= 0.05);
        let has_autoeq = self.enabled && !self.autoeq_filters.is_empty();
        let autoeq_preamp = self
            .autoeq_profile
            .as_ref()
            .map(|p| p.preamp_db as f32)
            .unwrap_or(0.0);
        let total_gain_db = if self.enabled {
            self.preamp_db + self.replay_gain_db + autoeq_preamp
        } else {
            self.preamp_db + self.replay_gain_db
        };
        let has_balance = self.balance.abs() >= 0.001;

        // Fast bit-clean bypass when EQ is flat, gain is unity, balance centered, and stereo
        if !has_graphic_eq
            && !has_autoeq
            && total_gain_db.abs() < 0.01
            && !has_balance
            && !self.mono
        {
            return;
        }

        let linear_gain = 10.0_f32.powf(total_gain_db.clamp(-24.0, 18.0) / 20.0);
        let (gain_l, gain_r) = if self.balance < 0.0 {
            (1.0, (1.0 + self.balance).clamp(0.0, 1.0))
        } else if self.balance > 0.0 {
            ((1.0 - self.balance).clamp(0.0, 1.0), 1.0)
        } else {
            (1.0, 1.0)
        };

        for chunk in interleaved.as_chunks_mut::<2>().0 {
            let mut l = chunk[0] * linear_gain;
            let mut r = chunk[1] * linear_gain;

            if has_graphic_eq {
                for f in &mut self.graphic_filters {
                    let (nl, nr) = f.process_stereo(l, r);
                    l = nl;
                    r = nr;
                }
            }
            if has_autoeq {
                for f in &mut self.autoeq_filters {
                    let (nl, nr) = f.process_stereo(l, r);
                    l = nl;
                    r = nr;
                }
            }

            if self.mono {
                let m = (l + r) * 0.5;
                l = m;
                r = m;
            }

            if has_balance {
                l *= gain_l;
                r *= gain_r;
            }

            // Soft limiter to prevent digital clipping when EQ boosts are high.
            chunk[0] = soft_limit(l);
            chunk[1] = soft_limit(r);
        }
    }
}

#[inline]
fn soft_limit(x: f32) -> f32 {
    if !x.is_finite() {
        return 0.0;
    }
    if x.abs() <= 0.95 {
        x
    } else {
        let sign = x.signum();
        let excess = x.abs() - 0.95;
        sign * (0.95 + 0.05 * (excess / 0.05).tanh())
    }
}

/// Parses standard AutoEQ ParametricEQ `.txt` files.
/// Example format:
/// ```text
/// Preamp: -6.2 dB
/// Filter 1: ON PK Fc 105 Hz Gain 3.4 dB Q 0.70
/// Filter 2: ON LSC Fc 80 Hz Gain 2.5 dB Q 0.71
/// ```
pub fn parse_autoeq_txt(name: &str, content: &str) -> Result<AutoEqProfile, String> {
    let mut preamp_db = 0.0_f64;
    let mut bands = Vec::new();

    for raw_line in content.lines() {
        let line = raw_line.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        if let Some(rest) = line.strip_prefix("Preamp:") {
            let num_str = rest.replace("dB", "").trim().to_string();
            if let Ok(val) = num_str.parse::<f64>() {
                preamp_db = val;
            }
            continue;
        }
        if line.starts_with("Filter") {
            let tokens: Vec<&str> = line.split_whitespace().collect();
            let is_on = tokens.iter().any(|&t| t.eq_ignore_ascii_case("ON"));
            if !is_on {
                continue;
            }
            let kind = if tokens
                .iter()
                .any(|&t| t.eq_ignore_ascii_case("LSC") || t.eq_ignore_ascii_case("LS"))
            {
                FilterKind::LowShelf
            } else if tokens
                .iter()
                .any(|&t| t.eq_ignore_ascii_case("HSC") || t.eq_ignore_ascii_case("HS"))
            {
                FilterKind::HighShelf
            } else {
                FilterKind::Peaking
            };

            let mut freq_hz = None;
            let mut gain_db = None;
            let mut q = Some(1.41);

            for i in 0..tokens.len().saturating_sub(1) {
                match tokens[i] {
                    "Fc" => freq_hz = tokens[i + 1].parse::<f64>().ok(),
                    "Gain" => gain_db = tokens[i + 1].parse::<f64>().ok(),
                    "Q" => q = tokens[i + 1].parse::<f64>().ok(),
                    _ => {}
                }
            }

            if let (Some(f), Some(g), Some(qv)) = (freq_hz, gain_db, q) {
                bands.push(ParametricBand {
                    kind,
                    freq_hz: f,
                    gain_db: g,
                    q: qv,
                });
            }
        }
    }

    if bands.is_empty() {
        return Err("No valid AutoEQ filter bands found in file".to_string());
    }

    Ok(AutoEqProfile {
        name: name.to_string(),
        preamp_db,
        bands,
    })
}
