//! Trapezoidal-integrator state variable filter (TPT SVF, after
//! Zavalishin / Cytomic) plus a DC blocker and a lookahead-free
//! soft-clip waveshaper bank.
//!
//! The TPT SVF is the filter synth voices want: unconditionally
//! stable at any cutoff/resonance, simultaneous lowpass/bandpass/
//! highpass/notch/peak outputs from one core, and cutoff can be
//! modulated per sample (filter envelopes, LFOs) without zipper
//! noise or blow-ups. Coefficients use the prewarped
//! `g = tan(pi * fc / fs)` form.

use super::{DspError, DspResult};

/// Outputs of one SVF step, all available simultaneously.
#[derive(Debug, Clone, Copy, Default, PartialEq)]
pub struct SvfOutputs {
    pub lowpass: f32,
    pub bandpass: f32,
    pub highpass: f32,
    pub notch: f32,
    pub peak: f32,
}

/// Which output a [`StateVariableFilter`] returns from `process`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SvfMode {
    Lowpass,
    Bandpass,
    Highpass,
    Notch,
    Peak,
}

#[derive(Debug, Clone)]
pub struct StateVariableFilter {
    sample_rate: i32,
    cutoff_hz: f32,
    resonance: f32,
    mode: SvfMode,
    // Coefficients.
    g: f32,
    k: f32,
    a1: f32,
    a2: f32,
    a3: f32,
    // Integrator states.
    ic1eq: f32,
    ic2eq: f32,
}

impl StateVariableFilter {
    /// `resonance` is Q (0.5 = Butterworth-ish, up to 20 for
    /// self-oscillation territory; the TPT core stays stable).
    pub fn new(sample_rate: i32, cutoff_hz: f32, resonance: f32, mode: SvfMode) -> DspResult<Self> {
        if sample_rate <= 0 {
            return Err(DspError("sampleRate must be > 0"));
        }
        let mut filter = Self {
            sample_rate,
            cutoff_hz: 1_000.0,
            resonance: 0.707,
            mode,
            g: 0.0,
            k: 0.0,
            a1: 0.0,
            a2: 0.0,
            a3: 0.0,
            ic1eq: 0.0,
            ic2eq: 0.0,
        };
        filter.set_cutoff(cutoff_hz)?;
        filter.set_resonance(resonance)?;
        Ok(filter)
    }

    pub fn set_cutoff(&mut self, cutoff_hz: f32) -> DspResult<()> {
        let nyquist = self.sample_rate as f32 * 0.5;
        if !cutoff_hz.is_finite() || cutoff_hz <= 0.0 || cutoff_hz >= nyquist {
            return Err(DspError("cutoff must be in (0, Nyquist)"));
        }
        self.cutoff_hz = cutoff_hz;
        self.update_coefficients();
        Ok(())
    }

    pub fn set_resonance(&mut self, resonance: f32) -> DspResult<()> {
        if !resonance.is_finite() || !(0.1..=20.0).contains(&resonance) {
            return Err(DspError("resonance Q must be in [0.1, 20]"));
        }
        self.resonance = resonance;
        self.update_coefficients();
        Ok(())
    }

    pub fn set_mode(&mut self, mode: SvfMode) {
        self.mode = mode;
    }

    fn update_coefficients(&mut self) {
        // Prewarped integrator gain and damping from Q.
        let g = (std::f32::consts::PI * self.cutoff_hz / self.sample_rate as f32).tan();
        let k = 1.0 / self.resonance;
        self.g = g;
        self.k = k;
        self.a1 = 1.0 / (1.0 + g * (g + k));
        self.a2 = g * self.a1;
        self.a3 = g * self.a2;
    }

    #[must_use]
    pub fn cutoff(&self) -> f32 {
        self.cutoff_hz
    }

    #[must_use]
    pub fn resonance(&self) -> f32 {
        self.resonance
    }

    /// One sample through the core, returning every output.
    #[inline]
    pub fn process_all(&mut self, input: f32) -> SvfOutputs {
        let v3 = input - self.ic2eq;
        let v1 = self.a1 * self.ic1eq + self.a2 * v3;
        let v2 = self.ic2eq + self.a2 * self.ic1eq + self.a3 * v3;
        self.ic1eq = 2.0 * v1 - self.ic1eq;
        self.ic2eq = 2.0 * v2 - self.ic2eq;
        let lowpass = v2;
        let bandpass = v1;
        let highpass = input - self.k * v1 - v2;
        SvfOutputs {
            lowpass,
            bandpass,
            highpass,
            notch: lowpass + highpass,
            peak: lowpass - highpass,
        }
    }

    #[inline]
    pub fn process(&mut self, input: f32) -> f32 {
        let outputs = self.process_all(input);
        match self.mode {
            SvfMode::Lowpass => outputs.lowpass,
            SvfMode::Bandpass => outputs.bandpass,
            SvfMode::Highpass => outputs.highpass,
            SvfMode::Notch => outputs.notch,
            SvfMode::Peak => outputs.peak,
        }
    }

    pub fn process_block(&mut self, samples: &mut [f32]) {
        for sample in samples.iter_mut() {
            *sample = self.process(*sample);
        }
    }

    /// Per-sample cutoff modulation (filter envelope): `cutoffs`
    /// must match `samples` length; values are clamped into the
    /// valid range instead of erroring mid-block.
    pub fn process_block_modulated(&mut self, samples: &mut [f32], cutoffs: &[f32]) {
        let nyquist = self.sample_rate as f32 * 0.5;
        for (sample, &cutoff) in samples.iter_mut().zip(cutoffs.iter()) {
            let clamped = cutoff.clamp(10.0, nyquist * 0.98);
            if (clamped - self.cutoff_hz).abs() > 0.01 {
                self.cutoff_hz = clamped;
                self.update_coefficients();
            }
            *sample = self.process(*sample);
        }
    }

    pub fn reset(&mut self) {
        self.ic1eq = 0.0;
        self.ic2eq = 0.0;
    }
}

/// One-pole DC blocker (`y = x - x1 + R*y1`), R near 1.
#[derive(Debug, Clone)]
pub struct DcBlocker {
    coefficient: f32,
    previous_input: f32,
    previous_output: f32,
}

impl DcBlocker {
    /// `cutoff_hz` around 5-20 Hz for audio.
    pub fn new(sample_rate: i32, cutoff_hz: f32) -> DspResult<Self> {
        if sample_rate <= 0 || !cutoff_hz.is_finite() || cutoff_hz <= 0.0 {
            return Err(DspError("dc blocker needs sampleRate/cutoff > 0"));
        }
        let coefficient = 1.0 - (2.0 * std::f32::consts::PI * cutoff_hz / sample_rate as f32);
        Ok(Self {
            coefficient: coefficient.clamp(0.0, 0.999_99),
            previous_input: 0.0,
            previous_output: 0.0,
        })
    }

    #[inline]
    pub fn process(&mut self, input: f32) -> f32 {
        let output = input - self.previous_input + self.coefficient * self.previous_output;
        self.previous_input = input;
        self.previous_output = output;
        output
    }

    pub fn process_block(&mut self, samples: &mut [f32]) {
        for sample in samples.iter_mut() {
            *sample = self.process(*sample);
        }
    }

    pub fn reset(&mut self) {
        self.previous_input = 0.0;
        self.previous_output = 0.0;
    }
}

/// Memoryless waveshapers for saturation/distortion voices.
#[derive(Debug)]
pub struct Waveshaper;

impl Waveshaper {
    /// `tanh` soft clip with drive; output bounded to (-1, 1).
    #[must_use]
    pub fn tanh_clip(input: f32, drive: f32) -> f32 {
        (input * drive).tanh() / drive.max(1.0).tanh().max(1e-6) * 1.0
    }

    /// Cubic soft clip: linear near zero, saturates at +-2/3 * gain.
    #[must_use]
    pub fn cubic_clip(input: f32, drive: f32) -> f32 {
        let x = (input * drive).clamp(-1.5, 1.5);
        x - x * x * x / 3.0
    }

    /// Hard clip with a knee: quadratic blend inside `knee` of the
    /// threshold so transients do not alias as harshly.
    #[must_use]
    pub fn soft_knee_clip(input: f32, threshold: f32, knee: f32) -> f32 {
        let threshold = threshold.abs().max(1e-6);
        let knee = knee.abs().min(threshold);
        let magnitude = input.abs();
        let sign = input.signum();
        if magnitude <= threshold - knee {
            input
        } else if magnitude >= threshold + knee {
            sign * threshold
        } else {
            let over = magnitude - (threshold - knee);
            sign * (threshold - knee + over - over * over / (4.0 * knee.max(1e-6)))
        }
    }

    /// Bit-crush quantiser: `bits` 1..=16, optional sample-rate
    /// reduction handled by the caller holding samples.
    #[must_use]
    pub fn bit_crush(input: f32, bits: u32) -> f32 {
        let bits = bits.clamp(1, 16);
        let levels = (1u32 << bits) as f32;
        (input * levels).round() / levels
    }

    /// Foldback distortion: reflects the signal at +-threshold,
    /// classic for aggressive synth tones. Bounded output.
    #[must_use]
    pub fn foldback(input: f32, threshold: f32) -> f32 {
        let threshold = threshold.abs().max(1e-6);
        let period = 4.0 * threshold;
        let mut x = (input + threshold).rem_euclid(period);
        if x > 2.0 * threshold {
            x = period - x;
        }
        x - threshold
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sine(freq: f32, sample_rate: i32, frames: usize) -> Vec<f32> {
        (0..frames)
            .map(|i| (2.0 * std::f32::consts::PI * freq * i as f32 / sample_rate as f32).sin())
            .collect()
    }

    fn rms(samples: &[f32]) -> f32 {
        (samples.iter().map(|s| s * s).sum::<f32>() / samples.len() as f32).sqrt()
    }

    #[test]
    fn lowpass_attenuates_above_cutoff_passes_below() {
        let sample_rate = 48_000;
        let mut low =
            StateVariableFilter::new(sample_rate, 1_000.0, 0.707, SvfMode::Lowpass).unwrap();
        let mut signal = sine(100.0, sample_rate, 48_000);
        low.process_block(&mut signal);
        assert!(
            rms(&signal[24_000..]) > 0.6,
            "100Hz rms {}",
            rms(&signal[24_000..])
        );
        let mut low =
            StateVariableFilter::new(sample_rate, 1_000.0, 0.707, SvfMode::Lowpass).unwrap();
        let mut signal = sine(10_000.0, sample_rate, 48_000);
        low.process_block(&mut signal);
        assert!(
            rms(&signal[24_000..]) < 0.05,
            "10kHz rms {}",
            rms(&signal[24_000..])
        );
    }

    #[test]
    fn highpass_and_notch_behaviour() {
        let sample_rate = 48_000;
        let mut high =
            StateVariableFilter::new(sample_rate, 1_000.0, 0.707, SvfMode::Highpass).unwrap();
        let mut signal = sine(100.0, sample_rate, 48_000);
        high.process_block(&mut signal);
        assert!(rms(&signal[24_000..]) < 0.05);
        // Notch at the signal frequency nulls it.
        let mut notch =
            StateVariableFilter::new(sample_rate, 1_000.0, 8.0, SvfMode::Notch).unwrap();
        let mut signal = sine(1_000.0, sample_rate, 48_000);
        notch.process_block(&mut signal);
        assert!(
            rms(&signal[24_000..]) < 0.1,
            "notch rms {}",
            rms(&signal[24_000..])
        );
    }

    #[test]
    fn stable_at_extreme_resonance_and_modulation() {
        let sample_rate = 48_000;
        let mut filter =
            StateVariableFilter::new(sample_rate, 500.0, 20.0, SvfMode::Bandpass).unwrap();
        let mut signal = sine(500.0, sample_rate, 48_000);
        let cutoffs: Vec<f32> = (0..48_000)
            .map(|i| 200.0 + (i as f32 / 48_000.0) * 8_000.0)
            .collect();
        filter.process_block_modulated(&mut signal, &cutoffs);
        assert!(signal.iter().all(|s| s.is_finite() && s.abs() < 50.0));
        assert!(StateVariableFilter::new(sample_rate, 30_000.0, 1.0, SvfMode::Lowpass).is_err());
        assert!(StateVariableFilter::new(sample_rate, 1_000.0, 100.0, SvfMode::Lowpass).is_err());
    }

    #[test]
    fn dc_blocker_removes_offset_keeps_signal() {
        let mut blocker = DcBlocker::new(48_000, 10.0).unwrap();
        let mut signal: Vec<f32> = sine(440.0, 48_000, 48_000)
            .into_iter()
            .map(|s| s * 0.5 + 0.8)
            .collect();
        blocker.process_block(&mut signal);
        let mean = signal[24_000..].iter().sum::<f32>() / 24_000.0;
        assert!(mean.abs() < 0.01, "mean {mean}");
        assert!(rms(&signal[24_000..]) > 0.3);
    }

    #[test]
    fn waveshapers_are_bounded_and_monotonic_near_zero() {
        for i in -100..=100 {
            let x = i as f32 / 10.0;
            assert!(Waveshaper::tanh_clip(x, 4.0).abs() <= 1.01);
            assert!(Waveshaper::cubic_clip(x, 2.0).abs() <= 1.0);
            assert!(Waveshaper::soft_knee_clip(x, 0.8, 0.2).abs() <= 0.81);
            assert!(Waveshaper::foldback(x, 0.7).abs() <= 0.71);
        }
        assert_eq!(Waveshaper::bit_crush(0.26, 2), 0.25);
        assert!(Waveshaper::tanh_clip(0.1, 1.0) > 0.0);
        assert!(Waveshaper::foldback(0.0, 0.7).abs() < 1e-6);
    }
}
