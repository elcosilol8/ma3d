//! Schroeder/Freeverb-style algorithmic reverb: eight parallel
//! damped comb filters per channel feeding four series allpass
//! diffusers, with stereo spread.
//!
//! This is the classic Freeverb topology (Jezar), retuned here from
//! first principles: comb delay lengths are mutually prime-ish at
//! 44.1 kHz and scaled by sample rate, feedback is derived from the
//! requested RT60 (time for the tail to decay 60 dB) instead of a
//! magic constant, and damping is a one-pole lowpass in each comb
//! loop. Allocation happens only at construction; `process` is
//! allocation-free for the audio callback.
//!
//! Determinism: pure `f32` sample math in fixed order; same input
//! and parameters give the same tail on every platform (no
//! transcendentals in the sample loop).

use super::{DspError, DspResult};

/// Comb delay lengths at 44.1 kHz (Freeverb tuning), samples.
const COMB_TUNINGS_44K: [usize; 8] = [1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617];
/// Allpass delay lengths at 44.1 kHz, samples.
const ALLPASS_TUNINGS_44K: [usize; 4] = [556, 441, 341, 225];
/// Stereo spread: right-channel delays are offset by this many
/// samples at 44.1 kHz so the two tails decorrelate.
const STEREO_SPREAD_44K: usize = 23;
const ALLPASS_FEEDBACK: f32 = 0.5;

#[derive(Debug, Clone)]
struct CombFilter {
    buffer: Vec<f32>,
    index: usize,
    feedback: f32,
    damp1: f32,
    damp2: f32,
    filter_state: f32,
}

impl CombFilter {
    fn new(length: usize) -> Self {
        Self {
            buffer: vec![0.0; length.max(1)],
            index: 0,
            feedback: 0.84,
            damp1: 0.2,
            damp2: 0.8,
            filter_state: 0.0,
        }
    }

    #[inline]
    fn process(&mut self, input: f32) -> f32 {
        let output = self.buffer[self.index];
        // One-pole lowpass in the feedback path: high frequencies
        // decay faster than lows, like a real room.
        self.filter_state = output * self.damp2 + self.filter_state * self.damp1;
        self.buffer[self.index] = input + self.filter_state * self.feedback;
        self.index += 1;
        if self.index >= self.buffer.len() {
            self.index = 0;
        }
        output
    }

    fn reset(&mut self) {
        self.buffer.fill(0.0);
        self.index = 0;
        self.filter_state = 0.0;
    }
}

#[derive(Debug, Clone)]
struct AllpassFilter {
    buffer: Vec<f32>,
    index: usize,
}

impl AllpassFilter {
    fn new(length: usize) -> Self {
        Self {
            buffer: vec![0.0; length.max(1)],
            index: 0,
        }
    }

    #[inline]
    fn process(&mut self, input: f32) -> f32 {
        let buffered = self.buffer[self.index];
        let output = buffered - input;
        self.buffer[self.index] = input + buffered * ALLPASS_FEEDBACK;
        self.index += 1;
        if self.index >= self.buffer.len() {
            self.index = 0;
        }
        output
    }

    fn reset(&mut self) {
        self.buffer.fill(0.0);
        self.index = 0;
    }
}

#[derive(Debug, Clone)]
struct ReverbChannel {
    combs: Vec<CombFilter>,
    allpasses: Vec<AllpassFilter>,
}

impl ReverbChannel {
    fn new(sample_rate: i32, spread: usize) -> Self {
        let scale = f64::from(sample_rate) / 44_100.0;
        let scaled = |base: usize| -> usize { ((base as f64 * scale) as usize).max(1) + spread };
        Self {
            combs: COMB_TUNINGS_44K
                .iter()
                .map(|&base| CombFilter::new(scaled(base)))
                .collect(),
            allpasses: ALLPASS_TUNINGS_44K
                .iter()
                .map(|&base| AllpassFilter::new(scaled(base)))
                .collect(),
        }
    }

    #[inline]
    fn process(&mut self, input: f32) -> f32 {
        let mut sum = 0.0f32;
        for comb in &mut self.combs {
            sum += comb.process(input);
        }
        let mut out = sum * (1.0 / 8.0);
        for allpass in &mut self.allpasses {
            out = allpass.process(out);
        }
        out
    }

    fn reset(&mut self) {
        for comb in &mut self.combs {
            comb.reset();
        }
        for allpass in &mut self.allpasses {
            allpass.reset();
        }
    }
}

/// Stereo algorithmic reverb with RT60/damping/wet controls.
#[derive(Debug, Clone)]
pub struct SchroederReverb {
    sample_rate: i32,
    left: ReverbChannel,
    right: ReverbChannel,
    rt60_seconds: f32,
    damping: f32,
    wet: f32,
    dry: f32,
    width: f32,
}

impl SchroederReverb {
    /// `rt60_seconds`: tail decay time (0.1..=30). `damping`: 0..1
    /// high-frequency absorption. `wet`: 0..1 mix.
    pub fn new(sample_rate: i32, rt60_seconds: f32, damping: f32, wet: f32) -> DspResult<Self> {
        if sample_rate <= 0 {
            return Err(DspError("sampleRate must be > 0"));
        }
        if !rt60_seconds.is_finite() || !(0.1..=30.0).contains(&rt60_seconds) {
            return Err(DspError("rt60 must be in [0.1, 30] seconds"));
        }
        if !damping.is_finite() || !(0.0..=1.0).contains(&damping) {
            return Err(DspError("damping must be in [0, 1]"));
        }
        if !wet.is_finite() || !(0.0..=1.0).contains(&wet) {
            return Err(DspError("wet must be in [0, 1]"));
        }
        let spread = (STEREO_SPREAD_44K as f64 * f64::from(sample_rate) / 44_100.0) as usize;
        let mut reverb = Self {
            sample_rate,
            left: ReverbChannel::new(sample_rate, 0),
            right: ReverbChannel::new(sample_rate, spread),
            rt60_seconds,
            damping,
            wet,
            dry: 1.0 - wet,
            width: 1.0,
        };
        reverb.update_coefficients();
        Ok(reverb)
    }

    fn update_coefficients(&mut self) {
        // Feedback per comb from RT60: after `rt60` seconds the loop
        // gain must be -60 dB. A comb with delay D samples loops
        // sample_rate/D times per second, so
        // feedback = 10^(-3 * D / (rt60 * sample_rate)).
        for channel in [&mut self.left, &mut self.right] {
            for comb in &mut channel.combs {
                let delay = comb.buffer.len() as f64;
                let exponent =
                    -3.0 * delay / (f64::from(self.rt60_seconds) * f64::from(self.sample_rate));
                comb.feedback = (10f64.powf(exponent) as f32).clamp(0.0, 0.98);
                // Map damping 0..1 to the one-pole coefficient;
                // Freeverb's useful range is roughly 0..0.4.
                comb.damp1 = self.damping * 0.4;
                comb.damp2 = 1.0 - comb.damp1;
            }
        }
    }

    pub fn set_rt60(&mut self, rt60_seconds: f32) -> DspResult<()> {
        if !rt60_seconds.is_finite() || !(0.1..=30.0).contains(&rt60_seconds) {
            return Err(DspError("rt60 must be in [0.1, 30] seconds"));
        }
        self.rt60_seconds = rt60_seconds;
        self.update_coefficients();
        Ok(())
    }

    pub fn set_damping(&mut self, damping: f32) -> DspResult<()> {
        if !damping.is_finite() || !(0.0..=1.0).contains(&damping) {
            return Err(DspError("damping must be in [0, 1]"));
        }
        self.damping = damping;
        self.update_coefficients();
        Ok(())
    }

    pub fn set_wet(&mut self, wet: f32) -> DspResult<()> {
        if !wet.is_finite() || !(0.0..=1.0).contains(&wet) {
            return Err(DspError("wet must be in [0, 1]"));
        }
        self.wet = wet;
        self.dry = 1.0 - wet;
        Ok(())
    }

    /// Stereo width of the wet signal: 0 = mono tail, 1 = full.
    pub fn set_width(&mut self, width: f32) -> DspResult<()> {
        if !width.is_finite() || !(0.0..=1.0).contains(&width) {
            return Err(DspError("width must be in [0, 1]"));
        }
        self.width = width;
        Ok(())
    }

    #[must_use]
    pub fn rt60(&self) -> f32 {
        self.rt60_seconds
    }

    /// Processes one stereo frame in place.
    #[inline]
    pub fn process_frame(&mut self, left: &mut f32, right: &mut f32) {
        // Feed the mono sum (scaled) into both tails, Freeverb-style,
        // then cross-mix by width.
        let input = (*left + *right) * 0.5 * 0.15;
        let wet_left = self.left.process(input);
        let wet_right = self.right.process(input);
        let wet1 = self.wet * (self.width * 0.5 + 0.5);
        let wet2 = self.wet * ((1.0 - self.width) * 0.5);
        *left = *left * self.dry + wet_left * wet1 + wet_right * wet2;
        *right = *right * self.dry + wet_right * wet1 + wet_left * wet2;
    }

    /// Interleaved stereo block, in place.
    pub fn process_block(&mut self, interleaved: &mut [f32]) {
        for frame in interleaved.chunks_exact_mut(2) {
            let (mut left, mut right) = (frame[0], frame[1]);
            self.process_frame(&mut left, &mut right);
            frame[0] = left;
            frame[1] = right;
        }
    }

    /// Mono block through the left tail (wet/dry applied).
    pub fn process_mono_block(&mut self, samples: &mut [f32]) {
        for sample in samples.iter_mut() {
            let wet = self.left.process(*sample * 0.15);
            *sample = *sample * self.dry + wet * self.wet;
        }
    }

    pub fn reset(&mut self) {
        self.left.reset();
        self.right.reset();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn impulse_response(rt60: f32, seconds: f32) -> Vec<f32> {
        let sample_rate = 48_000;
        let mut reverb = SchroederReverb::new(sample_rate, rt60, 0.5, 1.0).unwrap();
        let frames = (seconds * sample_rate as f32) as usize;
        let mut buffer = vec![0.0f32; frames * 2];
        buffer[0] = 1.0;
        buffer[1] = 1.0;
        reverb.process_block(&mut buffer);
        buffer
    }

    fn rms(samples: &[f32]) -> f32 {
        (samples.iter().map(|s| s * s).sum::<f32>() / samples.len() as f32).sqrt()
    }

    #[test]
    fn tail_decays_and_longer_rt60_lasts_longer() {
        let short = impulse_response(0.5, 2.0);
        let long = impulse_response(4.0, 2.0);
        let tail = |buffer: &[f32]| rms(&buffer[buffer.len() - 48_000..]);
        assert!(tail(&short) < 0.001, "short tail rms {}", tail(&short));
        assert!(
            tail(&long) > tail(&short) * 4.0,
            "long {} vs short {}",
            tail(&long),
            tail(&short)
        );
        // Energy exists early (the tail actually sounds).
        assert!(rms(&long[..48_000]) > 0.001);
        // No NaN/inf anywhere, bounded output for unit impulse.
        assert!(long.iter().all(|s| s.is_finite() && s.abs() < 2.0));
    }

    #[test]
    fn dry_signal_passes_and_wet_zero_is_identity() {
        let mut reverb = SchroederReverb::new(48_000, 2.0, 0.5, 0.0).unwrap();
        let mut buffer: Vec<f32> = (0..2048).map(|i| (i as f32 * 0.01).sin() * 0.5).collect();
        let original = buffer.clone();
        reverb.process_block(&mut buffer);
        assert_eq!(buffer, original);
    }

    #[test]
    fn stereo_tails_decorrelate_and_reset_clears() {
        let buffer = impulse_response(2.0, 0.5);
        let left: Vec<f32> = buffer.iter().step_by(2).copied().collect();
        let right: Vec<f32> = buffer.iter().skip(1).step_by(2).copied().collect();
        assert_ne!(left, right);
        let mut reverb = SchroederReverb::new(48_000, 2.0, 0.5, 1.0).unwrap();
        let mut block = vec![1.0f32; 1024];
        reverb.process_block(&mut block);
        reverb.reset();
        let mut silence = vec![0.0f32; 4096];
        reverb.process_block(&mut silence);
        assert!(silence.iter().all(|s| *s == 0.0));
    }

    #[test]
    fn parameter_validation() {
        assert!(SchroederReverb::new(0, 2.0, 0.5, 0.5).is_err());
        assert!(SchroederReverb::new(48_000, 0.01, 0.5, 0.5).is_err());
        assert!(SchroederReverb::new(48_000, 2.0, 1.5, 0.5).is_err());
        assert!(SchroederReverb::new(48_000, 2.0, 0.5, -0.1).is_err());
        let mut reverb = SchroederReverb::new(44_100, 1.5, 0.3, 0.25).unwrap();
        assert!(reverb.set_rt60(100.0).is_err());
        assert!(reverb.set_width(0.5).is_ok());
        assert_eq!(reverb.rt60(), 1.5);
    }
}
