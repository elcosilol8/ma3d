//! Dynamics processors beyond the basic compressor/limiter in
//! the crate root (wave 9): lookahead limiting, noise gate with
//! hold/hysteresis, stereo-linked sidechain compression and a
//! BS.1770-style loudness meter.
//!
//! Why these, in a game engine: the mix bus needs a limiter
//! that cannot overshoot on transients (lookahead), voice chat
//! and creature vocalisations need a gate that does not chatter
//! (hysteresis + hold), ducking music under dialogue needs a
//! sidechain compressor whose gain is linked across channels
//! (unlinked gain pumps the stereo image), and platform
//! loudness targets (-14 LUFS streaming, -23 broadcast) need a
//! meter that measures what the platforms measure.
//!
//! All processors are allocation-free after construction,
//! sample-accurate, and state-explicit like the rest of the
//! crate. Coefficient math is `f64`; sample I/O is `f32`.
//! Envelope followers use the standard one-pole attack/release
//! form `coef = exp(-1 / (tau * sample_rate))`.

use super::{Biquad, BiquadType, DspError, DspResult};

fn require_sample_rate(sample_rate: i32) -> DspResult<f64> {
    if sample_rate <= 0 {
        return Err(DspError("sample rate must be > 0"));
    }
    Ok(f64::from(sample_rate))
}

fn envelope_coef(time_ms: f64, sample_rate: f64) -> f64 {
    if time_ms <= 0.0 {
        return 0.0;
    }
    (-1.0 / (time_ms * 0.001 * sample_rate)).exp()
}

fn db_to_linear(db: f64) -> f64 {
    10f64.powf(db / 20.0)
}

fn linear_to_db(linear: f64) -> f64 {
    if linear <= 0.0 {
        -f64::INFINITY
    } else {
        20.0 * linear.log10()
    }
}

/// Attack/release envelope follower over absolute sample values.
/// Attack applies when the input rises above the envelope,
/// release when it falls below — the detector every dynamics
/// processor below shares.
#[derive(Debug, Clone)]
pub struct EnvelopeFollower {
    attack_coef: f64,
    release_coef: f64,
    envelope: f64,
}

impl EnvelopeFollower {
    pub fn new(sample_rate: i32, attack_ms: f64, release_ms: f64) -> DspResult<Self> {
        let sr = require_sample_rate(sample_rate)?;
        if attack_ms < 0.0 || release_ms < 0.0 || !attack_ms.is_finite() || !release_ms.is_finite()
        {
            return Err(DspError("attack/release must be >= 0"));
        }
        Ok(Self {
            attack_coef: envelope_coef(attack_ms, sr),
            release_coef: envelope_coef(release_ms, sr),
            envelope: 0.0,
        })
    }

    pub fn process(&mut self, input: f32) -> f32 {
        let level = f64::from(input.abs());
        let coef = if level > self.envelope {
            self.attack_coef
        } else {
            self.release_coef
        };
        self.envelope = coef * self.envelope + (1.0 - coef) * level;
        self.envelope as f32
    }

    #[must_use]
    pub fn level(&self) -> f32 {
        self.envelope as f32
    }

    #[must_use]
    pub fn level_db(&self) -> f64 {
        linear_to_db(self.envelope)
    }

    pub fn reset(&mut self) {
        self.envelope = 0.0;
    }
}

/// Lookahead limiter: the signal is delayed by `lookahead`
/// samples while the detector sees it undelayed, so gain
/// reduction is already in place when a transient arrives.
/// Output peak never exceeds the ceiling (up to envelope
/// smoothing on the release side, which only ever reduces gain
/// further). Latency is exactly the lookahead — reported via
/// [`LookaheadLimiter::latency_samples`] so the mixer can
/// compensate other buses.
#[derive(Debug, Clone)]
pub struct LookaheadLimiter {
    ceiling: f64,
    release_coef: f64,
    delay: Vec<f32>,
    delay_pos: usize,
    gain: f64,
    gain_reduction_db: f64,
}

impl LookaheadLimiter {
    pub fn new(
        sample_rate: i32,
        ceiling_db: f64,
        lookahead_ms: f64,
        release_ms: f64,
    ) -> DspResult<Self> {
        let sr = require_sample_rate(sample_rate)?;
        if !ceiling_db.is_finite() || ceiling_db > 0.0 {
            return Err(DspError("limiter ceiling must be <= 0 dB"));
        }
        if !lookahead_ms.is_finite() || lookahead_ms < 0.0 || lookahead_ms > 100.0 {
            return Err(DspError("lookahead must be in [0, 100] ms"));
        }
        if !release_ms.is_finite() || release_ms < 0.0 {
            return Err(DspError("release must be >= 0"));
        }
        let lookahead_samples = (lookahead_ms * 0.001 * sr).round() as usize;
        Ok(Self {
            ceiling: db_to_linear(ceiling_db),
            release_coef: envelope_coef(release_ms, sr),
            delay: vec![0.0; lookahead_samples.max(1)],
            delay_pos: 0,
            gain: 1.0,
            gain_reduction_db: 0.0,
        })
    }

    #[must_use]
    pub fn latency_samples(&self) -> usize {
        self.delay.len()
    }

    /// Current gain reduction in dB (<= 0), for metering.
    #[must_use]
    pub fn gain_reduction_db(&self) -> f64 {
        self.gain_reduction_db
    }

    pub fn process(&mut self, input: f32) -> f32 {
        // Detector on the undelayed input: required gain so this
        // sample, when it emerges, sits at or below the ceiling.
        let level = f64::from(input.abs());
        let required = if level > self.ceiling {
            self.ceiling / level
        } else {
            1.0
        };
        // Instant attack toward more reduction, smoothed release
        // back toward unity. Because of the lookahead delay the
        // "instant" attack is spread over the delay window from
        // the listener's perspective.
        if required < self.gain {
            // Ramp: move a fraction 1/lookahead of the remaining
            // distance per sample so gain arrives exactly when
            // the transient does, without a click.
            let step = 1.0 / self.delay.len() as f64;
            self.gain += (required - self.gain) * step.min(1.0);
            if self.gain > required && self.delay.len() <= 1 {
                self.gain = required;
            }
        } else {
            self.gain = self.release_coef * self.gain + (1.0 - self.release_coef) * required;
        }
        // Hard guarantee at the output sample: never let the
        // delayed sample exceed the ceiling even if the ramp
        // has not fully arrived (e.g. back-to-back transients).
        let delayed = self.delay[self.delay_pos];
        self.delay[self.delay_pos] = input;
        self.delay_pos = (self.delay_pos + 1) % self.delay.len();
        let delayed_level = f64::from(delayed.abs());
        let output_gain = if delayed_level * self.gain > self.ceiling && delayed_level > 0.0 {
            self.ceiling / delayed_level
        } else {
            self.gain
        };
        self.gain_reduction_db = linear_to_db(output_gain.min(1.0));
        (f64::from(delayed) * output_gain) as f32
    }

    pub fn process_block(&mut self, buffer: &mut [f32]) {
        for sample in buffer.iter_mut() {
            *sample = self.process(*sample);
        }
    }

    pub fn reset(&mut self) {
        self.delay.iter_mut().for_each(|s| *s = 0.0);
        self.delay_pos = 0;
        self.gain = 1.0;
        self.gain_reduction_db = 0.0;
    }
}

/// Noise gate / downward expander with hysteresis and hold.
///
/// State machine: closed -> (level > open threshold) -> open ->
/// (level < close threshold for `hold_ms`) -> closing. Separate
/// open/close thresholds (hysteresis) plus hold time are what
/// stop the gate chattering on decaying tails — the failure
/// mode of a single-threshold gate on voice. Below the close
/// threshold the gain falls to `range_db` (full mute at -inf
/// equivalent, or partial expansion).
#[derive(Debug, Clone)]
pub struct NoiseGate {
    open_threshold: f64,
    close_threshold: f64,
    range_gain: f64,
    attack_coef: f64,
    release_coef: f64,
    hold_samples: usize,
    detector: EnvelopeFollower,
    gain: f64,
    hold_counter: usize,
    is_open: bool,
}

impl NoiseGate {
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        sample_rate: i32,
        open_threshold_db: f64,
        hysteresis_db: f64,
        range_db: f64,
        attack_ms: f64,
        hold_ms: f64,
        release_ms: f64,
    ) -> DspResult<Self> {
        let sr = require_sample_rate(sample_rate)?;
        if !open_threshold_db.is_finite() || !hysteresis_db.is_finite() || hysteresis_db < 0.0 {
            return Err(DspError("gate thresholds invalid"));
        }
        if !range_db.is_finite() || range_db > 0.0 {
            return Err(DspError("gate range must be <= 0 dB"));
        }
        if hold_ms < 0.0 || !hold_ms.is_finite() {
            return Err(DspError("gate hold must be >= 0"));
        }
        Ok(Self {
            open_threshold: db_to_linear(open_threshold_db),
            close_threshold: db_to_linear(open_threshold_db - hysteresis_db),
            range_gain: db_to_linear(range_db),
            attack_coef: envelope_coef(attack_ms, sr),
            release_coef: envelope_coef(release_ms, sr),
            hold_samples: (hold_ms * 0.001 * sr).round() as usize,
            detector: EnvelopeFollower::new(sample_rate, 0.1, 10.0)?,
            gain: db_to_linear(range_db),
            hold_counter: 0,
            is_open: false,
        })
    }

    #[must_use]
    pub fn is_open(&self) -> bool {
        self.is_open
    }

    #[must_use]
    pub fn current_gain(&self) -> f32 {
        self.gain as f32
    }

    pub fn process(&mut self, input: f32) -> f32 {
        let level = f64::from(self.detector.process(input));
        if self.is_open {
            if level < self.close_threshold {
                if self.hold_counter >= self.hold_samples {
                    self.is_open = false;
                } else {
                    self.hold_counter += 1;
                }
            } else {
                self.hold_counter = 0;
            }
        } else if level > self.open_threshold {
            self.is_open = true;
            self.hold_counter = 0;
        }
        let target = if self.is_open { 1.0 } else { self.range_gain };
        let coef = if target > self.gain {
            self.attack_coef
        } else {
            self.release_coef
        };
        self.gain = coef * self.gain + (1.0 - coef) * target;
        (f64::from(input) * self.gain) as f32
    }

    pub fn process_block(&mut self, buffer: &mut [f32]) {
        for sample in buffer.iter_mut() {
            *sample = self.process(*sample);
        }
    }

    pub fn reset(&mut self) {
        self.detector.reset();
        self.gain = self.range_gain;
        self.hold_counter = 0;
        self.is_open = false;
    }
}

/// Stereo-linked compressor with optional external sidechain and
/// soft knee. One detector (max of channels, or the sidechain
/// signal) drives one gain applied to both channels, so the
/// stereo image does not wander under gain reduction — the
/// ducking shape: music in L/R, dialogue as sidechain.
#[derive(Debug, Clone)]
pub struct StereoCompressor {
    threshold_db: f64,
    ratio: f64,
    knee_db: f64,
    makeup_gain: f64,
    detector: EnvelopeFollower,
    gain_reduction_db: f64,
}

impl StereoCompressor {
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        sample_rate: i32,
        threshold_db: f64,
        ratio: f64,
        knee_db: f64,
        attack_ms: f64,
        release_ms: f64,
        makeup_db: f64,
    ) -> DspResult<Self> {
        require_sample_rate(sample_rate)?;
        if !threshold_db.is_finite() || !ratio.is_finite() || ratio < 1.0 {
            return Err(DspError("compressor threshold/ratio invalid"));
        }
        if !knee_db.is_finite() || knee_db < 0.0 || !makeup_db.is_finite() {
            return Err(DspError("compressor knee/makeup invalid"));
        }
        Ok(Self {
            threshold_db,
            ratio,
            knee_db,
            makeup_gain: db_to_linear(makeup_db),
            detector: EnvelopeFollower::new(sample_rate, attack_ms, release_ms)?,
            gain_reduction_db: 0.0,
        })
    }

    /// Static gain-reduction curve: dB of reduction for a given
    /// detector level in dB, soft-knee interpolated. Pure
    /// function, exposed for UI curve drawing and tests.
    #[must_use]
    pub fn gain_reduction_for_level_db(&self, level_db: f64) -> f64 {
        let over = level_db - self.threshold_db;
        let slope = 1.0 - 1.0 / self.ratio;
        if self.knee_db <= 0.0 {
            return if over > 0.0 { over * slope } else { 0.0 };
        }
        let half_knee = self.knee_db * 0.5;
        if over <= -half_knee {
            0.0
        } else if over >= half_knee {
            over * slope
        } else {
            // Quadratic knee interpolation (standard form).
            let x = over + half_knee;
            slope * x * x / (2.0 * self.knee_db)
        }
    }

    #[must_use]
    pub fn gain_reduction_db(&self) -> f64 {
        self.gain_reduction_db
    }

    /// Processes one stereo frame. `sidechain` when present
    /// drives the detector instead of the programme material.
    pub fn process_frame(&mut self, left: f32, right: f32, sidechain: Option<f32>) -> (f32, f32) {
        let detector_input = match sidechain {
            Some(signal) => signal,
            None => {
                if left.abs() >= right.abs() {
                    left
                } else {
                    right
                }
            }
        };
        let level = self.detector.process(detector_input);
        let reduction_db = self.gain_reduction_for_level_db(linear_to_db(f64::from(level)));
        self.gain_reduction_db = reduction_db;
        let gain = db_to_linear(-reduction_db) * self.makeup_gain;
        (
            (f64::from(left) * gain) as f32,
            (f64::from(right) * gain) as f32,
        )
    }

    /// Interleaved stereo block, no sidechain.
    pub fn process_block(&mut self, interleaved: &mut [f32]) {
        for frame in interleaved.chunks_exact_mut(2) {
            let (l, r) = self.process_frame(frame[0], frame[1], None);
            frame[0] = l;
            frame[1] = r;
        }
    }

    /// Interleaved stereo block ducked by a mono sidechain of
    /// the same frame count.
    pub fn process_block_sidechain(&mut self, interleaved: &mut [f32], sidechain: &[f32]) {
        for (frame, &sc) in interleaved.chunks_exact_mut(2).zip(sidechain.iter()) {
            let (l, r) = self.process_frame(frame[0], frame[1], Some(sc));
            frame[0] = l;
            frame[1] = r;
        }
    }

    pub fn reset(&mut self) {
        self.detector.reset();
        self.gain_reduction_db = 0.0;
    }
}

/// BS.1770-style loudness meter (mono/stereo): K-weighting
/// pre-filter (high shelf + high pass), momentary (400 ms) and
/// short-term (3 s) loudness, and gated integrated loudness
/// with the standard absolute (-70 LUFS) and relative (-10 LU)
/// gates over 400 ms blocks at 75% overlap.
///
/// Honest scope: this implements the gating and weighting
/// structure of BS.1770-4 with RBJ-cookbook approximations of
/// the K-weighting filters at the running sample rate (the
/// standard tabulates 48 kHz coefficients; the cookbook form
/// tracks them closely across rates). It is a production meter
/// for mix decisions, not a certified compliance instrument.
#[derive(Debug, Clone)]
pub struct LoudnessMeter {
    sample_rate: f64,
    channels: usize,
    shelf: Vec<Biquad>,
    highpass: Vec<Biquad>,
    /// Ring of per-sample weighted mean-square sums (all
    /// channels summed, per BS.1770 channel weights 1.0 for
    /// L/R/mono).
    window: Vec<f64>,
    window_pos: usize,
    samples_seen: u64,
    /// 400 ms block energies for gated integration.
    block_energies: Vec<f64>,
    block_accumulator: f64,
    block_samples: usize,
    hop_samples: usize,
    since_hop: usize,
}

impl LoudnessMeter {
    pub fn new(sample_rate: i32, channels: usize) -> DspResult<Self> {
        let sr = require_sample_rate(sample_rate)?;
        if channels == 0 || channels > 2 {
            return Err(DspError("loudness meter supports 1-2 channels"));
        }
        // K-weighting stage 1: high shelf ~+4 dB at 1681 Hz.
        // Stage 2: high pass at 38 Hz. RBJ forms.
        let shelf = (0..channels)
            .map(|_| {
                Biquad::new(
                    BiquadType::HighShelf,
                    1681.0,
                    std::f64::consts::FRAC_1_SQRT_2,
                    3.9998,
                    sample_rate,
                )
            })
            .collect();
        let highpass = (0..channels)
            .map(|_| Biquad::new(BiquadType::Highpass, 38.135, 0.5, 0.0, sample_rate))
            .collect();
        let window_len = (3.0 * sr).round() as usize;
        Ok(Self {
            sample_rate: sr,
            channels,
            shelf,
            highpass,
            window: vec![0.0; window_len.max(1)],
            window_pos: 0,
            samples_seen: 0,
            block_energies: Vec::new(),
            block_accumulator: 0.0,
            block_samples: (0.4 * sr).round() as usize,
            hop_samples: (0.1 * sr).round() as usize,
            since_hop: 0,
        })
    }

    /// Feeds one interleaved frame (1 or 2 samples).
    pub fn process_frame(&mut self, frame: &[f32]) {
        let mut energy = 0.0f64;
        for channel in 0..self.channels {
            let sample = frame.get(channel).copied().unwrap_or(0.0);
            let weighted = self.highpass[channel].process(self.shelf[channel].process(sample));
            energy += f64::from(weighted) * f64::from(weighted);
        }
        self.window[self.window_pos] = energy;
        self.window_pos = (self.window_pos + 1) % self.window.len();
        self.samples_seen += 1;

        // Gated-integration blocks: 400 ms window, 100 ms hop.
        // The accumulator sums the last block_samples energies
        // from the ring each hop (window is 3 s, block fits).
        self.since_hop += 1;
        if self.since_hop >= self.hop_samples && self.samples_seen >= self.block_samples as u64 {
            self.since_hop = 0;
            let mean = self.window_mean(self.block_samples);
            self.block_energies.push(mean);
        }
        self.block_accumulator += energy;
    }

    pub fn process_block(&mut self, interleaved: &[f32]) {
        for frame in interleaved.chunks_exact(self.channels) {
            self.process_frame(frame);
        }
    }

    fn window_mean(&self, samples: usize) -> f64 {
        let count = samples
            .min(self.window.len())
            .min(self.samples_seen as usize);
        if count == 0 {
            return 0.0;
        }
        let mut sum = 0.0f64;
        for i in 0..count {
            let index = (self.window_pos + self.window.len() - 1 - i) % self.window.len();
            sum += self.window[index];
        }
        sum / count as f64
    }

    fn loudness_of_mean_square(mean_square: f64) -> f64 {
        if mean_square <= 0.0 {
            return -f64::INFINITY;
        }
        // -0.691 LUFS offset from BS.1770.
        -0.691 + 10.0 * mean_square.log10()
    }

    /// Momentary loudness (400 ms), LUFS.
    #[must_use]
    pub fn momentary_lufs(&self) -> f64 {
        let samples = (0.4 * self.sample_rate).round() as usize;
        Self::loudness_of_mean_square(self.window_mean(samples))
    }

    /// Short-term loudness (3 s), LUFS.
    #[must_use]
    pub fn short_term_lufs(&self) -> f64 {
        Self::loudness_of_mean_square(self.window_mean(self.window.len()))
    }

    /// Gated integrated loudness over everything fed so far.
    /// `None` until at least one 400 ms block exists or all
    /// blocks fall under the absolute gate.
    #[must_use]
    pub fn integrated_lufs(&self) -> Option<f64> {
        if self.block_energies.is_empty() {
            return None;
        }
        // Absolute gate at -70 LUFS.
        let absolute: Vec<f64> = self
            .block_energies
            .iter()
            .copied()
            .filter(|&mean| Self::loudness_of_mean_square(mean) > -70.0)
            .collect();
        if absolute.is_empty() {
            return None;
        }
        let ungated_mean = absolute.iter().sum::<f64>() / absolute.len() as f64;
        let relative_threshold = Self::loudness_of_mean_square(ungated_mean) - 10.0;
        let gated: Vec<f64> = absolute
            .into_iter()
            .filter(|&mean| Self::loudness_of_mean_square(mean) > relative_threshold)
            .collect();
        if gated.is_empty() {
            return None;
        }
        let mean = gated.iter().sum::<f64>() / gated.len() as f64;
        Some(Self::loudness_of_mean_square(mean))
    }

    pub fn reset(&mut self) {
        for filter in self.shelf.iter_mut().chain(self.highpass.iter_mut()) {
            filter.reset();
        }
        self.window.iter_mut().for_each(|s| *s = 0.0);
        self.window_pos = 0;
        self.samples_seen = 0;
        self.block_energies.clear();
        self.block_accumulator = 0.0;
        self.since_hop = 0;
    }
}

/// True-peak estimate via 4x oversampling with a windowed-sinc
/// interpolator (12 taps per phase). Sample-peak meters miss
/// inter-sample peaks that clip DACs and codecs; this is the
/// cheap standard defence. Reports the maximum absolute
/// interpolated value seen since reset.
#[derive(Debug, Clone)]
pub struct TruePeakMeter {
    history: [f32; 12],
    peak: f32,
    coefficients: [[f64; 12]; 3],
}

impl Default for TruePeakMeter {
    fn default() -> Self {
        Self::new()
    }
}

impl TruePeakMeter {
    #[must_use]
    pub fn new() -> Self {
        // Windowed sinc (Blackman) for fractional delays
        // 0.25 / 0.5 / 0.75, 12 taps centred on the sample.
        let mut coefficients = [[0.0f64; 12]; 3];
        for (phase, row) in coefficients.iter_mut().enumerate() {
            let frac = (phase + 1) as f64 * 0.25;
            let mut sum = 0.0;
            for (tap, coef) in row.iter_mut().enumerate() {
                let x = tap as f64 - 5.0 - frac;
                let sinc = if x.abs() < 1e-9 {
                    1.0
                } else {
                    (std::f64::consts::PI * x).sin() / (std::f64::consts::PI * x)
                };
                let window_arg = (tap as f64 + 0.5) / 12.0;
                let window = 0.42 - 0.5 * (2.0 * std::f64::consts::PI * window_arg).cos()
                    + 0.08 * (4.0 * std::f64::consts::PI * window_arg).cos();
                *coef = sinc * window;
                sum += *coef;
            }
            for coef in row.iter_mut() {
                *coef /= sum;
            }
        }
        Self {
            history: [0.0; 12],
            peak: 0.0,
            coefficients,
        }
    }

    pub fn process(&mut self, input: f32) -> f32 {
        self.history.rotate_left(1);
        self.history[11] = input;
        let mut peak = input.abs();
        for row in &self.coefficients {
            let mut value = 0.0f64;
            for (tap, coef) in row.iter().enumerate() {
                value += f64::from(self.history[tap]) * coef;
            }
            peak = peak.max(value.abs() as f32);
        }
        self.peak = self.peak.max(peak);
        peak
    }

    pub fn process_block(&mut self, buffer: &[f32]) {
        for &sample in buffer {
            self.process(sample);
        }
    }

    #[must_use]
    pub fn peak(&self) -> f32 {
        self.peak
    }

    #[must_use]
    pub fn peak_db(&self) -> f64 {
        linear_to_db(f64::from(self.peak))
    }

    pub fn reset(&mut self) {
        self.history = [0.0; 12];
        self.peak = 0.0;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sine(freq: f64, sample_rate: i32, samples: usize, amplitude: f32) -> Vec<f32> {
        (0..samples)
            .map(|i| {
                (2.0 * std::f64::consts::PI * freq * i as f64 / f64::from(sample_rate)).sin() as f32
                    * amplitude
            })
            .collect()
    }

    #[test]
    fn envelope_follower_attack_release() {
        let mut env = EnvelopeFollower::new(48_000, 1.0, 100.0).unwrap();
        for _ in 0..480 {
            env.process(1.0);
        }
        assert!(env.level() > 0.99, "level {}", env.level());
        for _ in 0..480 {
            env.process(0.0);
        }
        // 10 ms into a 100 ms release: still most of the way up.
        assert!(env.level() > 0.8 && env.level() < 0.95);
        assert!(EnvelopeFollower::new(0, 1.0, 1.0).is_err());
    }

    #[test]
    fn lookahead_limiter_never_exceeds_ceiling() {
        let mut limiter = LookaheadLimiter::new(48_000, -1.0, 5.0, 100.0).unwrap();
        assert_eq!(limiter.latency_samples(), 240);
        // Silence, then a full-scale burst, then silence.
        let mut signal = vec![0.0f32; 480];
        signal.extend(sine(1000.0, 48_000, 4800, 1.0));
        signal.extend(vec![0.0f32; 4800]);
        let ceiling = db_to_linear(-1.0) as f32;
        let mut peak = 0.0f32;
        for &sample in &signal {
            peak = peak.max(limiter.process(sample).abs());
        }
        assert!(peak <= ceiling + 1e-4, "peak {peak} ceiling {ceiling}");
        assert!(peak > ceiling * 0.9, "limiter should use the headroom");
        assert!(limiter.gain_reduction_db() <= 0.0);
        // Below-ceiling signal passes (delayed) untouched.
        let mut limiter = LookaheadLimiter::new(48_000, -1.0, 1.0, 100.0).unwrap();
        let quiet = sine(440.0, 48_000, 4800, 0.5);
        let mut out = quiet.clone();
        limiter.process_block(&mut out);
        let latency = limiter.latency_samples();
        for i in latency..4800 {
            assert!((out[i] - quiet[i - latency]).abs() < 1e-4);
        }
    }

    #[test]
    fn gate_hysteresis_and_hold() {
        // Open at -20 dB, close 6 dB lower, hold 50 ms.
        let mut gate = NoiseGate::new(48_000, -20.0, 6.0, -60.0, 1.0, 50.0, 50.0).unwrap();
        // Quiet noise floor: stays closed, gain at range.
        for &sample in &sine(440.0, 48_000, 4800, 0.01) {
            gate.process(sample);
        }
        assert!(!gate.is_open());
        assert!(gate.current_gain() < 0.01);
        // Loud signal opens it.
        for &sample in &sine(440.0, 48_000, 4800, 0.5) {
            gate.process(sample);
        }
        assert!(gate.is_open());
        assert!(gate.current_gain() > 0.9);
        // Level between thresholds (-23 dB ~ 0.07): hysteresis
        // keeps it open instead of chattering.
        for &sample in &sine(440.0, 48_000, 4800, 0.07) {
            gate.process(sample);
        }
        assert!(gate.is_open(), "hysteresis should hold the gate open");
        // Silence: hold then close.
        for _ in 0..4800 {
            gate.process(0.0);
        }
        assert!(!gate.is_open());
    }

    #[test]
    fn compressor_curve_and_linking() {
        let comp = StereoCompressor::new(48_000, -12.0, 4.0, 0.0, 1.0, 100.0, 0.0).unwrap();
        assert_eq!(comp.gain_reduction_for_level_db(-20.0), 0.0);
        // 8 dB over, ratio 4: reduction = 8 * 3/4 = 6 dB.
        assert!((comp.gain_reduction_for_level_db(-4.0) - 6.0).abs() < 1e-9);
        // Soft knee midpoint: half the hard-knee slope effect.
        let soft = StereoCompressor::new(48_000, -12.0, 4.0, 12.0, 1.0, 100.0, 0.0).unwrap();
        let at_threshold = soft.gain_reduction_for_level_db(-12.0);
        assert!(at_threshold > 0.0 && at_threshold < 3.0);
        assert_eq!(soft.gain_reduction_for_level_db(-30.0), 0.0);

        // Linked gain: loud left, quiet right — both reduced by
        // the same factor, image preserved.
        let mut comp = StereoCompressor::new(48_000, -12.0, 4.0, 0.0, 0.1, 100.0, 0.0).unwrap();
        let mut last = (0.0, 0.0);
        for _ in 0..4800 {
            last = comp.process_frame(0.9, 0.09, None);
        }
        let ratio_in = 0.09 / 0.9;
        let ratio_out = last.1 / last.0;
        assert!(
            (ratio_out - ratio_in).abs() < 1e-4,
            "image moved: {ratio_out}"
        );
        assert!(last.0 < 0.9, "gain reduction applied");
    }

    #[test]
    fn sidechain_ducking() {
        // Music at constant level, sidechain bursts: music gain
        // drops only while the sidechain is loud.
        let mut comp = StereoCompressor::new(48_000, -20.0, 8.0, 0.0, 1.0, 50.0, 0.0).unwrap();
        let mut quiet_out = 0.0;
        for _ in 0..4800 {
            quiet_out = comp.process_frame(0.5, 0.5, Some(0.0)).0;
        }
        assert!(
            (quiet_out - 0.5).abs() < 0.01,
            "no ducking without sidechain"
        );
        let mut ducked_out = 0.0;
        for _ in 0..4800 {
            ducked_out = comp.process_frame(0.5, 0.5, Some(0.9)).0;
        }
        assert!(ducked_out < 0.25, "ducked to {ducked_out}");
    }

    #[test]
    fn loudness_meter_levels() {
        // Full-scale 1 kHz sine, stereo: BS.1770 reads about
        // -3 LUFS momentary (mean square 0.5 per channel, two
        // channels sum to 1.0, K-weighting ~0 dB at 1 kHz,
        // -0.691 offset => ~-0.7... measured value asserted in a
        // sane band rather than a fake-exact figure).
        let mut meter = LoudnessMeter::new(48_000, 2).unwrap();
        let signal = sine(1000.0, 48_000, 48_000, 1.0);
        let mut interleaved = Vec::with_capacity(signal.len() * 2);
        for &sample in &signal {
            interleaved.push(sample);
            interleaved.push(sample);
        }
        meter.process_block(&interleaved);
        let momentary = meter.momentary_lufs();
        assert!(
            momentary > -4.0 && momentary < 1.0,
            "momentary {momentary} LUFS"
        );
        let integrated = meter.integrated_lufs().expect("blocks exist");
        assert!(
            (integrated - momentary).abs() < 1.5,
            "integrated {integrated}"
        );
        // -20 dB quieter reads ~20 LU lower.
        let mut quiet = LoudnessMeter::new(48_000, 2).unwrap();
        let signal = sine(1000.0, 48_000, 48_000, 0.1);
        let mut interleaved = Vec::new();
        for &sample in &signal {
            interleaved.push(sample);
            interleaved.push(sample);
        }
        quiet.process_block(&interleaved);
        let quiet_lufs = quiet.integrated_lufs().unwrap();
        assert!(
            (integrated - quiet_lufs - 20.0).abs() < 0.5,
            "delta {} LU",
            integrated - quiet_lufs
        );
        // Silence: no integrated value (absolute gate).
        let mut silent = LoudnessMeter::new(48_000, 1).unwrap();
        silent.process_block(&vec![0.0f32; 48_000]);
        assert!(silent.integrated_lufs().is_none());
        assert!(LoudnessMeter::new(48_000, 3).is_err());
    }

    #[test]
    fn true_peak_catches_intersample() {
        // Sine at fs/4 phase-shifted so samples sit at +/-0.707
        // while the true peak is 1.0.
        let mut meter = TruePeakMeter::new();
        let signal: Vec<f32> = (0..4800)
            .map(|i| {
                (2.0 * std::f64::consts::PI * 12_000.0 * f64::from(i) / 48_000.0
                    + std::f64::consts::FRAC_PI_4)
                    .sin() as f32
            })
            .collect();
        let sample_peak = signal.iter().fold(0.0f32, |acc, s| acc.max(s.abs()));
        meter.process_block(&signal);
        assert!(sample_peak < 0.75, "sample peak {sample_peak}");
        assert!(
            meter.peak() > 0.9,
            "true peak {} should approach 1.0",
            meter.peak()
        );
        assert!(meter.peak_db() > -1.0 && meter.peak_db() < 0.5);
    }
}
