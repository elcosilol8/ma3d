//! Integer-sequence codecs for ECS snapshots and input logs: zigzag
//! varints with optional delta and frame-of-reference packing, plus
//! run-length encoding for byte planes. All formats are self-delimiting
//! and decode exactly or fail with a typed [`CodecError`].
//!
//! Byte-exact port of Kotlin `IntSequenceCodec` (`Compression.kt`).

use super::varint::{read_uleb128, write_uleb128, zigzag_decode, zigzag_encode};
use super::{CodecError, CodecResult};

/// Namespace mirroring the Kotlin `IntSequenceCodec` object.
#[derive(Debug)]
pub struct IntSequenceCodec;

impl IntSequenceCodec {
    /// Zigzag + unsigned LEB128 for each value.
    #[must_use]
    pub fn encode_varints(values: &[i32]) -> Vec<u8> {
        let mut out = Vec::with_capacity(values.len() + 8);
        for &value in values {
            write_uleb128(&mut out, u64::from(zigzag_encode(value)));
        }
        out
    }

    /// Inverse of [`Self::encode_varints`]; `count` values are read.
    pub fn decode_varints(data: &[u8], count: usize) -> CodecResult<Vec<i32>> {
        let mut cursor = 0usize;
        let mut out = Vec::with_capacity(count);
        for _ in 0..count {
            let raw = read_uleb128(data, &mut cursor).map_err(|_| CodecError::TruncatedInput)?;
            out.push(zigzag_decode(raw as u32));
        }
        Ok(out)
    }

    /// Delta encoding: first value raw, then differences, all zigzag
    /// varints. Wrapping arithmetic matches Kotlin `Int` overflow.
    #[must_use]
    pub fn encode_deltas(values: &[i32]) -> Vec<u8> {
        if values.is_empty() {
            return Vec::new();
        }
        let mut deltas = Vec::with_capacity(values.len());
        deltas.push(values[0]);
        for i in 1..values.len() {
            deltas.push(values[i].wrapping_sub(values[i - 1]));
        }
        Self::encode_varints(&deltas)
    }

    /// Inverse of [`Self::encode_deltas`].
    pub fn decode_deltas(data: &[u8], count: usize) -> CodecResult<Vec<i32>> {
        let mut values = Self::decode_varints(data, count)?;
        for i in 1..values.len() {
            values[i] = values[i].wrapping_add(values[i - 1]);
        }
        Ok(values)
    }

    /// Frame-of-reference bit packing: stores the minimum once, then
    /// each offset in the smallest fixed bit width that covers the
    /// range. Ideal for entity ids and quantized positions inside a
    /// snapshot chunk.
    #[must_use]
    pub fn encode_frame_of_reference(values: &[i32]) -> Vec<u8> {
        let mut out = Vec::new();
        write_uleb128(&mut out, values.len() as u64);
        if values.is_empty() {
            return out;
        }
        let minimum = *values.iter().min().expect("non-empty");
        let maximum = *values.iter().max().expect("non-empty");
        write_uleb128(&mut out, u64::from(zigzag_encode(minimum)));
        let range = i64::from(maximum) - i64::from(minimum);
        let bit_width: u32 = if range == 0 {
            0
        } else {
            64 - (range as u64).leading_zeros()
        };
        out.push(bit_width as u8);
        let mut accumulator: u64 = 0;
        let mut accumulator_bits: u32 = 0;
        for &value in values {
            if bit_width == 0 {
                break;
            }
            accumulator |= ((i64::from(value) - i64::from(minimum)) as u64) << accumulator_bits;
            accumulator_bits += bit_width;
            while accumulator_bits >= 8 {
                out.push((accumulator & 0xFF) as u8);
                accumulator >>= 8;
                accumulator_bits -= 8;
            }
        }
        if accumulator_bits > 0 {
            out.push((accumulator & 0xFF) as u8);
        }
        out
    }

    /// Inverse of [`Self::encode_frame_of_reference`]; the count is read
    /// from the header.
    pub fn decode_frame_of_reference(data: &[u8]) -> CodecResult<Vec<i32>> {
        let mut cursor = 0usize;
        let count = read_uleb128(data, &mut cursor).map_err(|_| CodecError::TruncatedInput)?;
        if count == 0 {
            return Ok(Vec::new());
        }
        if count > 100_000_000 {
            return Err(CodecError::InvalidFrameOfReference(
                "implausible element count",
            ));
        }
        let count = count as usize;
        let minimum = zigzag_decode(
            read_uleb128(data, &mut cursor).map_err(|_| CodecError::TruncatedInput)? as u32,
        );
        if cursor >= data.len() {
            return Err(CodecError::InvalidFrameOfReference("truncated header"));
        }
        let bit_width = u32::from(data[cursor]);
        cursor += 1;
        if bit_width > 32 {
            return Err(CodecError::InvalidFrameOfReference("invalid bit width"));
        }
        let mut values = Vec::with_capacity(count);
        let mut accumulator: u64 = 0;
        let mut accumulator_bits: u32 = 0;
        let mask: u64 = if bit_width == 32 {
            0xFFFF_FFFF
        } else if bit_width == 0 {
            0
        } else {
            (1u64 << bit_width) - 1
        };
        for _ in 0..count {
            while accumulator_bits < bit_width {
                if cursor >= data.len() {
                    return Err(CodecError::InvalidFrameOfReference("truncated payload"));
                }
                accumulator |= u64::from(data[cursor]) << accumulator_bits;
                cursor += 1;
                accumulator_bits += 8;
            }
            values.push(minimum.wrapping_add((accumulator & mask) as i32));
            accumulator >>= bit_width;
            accumulator_bits -= bit_width;
        }
        Ok(values)
    }

    /// Run-length encoding for byte planes (masks, tile maps):
    /// `(count, value)` varint pairs.
    #[must_use]
    pub fn encode_run_length(data: &[u8]) -> Vec<u8> {
        let mut out = Vec::new();
        let mut index = 0usize;
        while index < data.len() {
            let mut run = 1usize;
            while index + run < data.len() && data[index + run] == data[index] {
                run += 1;
            }
            write_uleb128(&mut out, run as u64);
            out.push(data[index]);
            index += run;
        }
        out
    }

    /// Inverse of [`Self::encode_run_length`], producing exactly
    /// `expected_size` bytes.
    pub fn decode_run_length(data: &[u8], expected_size: usize) -> CodecResult<Vec<u8>> {
        let mut out = vec![0u8; expected_size];
        let mut cursor = 0usize;
        let mut written = 0usize;
        while written < expected_size {
            let run = read_uleb128(data, &mut cursor).map_err(|_| CodecError::TruncatedInput)?;
            if run == 0 || written as u64 + run > expected_size as u64 {
                return Err(CodecError::RunLengthOverrun);
            }
            if cursor >= data.len() {
                return Err(CodecError::TruncatedInput);
            }
            let value = data[cursor];
            cursor += 1;
            let run = run as usize;
            out[written..written + run].fill(value);
            written += run;
        }
        Ok(out)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn varints_round_trip() {
        let values = [0, -1, 1, 63, -64, 300, -300, i32::MIN, i32::MAX, 1_000_000];
        let encoded = IntSequenceCodec::encode_varints(&values);
        assert_eq!(
            IntSequenceCodec::decode_varints(&encoded, values.len()).unwrap(),
            values
        );
        assert!(IntSequenceCodec::decode_varints(&encoded, values.len() + 1).is_err());
    }

    #[test]
    fn deltas_round_trip_including_wrap() {
        let values: Vec<i32> = (0..1000).map(|i| i * 3 - 500).collect();
        let encoded = IntSequenceCodec::encode_deltas(&values);
        assert_eq!(
            IntSequenceCodec::decode_deltas(&encoded, values.len()).unwrap(),
            values
        );
        let wrapped = [i32::MAX, i32::MIN, 0, i32::MAX];
        let encoded = IntSequenceCodec::encode_deltas(&wrapped);
        assert_eq!(
            IntSequenceCodec::decode_deltas(&encoded, wrapped.len()).unwrap(),
            wrapped
        );
        assert_eq!(IntSequenceCodec::encode_deltas(&[]), [] as [u8; 0]);
    }

    #[test]
    fn frame_of_reference_round_trip() {
        for values in [
            vec![],
            vec![7],
            vec![5, 5, 5, 5],
            vec![100, 101, 99, 250, 100],
            vec![i32::MIN, i32::MAX],
            (0..5000).collect::<Vec<i32>>(),
        ] {
            let encoded = IntSequenceCodec::encode_frame_of_reference(&values);
            assert_eq!(
                IntSequenceCodec::decode_frame_of_reference(&encoded).unwrap(),
                values
            );
        }
        // Sequential ids pack far below 4 bytes each.
        let ids: Vec<i32> = (0..10_000).collect();
        let encoded = IntSequenceCodec::encode_frame_of_reference(&ids);
        assert!(encoded.len() < ids.len() * 2);
    }

    #[test]
    fn frame_of_reference_rejects_garbage() {
        assert!(IntSequenceCodec::decode_frame_of_reference(&[]).is_err());
        assert!(IntSequenceCodec::decode_frame_of_reference(&[3, 0, 33]).is_err());
        let mut encoded = IntSequenceCodec::encode_frame_of_reference(&[1, 1000, 2]);
        encoded.truncate(encoded.len() - 1);
        assert!(IntSequenceCodec::decode_frame_of_reference(&encoded).is_err());
    }

    #[test]
    fn run_length_round_trip() {
        let data = b"aaaabbbccddddddddddde";
        let encoded = IntSequenceCodec::encode_run_length(data);
        assert_eq!(
            IntSequenceCodec::decode_run_length(&encoded, data.len()).unwrap(),
            data
        );
        assert!(IntSequenceCodec::decode_run_length(&encoded, data.len() + 1).is_err());
        assert_eq!(
            IntSequenceCodec::decode_run_length(&[], 0).unwrap(),
            Vec::<u8>::new()
        );
    }
}
