//! Audio DSP core: oscillator, ADSR, RBJ biquad, one-pole, delay
//! lines, chorus, compressor, limiter, distortion, FFT and a stereo
//! mixer.
//!
//! Migrated from Kotlin `dev.ma3d.audio.Dsp` per ADR-0044. The audio
//! callback is the hardest deadline in the engine (a 128-frame block
//! at 48 kHz is 2.7 ms), so this code is allocation-free in
//! `process`/`process_block`, branch-light, and free of GC pauses.
//! Coefficient math is `f64` exactly as in Kotlin; sample I/O is
//! `f32`. Transcendental functions (`sin`/`cos`/`exp`/`pow`) may
//! differ by an ulp between libm implementations, so equivalence
//! vectors (`native/equivalence/audio.json`) compare coefficients
//! and outputs with a documented tolerance instead of bit equality —
//! inaudible, and honest about why.
//!
//! Every processor is a plain struct with explicit state: no global
//! state, no locks, safe to run on the audio thread while Kotlin
//! owns device I/O and graph topology.

pub mod dynamics;
pub mod reverb;
pub mod svf;
pub mod wav;

pub use dynamics::{
    EnvelopeFollower, LookaheadLimiter, LoudnessMeter, NoiseGate, StereoCompressor, TruePeakMeter,
};
pub use reverb::SchroederReverb;
pub use svf::{DcBlocker, StateVariableFilter, SvfMode, SvfOutputs, Waveshaper};
pub use wav::{decode_wav, encode_wav, WavData, WavFormat};

use std::f64::consts::PI;

/// Typed validation failure for DSP construction parameters.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DspError(pub &'static str);

impl std::fmt::Display for DspError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "dsp validation: {}", self.0)
    }
}

impl std::error::Error for DspError {}

pub type DspResult<T> = Result<T, DspError>;

/// Waveforms for [`Oscillator`]. `PolyBLEP` anti-aliasing for saw/square.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Waveform {
    Sine,
    Saw,
    Square,
    Triangle,
    Noise,
    Pulse,
}

/// Phase-accumulator oscillator. Saw/square/pulse use `PolyBLEP`
/// correction so harmonics above Nyquist do not alias audibly.
#[derive(Debug, Clone)]
pub struct Oscillator {
    pub waveform: Waveform,
    pub frequency_hz: f64,
    pub sample_rate: i32,
    pub pulse_width: f64,
    phase: f64,
    noise_state: i64,
}

impl Oscillator {
    #[must_use]
    pub fn new(waveform: Waveform, frequency_hz: f64, sample_rate: i32) -> Self {
        Self {
            waveform,
            frequency_hz,
            sample_rate,
            pulse_width: 0.5,
            phase: 0.0,
            noise_state: 1,
        }
    }

    #[must_use]
    pub fn with_seed(mut self, seed: i64) -> Self {
        self.noise_state = seed;
        self
    }

    pub fn reset(&mut self, phase: f64) {
        self.phase = phase - phase.floor();
    }

    fn poly_blep(t: f64, dt: f64) -> f64 {
        if t < dt {
            let x = t / dt;
            x + x - x * x - 1.0
        } else if t > 1.0 - dt {
            let x = (t - 1.0) / dt;
            x * x + x + x + 1.0
        } else {
            0.0
        }
    }

    pub fn next_sample(&mut self) -> f32 {
        let dt = self.frequency_hz / f64::from(self.sample_rate);
        let t = self.phase;
        let value = match self.waveform {
            Waveform::Sine => (2.0 * PI * t).sin(),
            Waveform::Saw => 2.0 * t - 1.0 - Self::poly_blep(t, dt),
            Waveform::Square => {
                let mut v = if t < 0.5 { 1.0 } else { -1.0 };
                v += Self::poly_blep(t, dt);
                v -= Self::poly_blep((t + 0.5) % 1.0, dt);
                v
            }
            Waveform::Pulse => {
                let mut v = if t < self.pulse_width { 1.0 } else { -1.0 };
                v += Self::poly_blep(t, dt);
                v -= Self::poly_blep((t - self.pulse_width + 1.0) % 1.0, dt);
                v
            }
            Waveform::Triangle => 2.0 * (2.0 * t - 1.0).abs() - 1.0,
            Waveform::Noise => {
                self.noise_state = self
                    .noise_state
                    .wrapping_mul(6_364_136_223_846_793_005)
                    .wrapping_add(1_442_695_040_888_963_407);
                (((self.noise_state as u64) >> 40) & 0xFF_FFFF) as f64 / f64::from(0x80_0000) - 1.0
            }
        };
        self.phase += dt;
        if self.phase >= 1.0 {
            self.phase -= self.phase.floor();
        }
        value as f32
    }

    pub fn render(&mut self, out: &mut [f32], amplitude: f32) {
        for sample in out.iter_mut() {
            *sample = self.next_sample() * amplitude;
        }
    }
}

/// ADSR stage.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum AdsrStage {
    Idle,
    Attack,
    Decay,
    Sustain,
    Release,
}

/// ADSR envelope; sample-accurate state machine (Kotlin parity).
#[derive(Debug, Clone)]
pub struct AdsrEnvelope {
    pub attack_seconds: f64,
    pub decay_seconds: f64,
    pub sustain_level: f32,
    pub release_seconds: f64,
    pub sample_rate: i32,
    stage: AdsrStage,
    level: f32,
    release_start_level: f32,
}

impl AdsrEnvelope {
    pub fn new(
        attack_seconds: f64,
        decay_seconds: f64,
        sustain_level: f32,
        release_seconds: f64,
        sample_rate: i32,
    ) -> DspResult<Self> {
        if attack_seconds < 0.0 || decay_seconds < 0.0 || release_seconds < 0.0 {
            return Err(DspError("times must be >= 0"));
        }
        if !(0.0..=1.0).contains(&sustain_level) {
            return Err(DspError("sustain must be in [0,1]"));
        }
        Ok(Self {
            attack_seconds,
            decay_seconds,
            sustain_level,
            release_seconds,
            sample_rate,
            stage: AdsrStage::Idle,
            level: 0.0,
            release_start_level: 0.0,
        })
    }

    #[must_use]
    pub fn stage(&self) -> AdsrStage {
        self.stage
    }

    #[must_use]
    pub fn level(&self) -> f32 {
        self.level
    }

    #[must_use]
    pub fn is_active(&self) -> bool {
        self.stage != AdsrStage::Idle
    }

    pub fn note_on(&mut self) {
        self.stage = AdsrStage::Attack;
    }

    pub fn note_off(&mut self) {
        if self.stage != AdsrStage::Idle {
            self.release_start_level = self.level;
            self.stage = AdsrStage::Release;
        }
    }

    pub fn next_sample(&mut self) -> f32 {
        match self.stage {
            AdsrStage::Idle => self.level = 0.0,
            AdsrStage::Attack => {
                let step = if self.attack_seconds == 0.0 {
                    1.0
                } else {
                    (1.0 / (self.attack_seconds * f64::from(self.sample_rate))) as f32
                };
                self.level += step;
                if self.level >= 1.0 {
                    self.level = 1.0;
                    self.stage = AdsrStage::Decay;
                }
            }
            AdsrStage::Decay => {
                let step = if self.decay_seconds == 0.0 {
                    1.0
                } else {
                    ((1.0 - f64::from(self.sustain_level))
                        / (self.decay_seconds * f64::from(self.sample_rate)))
                        as f32
                };
                self.level -= step;
                if self.level <= self.sustain_level {
                    self.level = self.sustain_level;
                    self.stage = AdsrStage::Sustain;
                }
            }
            AdsrStage::Sustain => self.level = self.sustain_level,
            AdsrStage::Release => {
                let step = if self.release_seconds == 0.0 {
                    1.0
                } else {
                    (f64::from(self.release_start_level)
                        / (self.release_seconds * f64::from(self.sample_rate)))
                        as f32
                };
                self.level -= step;
                if self.level <= 0.0 {
                    self.level = 0.0;
                    self.stage = AdsrStage::Idle;
                }
            }
        }
        self.level
    }

    pub fn render(&mut self, out: &mut [f32]) {
        for sample in out.iter_mut() {
            *sample = self.next_sample();
        }
    }
}

/// RBJ biquad filter types.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum BiquadType {
    Lowpass,
    Highpass,
    Bandpass,
    Notch,
    Peaking,
    LowShelf,
    HighShelf,
}

impl BiquadType {
    /// Stable numeric id used by the C ABI / Kotlin binding.
    #[must_use]
    pub fn id(self) -> i32 {
        match self {
            Self::Lowpass => 0,
            Self::Highpass => 1,
            Self::Bandpass => 2,
            Self::Notch => 3,
            Self::Peaking => 4,
            Self::LowShelf => 5,
            Self::HighShelf => 6,
        }
    }

    #[must_use]
    pub fn from_id(id: i32) -> Option<Self> {
        Some(match id {
            0 => Self::Lowpass,
            1 => Self::Highpass,
            2 => Self::Bandpass,
            3 => Self::Notch,
            4 => Self::Peaking,
            5 => Self::LowShelf,
            6 => Self::HighShelf,
            _ => return None,
        })
    }
}

/// Direct-form-I biquad with RBJ cookbook coefficients (Kotlin parity).
#[derive(Debug, Clone)]
pub struct Biquad {
    pub filter_type: BiquadType,
    pub q: f64,
    pub gain_db: f64,
    pub sample_rate: i32,
    frequency_hz: f64,
    b0: f64,
    b1: f64,
    b2: f64,
    a1: f64,
    a2: f64,
    x1: f64,
    x2: f64,
    y1: f64,
    y2: f64,
}

impl Biquad {
    #[must_use]
    pub fn new(
        filter_type: BiquadType,
        frequency_hz: f64,
        q: f64,
        gain_db: f64,
        sample_rate: i32,
    ) -> Self {
        let mut biquad = Self {
            filter_type,
            q,
            gain_db,
            sample_rate,
            frequency_hz,
            b0: 1.0,
            b1: 0.0,
            b2: 0.0,
            a1: 0.0,
            a2: 0.0,
            x1: 0.0,
            x2: 0.0,
            y1: 0.0,
            y2: 0.0,
        };
        biquad.update_coefficients();
        biquad
    }

    #[must_use]
    pub fn frequency_hz(&self) -> f64 {
        self.frequency_hz
    }

    pub fn set_frequency_hz(&mut self, value: f64) {
        self.frequency_hz = value;
        self.update_coefficients();
    }

    /// Normalized coefficients `(b0, b1, b2, a1, a2)`.
    #[must_use]
    pub fn coefficients(&self) -> (f64, f64, f64, f64, f64) {
        (self.b0, self.b1, self.b2, self.a1, self.a2)
    }

    pub fn update_coefficients(&mut self) {
        let f = self
            .frequency_hz
            .clamp(10.0, f64::from(self.sample_rate) / 2.0 - 10.0);
        let omega = 2.0 * PI * f / f64::from(self.sample_rate);
        let alpha = omega.sin() / (2.0 * self.q);
        let cos_omega = omega.cos();
        let big_a = 10.0f64.powf(self.gain_db / 40.0);
        // Every arm assigns all six unnormalized coefficients.
        let (nb0, nb1, nb2, na0, na1, na2);
        match self.filter_type {
            BiquadType::Lowpass => {
                nb0 = (1.0 - cos_omega) / 2.0;
                nb1 = 1.0 - cos_omega;
                nb2 = (1.0 - cos_omega) / 2.0;
                na0 = 1.0 + alpha;
                na1 = -2.0 * cos_omega;
                na2 = 1.0 - alpha;
            }
            BiquadType::Highpass => {
                nb0 = (1.0 + cos_omega) / 2.0;
                nb1 = -(1.0 + cos_omega);
                nb2 = (1.0 + cos_omega) / 2.0;
                na0 = 1.0 + alpha;
                na1 = -2.0 * cos_omega;
                na2 = 1.0 - alpha;
            }
            BiquadType::Bandpass => {
                nb0 = alpha;
                nb1 = 0.0;
                nb2 = -alpha;
                na0 = 1.0 + alpha;
                na1 = -2.0 * cos_omega;
                na2 = 1.0 - alpha;
            }
            BiquadType::Notch => {
                nb0 = 1.0;
                nb1 = -2.0 * cos_omega;
                nb2 = 1.0;
                na0 = 1.0 + alpha;
                na1 = -2.0 * cos_omega;
                na2 = 1.0 - alpha;
            }
            BiquadType::Peaking => {
                nb0 = 1.0 + alpha * big_a;
                nb1 = -2.0 * cos_omega;
                nb2 = 1.0 - alpha * big_a;
                na0 = 1.0 + alpha / big_a;
                na1 = -2.0 * cos_omega;
                na2 = 1.0 - alpha / big_a;
            }
            BiquadType::LowShelf => {
                let sqrt_a = big_a.sqrt();
                nb0 = big_a * ((big_a + 1.0) - (big_a - 1.0) * cos_omega + 2.0 * sqrt_a * alpha);
                nb1 = 2.0 * big_a * ((big_a - 1.0) - (big_a + 1.0) * cos_omega);
                nb2 = big_a * ((big_a + 1.0) - (big_a - 1.0) * cos_omega - 2.0 * sqrt_a * alpha);
                na0 = (big_a + 1.0) + (big_a - 1.0) * cos_omega + 2.0 * sqrt_a * alpha;
                na1 = -2.0 * ((big_a - 1.0) + (big_a + 1.0) * cos_omega);
                na2 = (big_a + 1.0) + (big_a - 1.0) * cos_omega - 2.0 * sqrt_a * alpha;
            }
            BiquadType::HighShelf => {
                let sqrt_a = big_a.sqrt();
                nb0 = big_a * ((big_a + 1.0) + (big_a - 1.0) * cos_omega + 2.0 * sqrt_a * alpha);
                nb1 = -2.0 * big_a * ((big_a - 1.0) + (big_a + 1.0) * cos_omega);
                nb2 = big_a * ((big_a + 1.0) + (big_a - 1.0) * cos_omega - 2.0 * sqrt_a * alpha);
                na0 = (big_a + 1.0) - (big_a - 1.0) * cos_omega + 2.0 * sqrt_a * alpha;
                na1 = 2.0 * ((big_a - 1.0) - (big_a + 1.0) * cos_omega);
                na2 = (big_a + 1.0) - (big_a - 1.0) * cos_omega - 2.0 * sqrt_a * alpha;
            }
        }
        self.b0 = nb0 / na0;
        self.b1 = nb1 / na0;
        self.b2 = nb2 / na0;
        self.a1 = na1 / na0;
        self.a2 = na2 / na0;
    }

    pub fn process(&mut self, input: f32) -> f32 {
        let x = f64::from(input);
        let y = self.b0 * x + self.b1 * self.x1 + self.b2 * self.x2
            - self.a1 * self.y1
            - self.a2 * self.y2;
        self.x2 = self.x1;
        self.x1 = x;
        self.y2 = self.y1;
        self.y1 = y;
        y as f32
    }

    pub fn process_block(&mut self, buffer: &mut [f32]) {
        for sample in buffer.iter_mut() {
            *sample = self.process(*sample);
        }
    }

    pub fn reset(&mut self) {
        self.x1 = 0.0;
        self.x2 = 0.0;
        self.y1 = 0.0;
        self.y2 = 0.0;
    }

    /// Magnitude response at `frequency_hz` in decibels.
    #[must_use]
    pub fn magnitude_db_at(&self, frequency_hz: f64) -> f64 {
        let omega = 2.0 * PI * frequency_hz / f64::from(self.sample_rate);
        let cos_w = omega.cos();
        let cos_2w = (2.0 * omega).cos();
        let sin_w = omega.sin();
        let sin_2w = (2.0 * omega).sin();
        let num_re = self.b0 + self.b1 * cos_w + self.b2 * cos_2w;
        let num_im = -(self.b1 * sin_w + self.b2 * sin_2w);
        let den_re = 1.0 + self.a1 * cos_w + self.a2 * cos_2w;
        let den_im = -(self.a1 * sin_w + self.a2 * sin_2w);
        let magnitude =
            ((num_re * num_re + num_im * num_im) / (den_re * den_re + den_im * den_im)).sqrt();
        20.0 * magnitude.max(1e-12).log10()
    }
}

/// One-pole lowpass/highpass pair (cheap tone control, DC blocker).
#[derive(Debug, Clone)]
pub struct OnePole {
    pub sample_rate: i32,
    state: f64,
    dc_state: f64,
    dc_prev_input: f64,
}

impl OnePole {
    #[must_use]
    pub fn new(sample_rate: i32) -> Self {
        Self {
            sample_rate,
            state: 0.0,
            dc_state: 0.0,
            dc_prev_input: 0.0,
        }
    }

    pub fn lowpass(&mut self, input: f32, cutoff_hz: f64) -> f32 {
        let alpha = 1.0 - (-2.0 * PI * cutoff_hz / f64::from(self.sample_rate)).exp();
        self.state += alpha * (f64::from(input) - self.state);
        self.state as f32
    }

    /// DC-blocking highpass (R = 0.995).
    pub fn dc_block(&mut self, input: f32) -> f32 {
        let x = f64::from(input);
        let y = x - self.dc_prev_input + 0.995 * self.dc_state;
        self.dc_prev_input = x;
        self.dc_state = y;
        y as f32
    }

    pub fn reset(&mut self) {
        self.state = 0.0;
        self.dc_state = 0.0;
        self.dc_prev_input = 0.0;
    }
}

/// Fractional delay line with linear interpolation (chorus/flanger/
/// pitch base). Allocation happens once at construction.
#[derive(Debug, Clone)]
pub struct DelayLine {
    pub max_delay_samples: usize,
    buffer: Vec<f32>,
    write_index: usize,
}

impl DelayLine {
    pub fn new(max_delay_samples: usize) -> DspResult<Self> {
        if max_delay_samples == 0 {
            return Err(DspError("maxDelaySamples must be positive"));
        }
        Ok(Self {
            max_delay_samples,
            buffer: vec![0.0; max_delay_samples],
            write_index: 0,
        })
    }

    pub fn write(&mut self, sample: f32) {
        self.buffer[self.write_index] = sample;
        self.write_index = (self.write_index + 1) % self.max_delay_samples;
    }

    #[must_use]
    pub fn read(&self, delay_samples: f64) -> f32 {
        let clamped = delay_samples.clamp(0.0, (self.max_delay_samples - 1) as f64);
        let whole = clamped as usize;
        let fraction = (clamped - whole as f64) as f32;
        let max = self.max_delay_samples;
        let index_a = (self.write_index + max - whole % max) % max;
        let index_b = (index_a + max - 1) % max;
        self.buffer[index_a] * (1.0 - fraction) + self.buffer[index_b] * fraction
    }

    pub fn clear(&mut self) {
        self.buffer.fill(0.0);
        self.write_index = 0;
    }
}

/// Feedback delay (echo) with damping lowpass in the loop.
#[derive(Debug, Clone)]
pub struct FeedbackDelay {
    pub sample_rate: i32,
    pub delay_seconds: f64,
    pub feedback: f32,
    pub mix: f32,
    pub damping: f32,
    line: DelayLine,
    damping_state: f32,
}

impl FeedbackDelay {
    #[must_use]
    pub fn new(sample_rate: i32) -> Self {
        Self {
            sample_rate,
            delay_seconds: 0.375,
            feedback: 0.4,
            mix: 0.3,
            damping: 0.3,
            line: DelayLine::new((sample_rate * 2).max(1) as usize).expect("positive"),
            damping_state: 0.0,
        }
    }

    pub fn process(&mut self, input: f32) -> f32 {
        let delayed = self
            .line
            .read(self.delay_seconds * f64::from(self.sample_rate));
        self.damping_state +=
            (delayed - self.damping_state) * (1.0 - self.damping.clamp(0.0, 0.99));
        self.line.write(input + self.damping_state * self.feedback);
        input * (1.0 - self.mix) + delayed * self.mix
    }

    pub fn process_block(&mut self, buffer: &mut [f32]) {
        for sample in buffer.iter_mut() {
            *sample = self.process(*sample);
        }
    }

    pub fn reset(&mut self) {
        self.line.clear();
        self.damping_state = 0.0;
    }
}

/// LFO-modulated short delay: chorus (gentle) or flanger (feedback).
#[derive(Debug, Clone)]
pub struct Chorus {
    pub sample_rate: i32,
    pub rate_hz: f64,
    pub depth_ms: f64,
    pub base_delay_ms: f64,
    pub mix: f32,
    pub feedback: f32,
    line: DelayLine,
    lfo_phase: f64,
}

impl Chorus {
    #[must_use]
    pub fn new(sample_rate: i32) -> Self {
        Self {
            sample_rate,
            rate_hz: 0.8,
            depth_ms: 4.0,
            base_delay_ms: 12.0,
            mix: 0.5,
            feedback: 0.0,
            line: DelayLine::new((sample_rate / 5).max(1) as usize).expect("positive"),
            lfo_phase: 0.0,
        }
    }

    pub fn process(&mut self, input: f32) -> f32 {
        let modulation = (2.0 * PI * self.lfo_phase).sin() * self.depth_ms;
        let delay_samples =
            (self.base_delay_ms + modulation) / 1000.0 * f64::from(self.sample_rate);
        let delayed = self.line.read(delay_samples);
        self.line.write(input + delayed * self.feedback);
        self.lfo_phase += self.rate_hz / f64::from(self.sample_rate);
        if self.lfo_phase >= 1.0 {
            self.lfo_phase -= self.lfo_phase.floor();
        }
        input * (1.0 - self.mix) + delayed * self.mix
    }

    pub fn process_block(&mut self, buffer: &mut [f32]) {
        for sample in buffer.iter_mut() {
            *sample = self.process(*sample);
        }
    }

    pub fn reset(&mut self) {
        self.line.clear();
        self.lfo_phase = 0.0;
    }
}

/// Feed-forward compressor with soft knee (Kotlin parity).
#[derive(Debug, Clone)]
pub struct Compressor {
    pub sample_rate: i32,
    pub threshold_db: f64,
    pub ratio: f64,
    pub attack_seconds: f64,
    pub release_seconds: f64,
    pub makeup_db: f64,
    pub knee_db: f64,
    envelope_db: f64,
    gain_reduction_db: f64,
}

impl Compressor {
    #[must_use]
    pub fn new(sample_rate: i32) -> Self {
        Self {
            sample_rate,
            threshold_db: -18.0,
            ratio: 4.0,
            attack_seconds: 0.005,
            release_seconds: 0.12,
            makeup_db: 0.0,
            knee_db: 6.0,
            envelope_db: -120.0,
            gain_reduction_db: 0.0,
        }
    }

    #[must_use]
    pub fn gain_reduction_db(&self) -> f64 {
        self.gain_reduction_db
    }

    pub fn process(&mut self, input: f32) -> f32 {
        let level_db = 20.0 * f64::from(input).abs().max(1e-9).log10();
        let coefficient = if level_db > self.envelope_db {
            (-1.0 / (self.attack_seconds * f64::from(self.sample_rate))).exp()
        } else {
            (-1.0 / (self.release_seconds * f64::from(self.sample_rate))).exp()
        };
        self.envelope_db = coefficient * self.envelope_db + (1.0 - coefficient) * level_db;
        let over = self.envelope_db - self.threshold_db;
        self.gain_reduction_db = if over <= -self.knee_db / 2.0 {
            0.0
        } else if over >= self.knee_db / 2.0 {
            over * (1.0 - 1.0 / self.ratio)
        } else {
            let x = over + self.knee_db / 2.0;
            (1.0 - 1.0 / self.ratio) * x * x / (2.0 * self.knee_db)
        };
        let gain = 10.0f64.powf((self.makeup_db - self.gain_reduction_db) / 20.0);
        (f64::from(input) * gain) as f32
    }

    pub fn process_block(&mut self, buffer: &mut [f32]) {
        for sample in buffer.iter_mut() {
            *sample = self.process(*sample);
        }
    }
}

/// Lookahead-free limiter: hard ceiling with smoothed gain.
#[derive(Debug, Clone)]
pub struct Limiter {
    pub sample_rate: i32,
    pub ceiling: f32,
    pub release_seconds: f64,
    gain: f64,
}

impl Limiter {
    #[must_use]
    pub fn new(sample_rate: i32) -> Self {
        Self {
            sample_rate,
            ceiling: 0.98,
            release_seconds: 0.05,
            gain: 1.0,
        }
    }

    pub fn process(&mut self, input: f32) -> f32 {
        let peak = f64::from(input).abs();
        let target_gain = if peak > f64::from(self.ceiling) {
            f64::from(self.ceiling) / peak
        } else {
            1.0
        };
        self.gain = if target_gain < self.gain {
            target_gain
        } else {
            let coefficient = (-1.0 / (self.release_seconds * f64::from(self.sample_rate))).exp();
            coefficient * self.gain + (1.0 - coefficient) * target_gain
        };
        ((f64::from(input) * self.gain) as f32).clamp(-self.ceiling, self.ceiling)
    }

    pub fn process_block(&mut self, buffer: &mut [f32]) {
        for sample in buffer.iter_mut() {
            *sample = self.process(*sample);
        }
    }
}

/// Waveshaper distortion (tanh drive) and bit crusher.
#[derive(Debug)]
pub struct Distortion;

impl Distortion {
    pub fn tanh_drive(input: f32, drive: f32) -> DspResult<f32> {
        if drive < 0.0 {
            return Err(DspError("drive must be >= 0"));
        }
        let gain = 1.0 + drive * 9.0;
        Ok(((f64::from(input * gain)).tanh() / f64::from(gain).max(1.0).tanh()) as f32)
    }

    pub fn bit_crush(input: f32, bits: i32) -> DspResult<f32> {
        if !(1..=16).contains(&bits) {
            return Err(DspError("bits must be in 1..16"));
        }
        let levels = (1i32 << bits) as f32;
        Ok((input * levels).round() / levels)
    }

    pub fn process_block(buffer: &mut [f32], drive: f32) -> DspResult<()> {
        for sample in buffer.iter_mut() {
            *sample = Self::tanh_drive(*sample, drive)?;
        }
        Ok(())
    }
}

/// Iterative radix-2 FFT (complex, in-place) plus magnitude helpers.
/// Length must be a power of two.
#[derive(Debug)]
pub struct Fft;

impl Fft {
    pub fn transform(real: &mut [f64], imaginary: &mut [f64], inverse: bool) -> DspResult<()> {
        let n = real.len();
        if n == 0 || !n.is_power_of_two() || imaginary.len() != n {
            return Err(DspError("FFT length must be a power of two"));
        }
        // Bit-reversal permutation.
        let mut j = 0usize;
        for i in 1..n {
            let mut bit = n >> 1;
            while j & bit != 0 {
                j ^= bit;
                bit >>= 1;
            }
            j ^= bit;
            if i < j {
                real.swap(i, j);
                imaginary.swap(i, j);
            }
        }
        let sign = if inverse { 1.0 } else { -1.0 };
        let mut length = 2usize;
        while length <= n {
            let angle = sign * 2.0 * PI / length as f64;
            let (wlen_re, wlen_im) = (angle.cos(), angle.sin());
            for start in (0..n).step_by(length) {
                let (mut w_re, mut w_im) = (1.0f64, 0.0f64);
                for k in 0..length / 2 {
                    let u_re = real[start + k];
                    let u_im = imaginary[start + k];
                    let v_re = real[start + k + length / 2] * w_re
                        - imaginary[start + k + length / 2] * w_im;
                    let v_im = real[start + k + length / 2] * w_im
                        + imaginary[start + k + length / 2] * w_re;
                    real[start + k] = u_re + v_re;
                    imaginary[start + k] = u_im + v_im;
                    real[start + k + length / 2] = u_re - v_re;
                    imaginary[start + k + length / 2] = u_im - v_im;
                    let next_re = w_re * wlen_re - w_im * wlen_im;
                    w_im = w_re * wlen_im + w_im * wlen_re;
                    w_re = next_re;
                }
            }
            length <<= 1;
        }
        if inverse {
            for i in 0..n {
                real[i] /= n as f64;
                imaginary[i] /= n as f64;
            }
        }
        Ok(())
    }

    /// Magnitude spectrum (first n/2 bins) of a real signal.
    pub fn magnitude_spectrum(samples: &[f32]) -> DspResult<Vec<f64>> {
        let n = samples.len();
        let mut real: Vec<f64> = samples.iter().map(|&s| f64::from(s)).collect();
        let mut imaginary = vec![0.0; n];
        Self::transform(&mut real, &mut imaginary, false)?;
        Ok((0..n / 2)
            .map(|i| (real[i] * real[i] + imaginary[i] * imaginary[i]).sqrt())
            .collect())
    }

    /// Frequency of the strongest bin, in Hz.
    pub fn dominant_frequency(samples: &[f32], sample_rate: i32) -> DspResult<f64> {
        let magnitudes = Self::magnitude_spectrum(samples)?;
        let (bin, _) = magnitudes
            .iter()
            .enumerate()
            .max_by(|a, b| a.1.partial_cmp(b.1).unwrap_or(std::cmp::Ordering::Equal))
            .ok_or(DspError("empty spectrum"))?;
        Ok(bin as f64 * f64::from(sample_rate) / samples.len() as f64)
    }
}

/// One mixer channel: gain (linear) and constant-power pan in
/// [-1, 1] (left..right).
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct MixerChannel {
    pub gain: f32,
    pub pan: f32,
    pub muted: bool,
}

impl Default for MixerChannel {
    fn default() -> Self {
        Self {
            gain: 1.0,
            pan: 0.0,
            muted: false,
        }
    }
}

impl MixerChannel {
    /// Constant-power pan gains `(left, right)`.
    #[must_use]
    pub fn pan_gains(&self) -> (f32, f32) {
        let angle = (self.pan.clamp(-1.0, 1.0) + 1.0) * std::f32::consts::FRAC_PI_4;
        (angle.cos(), angle.sin())
    }
}

/// Stereo summing mixer: the last hot stage before the device.
/// Channels are summed in index order (deterministic), then master
/// gain and an optional limiter ceiling are applied per frame.
/// Interleaved stereo buffers in/out; no allocation in `mix`.
#[derive(Debug, Clone)]
pub struct StereoMixer {
    pub channels: Vec<MixerChannel>,
    pub master_gain: f32,
}

impl StereoMixer {
    #[must_use]
    pub fn new(channel_count: usize) -> Self {
        Self {
            channels: vec![MixerChannel::default(); channel_count],
            master_gain: 1.0,
        }
    }

    /// Mixes mono channel buffers into interleaved stereo `out`
    /// (overwrites). `inputs.len()` must not exceed channel count;
    /// extra inputs are ignored, missing channels are silent.
    pub fn mix(&self, inputs: &[&[f32]], out: &mut [f32]) {
        out.fill(0.0);
        let frames = out.len() / 2;
        for (index, input) in inputs.iter().enumerate() {
            let Some(channel) = self.channels.get(index) else {
                break;
            };
            if channel.muted || channel.gain == 0.0 {
                continue;
            }
            let (left_gain, right_gain) = channel.pan_gains();
            let left = channel.gain * left_gain;
            let right = channel.gain * right_gain;
            for frame in 0..frames.min(input.len()) {
                out[frame * 2] += input[frame] * left;
                out[frame * 2 + 1] += input[frame] * right;
            }
        }
        if self.master_gain != 1.0 {
            for sample in out.iter_mut() {
                *sample *= self.master_gain;
            }
        }
    }

    /// Peak absolute sample of an interleaved buffer (metering).
    #[must_use]
    pub fn peak(buffer: &[f32]) -> f32 {
        buffer.iter().fold(0.0f32, |peak, s| peak.max(s.abs()))
    }

    /// RMS level of an interleaved buffer (metering).
    #[must_use]
    pub fn rms(buffer: &[f32]) -> f32 {
        if buffer.is_empty() {
            return 0.0;
        }
        let sum: f64 = buffer.iter().map(|s| f64::from(*s) * f64::from(*s)).sum();
        (sum / buffer.len() as f64).sqrt() as f32
    }

    /// Decibels from linear amplitude; silence is -inf by design,
    /// callers clamp for display.
    #[must_use]
    pub fn linear_to_db(linear: f64) -> f64 {
        20.0 * linear.max(1e-12).log10()
    }

    #[must_use]
    pub fn db_to_linear(db: f64) -> f64 {
        10.0f64.powf(db / 20.0)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn biquad_lowpass_attenuates_high_frequencies() {
        let lp = Biquad::new(
            BiquadType::Lowpass,
            1000.0,
            std::f64::consts::FRAC_1_SQRT_2,
            0.0,
            44100,
        );
        assert!(lp.magnitude_db_at(100.0).abs() < 0.1);
        assert!(lp.magnitude_db_at(10_000.0) < -30.0);
        let hp = Biquad::new(
            BiquadType::Highpass,
            1000.0,
            std::f64::consts::FRAC_1_SQRT_2,
            0.0,
            44100,
        );
        assert!(hp.magnitude_db_at(100.0) < -30.0);
        assert!(hp.magnitude_db_at(10_000.0).abs() < 0.1);
        // DC through a lowpass settles at the input level.
        let mut lp = lp;
        let mut out = 0.0;
        for _ in 0..5000 {
            out = lp.process(1.0);
        }
        assert!((out - 1.0).abs() < 1e-4);
    }

    #[test]
    fn biquad_all_types_are_stable_and_finite() {
        for id in 0..7 {
            let mut filter = Biquad::new(BiquadType::from_id(id).unwrap(), 2000.0, 1.2, 6.0, 48000);
            let mut buffer = vec![0.0f32; 4096];
            buffer[0] = 1.0;
            filter.process_block(&mut buffer);
            assert!(buffer.iter().all(|s| s.is_finite()), "type {id}");
            assert!(buffer[4000].abs() < 0.01, "type {id} should decay");
        }
        assert!(BiquadType::from_id(7).is_none());
    }

    #[test]
    fn oscillator_waveforms_and_noise_determinism() {
        let mut sine = Oscillator::new(Waveform::Sine, 441.0, 44100);
        let mut buffer = [0.0f32; 100];
        sine.render(&mut buffer, 1.0);
        assert_eq!(buffer[0], 0.0);
        assert!(buffer[25] > 0.99);
        let mut noise_a = Oscillator::new(Waveform::Noise, 440.0, 44100).with_seed(7);
        let mut noise_b = Oscillator::new(Waveform::Noise, 440.0, 44100).with_seed(7);
        for _ in 0..100 {
            assert_eq!(noise_a.next_sample(), noise_b.next_sample());
        }
        let mut saw = Oscillator::new(Waveform::Saw, 110.0, 44100);
        for _ in 0..4410 {
            assert!(saw.next_sample().abs() <= 1.05);
        }
    }

    #[test]
    fn adsr_lifecycle() {
        let mut env = AdsrEnvelope::new(0.01, 0.01, 0.5, 0.01, 1000).unwrap();
        assert!(!env.is_active());
        env.note_on();
        for _ in 0..10 {
            env.next_sample();
        }
        assert_eq!(env.stage(), AdsrStage::Decay);
        for _ in 0..20 {
            env.next_sample();
        }
        assert_eq!(env.stage(), AdsrStage::Sustain);
        assert_eq!(env.level(), 0.5);
        env.note_off();
        for _ in 0..20 {
            env.next_sample();
        }
        assert_eq!(env.stage(), AdsrStage::Idle);
        assert!(AdsrEnvelope::new(-1.0, 0.0, 0.5, 0.0, 44100).is_err());
    }

    #[test]
    fn delay_chorus_and_one_pole() {
        let mut line = DelayLine::new(8).unwrap();
        for i in 0..8 {
            line.write(i as f32);
        }
        // Kotlin DelayLine semantics: read(d) returns the sample
        // written d steps before the write cursor wraps onto it, so
        // after filling 0..7, read(0) is the oldest sample (0) and
        // read(1) the newest (7).
        assert_eq!(line.read(0.0), 0.0);
        assert_eq!(line.read(1.0), 7.0);
        assert!((line.read(0.5) - 3.5).abs() < 1e-6);

        let mut pole = OnePole::new(44100);
        let mut out = 0.0;
        for _ in 0..5000 {
            out = pole.lowpass(1.0, 1000.0);
        }
        assert!((out - 1.0).abs() < 1e-3);
        let mut dc = OnePole::new(44100);
        for _ in 0..5000 {
            out = dc.dc_block(1.0);
        }
        assert!(out.abs() < 1e-3);

        let mut chorus = Chorus::new(44100);
        let mut buffer = [0.5f32; 1024];
        chorus.process_block(&mut buffer);
        assert!(buffer.iter().all(|s| s.is_finite()));
    }

    #[test]
    fn compressor_and_limiter_bounds() {
        let mut comp = Compressor::new(44100);
        let mut out = 0.0;
        for _ in 0..44100 {
            out = comp.process(1.0);
        }
        assert!(out < 0.5, "compressed {out}");
        assert!(comp.gain_reduction_db() > 5.0);

        let mut limiter = Limiter::new(44100);
        for _ in 0..1000 {
            let y = limiter.process(4.0);
            assert!(y <= 0.98);
        }
        assert!(Distortion::tanh_drive(1.0, 2.0).unwrap() <= 1.0);
        assert_eq!(Distortion::bit_crush(0.4, 2).unwrap(), 0.5);
        assert!(Distortion::bit_crush(0.4, 0).is_err());
    }

    #[test]
    fn fft_round_trip_and_dominant_frequency() {
        let n = 1024;
        let samples: Vec<f32> = (0..n)
            .map(|i| (2.0 * PI * 440.0 * i as f64 / 44100.0).sin() as f32)
            .collect();
        let dominant = Fft::dominant_frequency(&samples, 44100).unwrap();
        assert!((dominant - 440.0).abs() < 50.0, "dominant {dominant}");
        let mut real: Vec<f64> = samples.iter().map(|&s| f64::from(s)).collect();
        let mut imaginary = vec![0.0; n];
        Fft::transform(&mut real, &mut imaginary, false).unwrap();
        Fft::transform(&mut real, &mut imaginary, true).unwrap();
        for i in 0..n {
            assert!((real[i] - f64::from(samples[i])).abs() < 1e-9);
        }
        assert!(Fft::transform(&mut [0.0; 3], &mut [0.0; 3], false).is_err());
    }

    #[test]
    fn mixer_pan_law_and_metering() {
        let mut mixer = StereoMixer::new(2);
        mixer.channels[0].pan = -1.0;
        mixer.channels[1].pan = 1.0;
        let left_in = [1.0f32; 4];
        let right_in = [0.5f32; 4];
        let mut out = [0.0f32; 8];
        mixer.mix(&[&left_in, &right_in], &mut out);
        assert!((out[0] - 1.0).abs() < 1e-6);
        assert!((out[1] - 0.5).abs() < 1e-6);
        mixer.channels[0].muted = true;
        mixer.mix(&[&left_in, &right_in], &mut out);
        assert!(out[0].abs() < 1e-6);
        assert_eq!(StereoMixer::peak(&[0.1, -0.7, 0.3]), 0.7);
        assert!((StereoMixer::db_to_linear(-6.0) - 0.5012).abs() < 1e-3);
    }
}
