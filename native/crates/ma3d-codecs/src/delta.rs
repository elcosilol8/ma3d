//! Delta + zigzag-varint integer streams and quantized float
//! streams: the encodings network snapshots and replay inputs use
//! for slowly-changing values (positions, health, tick counters).
//!
//! - [`encode_i64_deltas`]: first value zigzag-varint, then each
//!   delta zigzag-varint. Monotonic or slow-moving sequences cost
//!   ~1 byte per value.
//! - [`encode_quantized_f32`]: floats quantized to a fixed grid
//!   (`value / step`, rounded), then delta-encoded. Lossy by
//!   design; the step is the caller's precision budget and the
//!   maximum error is half a step, documented and tested.

use super::varint;
use super::{CodecError, CodecResult};

fn zigzag(value: i64) -> u64 {
    ((value << 1) ^ (value >> 63)) as u64
}

fn unzigzag(value: u64) -> i64 {
    ((value >> 1) as i64) ^ -((value & 1) as i64)
}

/// Encodes values as zigzag-varint deltas. Empty input encodes to
/// empty output; the count is the caller's to store (or use
/// [`encode_i64_deltas_counted`]).
#[must_use]
pub fn encode_i64_deltas(values: &[i64]) -> Vec<u8> {
    let mut out = Vec::with_capacity(values.len() + 8);
    let mut previous = 0i64;
    for &value in values {
        varint::write_uleb128(&mut out, zigzag(value.wrapping_sub(previous)));
        previous = value;
    }
    out
}

/// Count-prefixed variant (uvarint count + deltas).
#[must_use]
pub fn encode_i64_deltas_counted(values: &[i64]) -> Vec<u8> {
    let mut out = Vec::with_capacity(values.len() + 16);
    varint::write_uleb128(&mut out, values.len() as u64);
    out.extend_from_slice(&encode_i64_deltas(values));
    out
}

pub fn decode_i64_deltas(bytes: &[u8], count: usize) -> CodecResult<Vec<i64>> {
    let mut out = Vec::with_capacity(count);
    let mut cursor = 0usize;
    let mut previous = 0i64;
    for _ in 0..count {
        let delta = unzigzag(varint::read_uleb128(bytes, &mut cursor)?);
        previous = previous.wrapping_add(delta);
        out.push(previous);
    }
    Ok(out)
}

pub fn decode_i64_deltas_counted(bytes: &[u8]) -> CodecResult<Vec<i64>> {
    let mut cursor = 0usize;
    let count = varint::read_uleb128(bytes, &mut cursor)? as usize;
    if count > bytes.len() + 1 {
        // Each value costs at least one byte; a bigger count is
        // corrupt (and would be an allocation attack).
        return Err(CodecError::TruncatedInput);
    }
    decode_i64_deltas(&bytes[cursor..], count)
}

/// Quantizes floats to a `step` grid and delta-encodes them.
/// Non-finite inputs are rejected (they have no grid position).
pub fn encode_quantized_f32(values: &[f32], step: f32) -> CodecResult<Vec<u8>> {
    if !step.is_finite() || step <= 0.0 {
        return Err(CodecError::InvalidFrameOfReference(
            "quantize step must be > 0",
        ));
    }
    let mut quantized = Vec::with_capacity(values.len());
    for &value in values {
        if !value.is_finite() {
            return Err(CodecError::InvalidFrameOfReference(
                "quantized values must be finite",
            ));
        }
        quantized.push((f64::from(value) / f64::from(step)).round() as i64);
    }
    Ok(encode_i64_deltas_counted(&quantized))
}

pub fn decode_quantized_f32(bytes: &[u8], step: f32) -> CodecResult<Vec<f32>> {
    if !step.is_finite() || step <= 0.0 {
        return Err(CodecError::InvalidFrameOfReference(
            "quantize step must be > 0",
        ));
    }
    let quantized = decode_i64_deltas_counted(bytes)?;
    Ok(quantized
        .into_iter()
        .map(|value| (value as f64 * f64::from(step)) as f32)
        .collect())
}

/// Run-length encoding for byte streams with long repeats (tile
/// maps, masks): `(count uvarint, byte)` pairs, count >= 1.
#[must_use]
pub fn encode_rle(data: &[u8]) -> Vec<u8> {
    let mut out = Vec::new();
    let mut index = 0usize;
    while index < data.len() {
        let byte = data[index];
        let mut run = 1usize;
        while index + run < data.len() && data[index + run] == byte {
            run += 1;
        }
        varint::write_uleb128(&mut out, run as u64);
        out.push(byte);
        index += run;
    }
    out
}

pub fn decode_rle(bytes: &[u8], expected_len: usize) -> CodecResult<Vec<u8>> {
    let mut out = Vec::with_capacity(expected_len);
    let mut cursor = 0usize;
    while cursor < bytes.len() {
        let run = varint::read_uleb128(bytes, &mut cursor)? as usize;
        if run == 0 {
            return Err(CodecError::RunLengthOverrun);
        }
        let byte = *bytes.get(cursor).ok_or(CodecError::UnexpectedEnd)?;
        cursor += 1;
        if out.len() + run > expected_len {
            return Err(CodecError::RunLengthOverrun);
        }
        out.resize(out.len() + run, byte);
    }
    if out.len() != expected_len {
        return Err(CodecError::StreamEndedEarly {
            written: out.len(),
            expected: expected_len,
        });
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn delta_round_trip_and_compactness() {
        let values: Vec<i64> = (0..10_000).map(|i| i * 3 - 5_000).collect();
        let encoded = encode_i64_deltas_counted(&values);
        assert!(encoded.len() < values.len() + 16, "len {}", encoded.len());
        assert_eq!(decode_i64_deltas_counted(&encoded).unwrap(), values);
        assert_eq!(
            decode_i64_deltas_counted(&encode_i64_deltas_counted(&[])).unwrap(),
            Vec::<i64>::new()
        );
        // Extremes survive wrapping deltas.
        let extremes = vec![i64::MIN, i64::MAX, 0, -1, 1, i64::MIN];
        assert_eq!(
            decode_i64_deltas_counted(&encode_i64_deltas_counted(&extremes)).unwrap(),
            extremes
        );
        assert!(decode_i64_deltas(&[0x80], 1).is_err());
        assert!(decode_i64_deltas_counted(&[0xFF, 0xFF, 0x03]).is_err());
    }

    #[test]
    fn quantized_floats_within_half_step() {
        let values: Vec<f32> = (0..5_000)
            .map(|i| (i as f32 * 0.013).sin() * 100.0)
            .collect();
        let step = 0.01f32;
        let encoded = encode_quantized_f32(&values, step).unwrap();
        let decoded = decode_quantized_f32(&encoded, step).unwrap();
        assert_eq!(decoded.len(), values.len());
        for (a, b) in values.iter().zip(decoded.iter()) {
            assert!((a - b).abs() <= step * 0.51, "{a} vs {b}");
        }
        // Slowly moving positions compress far below 4 bytes/value.
        assert!(encoded.len() < values.len() * 2, "len {}", encoded.len());
        assert!(encode_quantized_f32(&[f32::NAN], 0.1).is_err());
        assert!(encode_quantized_f32(&[1.0], 0.0).is_err());
        assert!(decode_quantized_f32(&encoded, -1.0).is_err());
    }

    #[test]
    fn rle_round_trip() {
        let mut data = vec![1u8; 1_000];
        data.extend_from_slice(&[2, 3, 4, 5]);
        data.extend_from_slice(&vec![9u8; 50_000]);
        let encoded = encode_rle(&data);
        assert!(encoded.len() < 32, "len {}", encoded.len());
        assert_eq!(decode_rle(&encoded, data.len()).unwrap(), data);
        assert!(decode_rle(&encoded, data.len() + 1).is_err());
        assert!(decode_rle(&[0, 7], 0).is_err());
        assert_eq!(decode_rle(&[], 0).unwrap(), Vec::<u8>::new());
    }
}
