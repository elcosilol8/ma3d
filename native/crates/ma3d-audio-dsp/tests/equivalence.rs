//! Shared Kotlin<->Rust equivalence vectors (native/equivalence/audio.json).
//! Tolerances documented in the vector file (libm ulps).

use ma3d_audio_dsp::{AdsrEnvelope, Biquad, BiquadType};
use ma3d_codecs::json::Json;

fn load() -> Json {
    let path = format!(
        "{}/../../equivalence/audio.json",
        env!("CARGO_MANIFEST_DIR")
    );
    Json::parse(&std::fs::read_to_string(path).unwrap()).unwrap()
}

#[test]
fn biquad_coefficients_and_impulse_match() {
    let doc = load();
    for case in doc.get("biquads").unwrap().as_array().unwrap() {
        let kind =
            BiquadType::from_id(case.get("typeId").unwrap().as_i64().unwrap() as i32).unwrap();
        let mut filter = Biquad::new(
            kind,
            case.get("frequencyHz").unwrap().as_f64().unwrap(),
            case.get("q").unwrap().as_f64().unwrap(),
            case.get("gainDb").unwrap().as_f64().unwrap(),
            case.get("sampleRate").unwrap().as_i64().unwrap() as i32,
        );
        let (b0, b1, b2, a1, a2) = filter.coefficients();
        let expected: Vec<f64> = case
            .get("coefficients")
            .unwrap()
            .as_array()
            .unwrap()
            .iter()
            .map(|v| v.as_f64().unwrap())
            .collect();
        for (actual, expected) in [b0, b1, b2, a1, a2].iter().zip(expected.iter()) {
            assert!(
                (actual - expected).abs() < 1e-12,
                "{} coefficient {actual} vs {expected}",
                case.get("type").unwrap().as_str().unwrap()
            );
        }
        let mut buffer = vec![0.0f32; 16];
        buffer[0] = 1.0;
        filter.process_block(&mut buffer);
        for (actual, expected) in buffer.iter().zip(
            case.get("impulseResponse16")
                .unwrap()
                .as_array()
                .unwrap()
                .iter(),
        ) {
            assert!(
                (f64::from(*actual) - expected.as_f64().unwrap()).abs() < 1e-6,
                "impulse {actual} vs {}",
                expected.as_f64().unwrap()
            );
        }
    }
}

#[test]
fn adsr_levels_match() {
    let doc = load();
    let spec = doc.get("adsr").unwrap();
    let mut envelope = AdsrEnvelope::new(
        spec.get("attackSeconds").unwrap().as_f64().unwrap(),
        spec.get("decaySeconds").unwrap().as_f64().unwrap(),
        spec.get("sustainLevel").unwrap().as_f64().unwrap() as f32,
        spec.get("releaseSeconds").unwrap().as_f64().unwrap(),
        spec.get("sampleRate").unwrap().as_i64().unwrap() as i32,
    )
    .unwrap();
    let mut levels = Vec::new();
    envelope.note_on();
    for _ in 0..spec.get("noteOnSamples").unwrap().as_i64().unwrap() {
        levels.push(envelope.next_sample());
    }
    envelope.note_off();
    for _ in 0..spec.get("noteOffSamples").unwrap().as_i64().unwrap() {
        levels.push(envelope.next_sample());
    }
    let expected: Vec<f64> = spec
        .get("expectedLevels")
        .unwrap()
        .as_array()
        .unwrap()
        .iter()
        .map(|v| v.as_f64().unwrap())
        .collect();
    assert_eq!(levels.len(), expected.len());
    for (actual, expected) in levels.iter().zip(expected.iter()) {
        assert!(
            (f64::from(*actual) - expected).abs() < 1e-6,
            "level {actual} vs {expected}"
        );
    }
}
