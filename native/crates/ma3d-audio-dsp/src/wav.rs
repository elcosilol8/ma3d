//! WAV (RIFF) encode/decode for PCM16, PCM24 and float32 — the
//! interchange format for recorded takes, exported mixes and test
//! fixtures. Std-only, strict about chunk sizes (a truncated file
//! is a typed error, never a panic or a silent short read), and
//! tolerant of extra chunks (`LIST`, `fact`, `bext`, ...) between
//! `fmt ` and `data`, as real DAW exports contain them.

use super::{DspError, DspResult};

/// Sample encoding of a WAV file.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum WavFormat {
    Pcm16,
    Pcm24,
    Float32,
}

impl WavFormat {
    #[must_use]
    pub fn bytes_per_sample(self) -> usize {
        match self {
            Self::Pcm16 => 2,
            Self::Pcm24 => 3,
            Self::Float32 => 4,
        }
    }

    fn format_tag(self) -> u16 {
        match self {
            Self::Pcm16 | Self::Pcm24 => 1,
            Self::Float32 => 3,
        }
    }

    fn bits_per_sample(self) -> u16 {
        match self {
            Self::Pcm16 => 16,
            Self::Pcm24 => 24,
            Self::Float32 => 32,
        }
    }
}

/// Decoded WAV: interleaved `f32` samples in [-1, 1] (float files
/// may exceed that; values are preserved as stored).
#[derive(Debug, Clone, PartialEq)]
pub struct WavData {
    pub sample_rate: i32,
    pub channels: u16,
    pub format: WavFormat,
    pub samples: Vec<f32>,
}

impl WavData {
    #[must_use]
    pub fn frames(&self) -> usize {
        if self.channels == 0 {
            0
        } else {
            self.samples.len() / self.channels as usize
        }
    }

    #[must_use]
    pub fn duration_seconds(&self) -> f64 {
        if self.sample_rate <= 0 {
            0.0
        } else {
            self.frames() as f64 / f64::from(self.sample_rate)
        }
    }

    /// Deinterleaves one channel.
    #[must_use]
    pub fn channel(&self, index: u16) -> Vec<f32> {
        if index >= self.channels {
            return Vec::new();
        }
        self.samples
            .iter()
            .skip(index as usize)
            .step_by(self.channels as usize)
            .copied()
            .collect()
    }
}

fn write_u16(out: &mut Vec<u8>, value: u16) {
    out.extend_from_slice(&value.to_le_bytes());
}

fn write_u32(out: &mut Vec<u8>, value: u32) {
    out.extend_from_slice(&value.to_le_bytes());
}

/// Encodes interleaved samples as a canonical WAV file. PCM output
/// clamps to [-1, 1]; float output preserves values.
pub fn encode_wav(
    samples: &[f32],
    sample_rate: i32,
    channels: u16,
    format: WavFormat,
) -> DspResult<Vec<u8>> {
    if sample_rate <= 0 {
        return Err(DspError("wav sampleRate must be > 0"));
    }
    if channels == 0 {
        return Err(DspError("wav channels must be > 0"));
    }
    if samples.len() % channels as usize != 0 {
        return Err(DspError("wav samples must divide into whole frames"));
    }
    let bytes_per_sample = format.bytes_per_sample();
    let data_len = samples.len() * bytes_per_sample;
    let block_align = channels as usize * bytes_per_sample;
    let byte_rate = sample_rate as usize * block_align;
    let mut out = Vec::with_capacity(44 + data_len);
    out.extend_from_slice(b"RIFF");
    write_u32(&mut out, (36 + data_len) as u32);
    out.extend_from_slice(b"WAVE");
    out.extend_from_slice(b"fmt ");
    write_u32(&mut out, 16);
    write_u16(&mut out, format.format_tag());
    write_u16(&mut out, channels);
    write_u32(&mut out, sample_rate as u32);
    write_u32(&mut out, byte_rate as u32);
    write_u16(&mut out, block_align as u16);
    write_u16(&mut out, format.bits_per_sample());
    out.extend_from_slice(b"data");
    write_u32(&mut out, data_len as u32);
    for &sample in samples {
        match format {
            WavFormat::Pcm16 => {
                let value = (sample.clamp(-1.0, 1.0) * 32_767.0).round() as i16;
                out.extend_from_slice(&value.to_le_bytes());
            }
            WavFormat::Pcm24 => {
                let value = (sample.clamp(-1.0, 1.0) * 8_388_607.0).round() as i32;
                out.extend_from_slice(&value.to_le_bytes()[..3]);
            }
            WavFormat::Float32 => {
                out.extend_from_slice(&sample.to_le_bytes());
            }
        }
    }
    Ok(out)
}

fn read_u16(bytes: &[u8], offset: usize) -> DspResult<u16> {
    bytes
        .get(offset..offset + 2)
        .map(|slice| u16::from_le_bytes([slice[0], slice[1]]))
        .ok_or(DspError("wav truncated"))
}

fn read_u32(bytes: &[u8], offset: usize) -> DspResult<u32> {
    bytes
        .get(offset..offset + 4)
        .map(|slice| u32::from_le_bytes([slice[0], slice[1], slice[2], slice[3]]))
        .ok_or(DspError("wav truncated"))
}

/// Decodes a WAV file. Supports PCM16/24 and float32, skips unknown
/// chunks, and rejects truncated or inconsistent files.
pub fn decode_wav(bytes: &[u8]) -> DspResult<WavData> {
    if bytes.len() < 44 {
        return Err(DspError("wav too short"));
    }
    if &bytes[0..4] != b"RIFF" || &bytes[8..12] != b"WAVE" {
        return Err(DspError("wav missing RIFF/WAVE header"));
    }
    let mut offset = 12usize;
    let mut format: Option<(WavFormat, u16, i32)> = None;
    let mut data_range: Option<(usize, usize)> = None;
    while offset + 8 <= bytes.len() {
        let chunk_id = &bytes[offset..offset + 4];
        let chunk_len = read_u32(bytes, offset + 4)? as usize;
        let chunk_start = offset + 8;
        let chunk_end = chunk_start
            .checked_add(chunk_len)
            .ok_or(DspError("wav chunk overflow"))?;
        if chunk_end > bytes.len() {
            return Err(DspError("wav chunk extends past end of file"));
        }
        match chunk_id {
            b"fmt " => {
                if chunk_len < 16 {
                    return Err(DspError("wav fmt chunk too short"));
                }
                let tag = read_u16(bytes, chunk_start)?;
                let channels = read_u16(bytes, chunk_start + 2)?;
                let sample_rate = read_u32(bytes, chunk_start + 4)? as i32;
                let bits = read_u16(bytes, chunk_start + 14)?;
                let parsed = match (tag, bits) {
                    (1, 16) => WavFormat::Pcm16,
                    (1, 24) => WavFormat::Pcm24,
                    (3, 32) => WavFormat::Float32,
                    _ => return Err(DspError("wav format not supported (PCM16/24, float32)")),
                };
                if channels == 0 || sample_rate <= 0 {
                    return Err(DspError("wav channels/sampleRate must be > 0"));
                }
                format = Some((parsed, channels, sample_rate));
            }
            b"data" => {
                data_range = Some((chunk_start, chunk_end));
                break;
            }
            _ => {}
        }
        // Chunks are word-aligned: odd lengths carry a pad byte.
        offset = chunk_end + (chunk_len % 2);
    }
    let (format, channels, sample_rate) = format.ok_or(DspError("wav missing fmt chunk"))?;
    let (start, end) = data_range.ok_or(DspError("wav missing data chunk"))?;
    let bytes_per_sample = format.bytes_per_sample();
    let frame_bytes = bytes_per_sample * channels as usize;
    if (end - start) % frame_bytes != 0 {
        return Err(DspError("wav data does not divide into whole frames"));
    }
    let mut samples = Vec::with_capacity((end - start) / bytes_per_sample);
    let mut cursor = start;
    while cursor < end {
        let sample = match format {
            WavFormat::Pcm16 => {
                let value = i16::from_le_bytes([bytes[cursor], bytes[cursor + 1]]);
                f32::from(value) / 32_767.0
            }
            WavFormat::Pcm24 => {
                let value = i32::from_le_bytes([
                    bytes[cursor],
                    bytes[cursor + 1],
                    bytes[cursor + 2],
                    if bytes[cursor + 2] & 0x80 != 0 {
                        0xFF
                    } else {
                        0
                    },
                ]);
                value as f32 / 8_388_607.0
            }
            WavFormat::Float32 => f32::from_le_bytes([
                bytes[cursor],
                bytes[cursor + 1],
                bytes[cursor + 2],
                bytes[cursor + 3],
            ]),
        };
        samples.push(sample);
        cursor += bytes_per_sample;
    }
    Ok(WavData {
        sample_rate,
        channels,
        format,
        samples,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trip_all_formats() {
        let samples: Vec<f32> = (0..4800).map(|i| (i as f32 * 0.01).sin() * 0.75).collect();
        for format in [WavFormat::Pcm16, WavFormat::Pcm24, WavFormat::Float32] {
            let bytes = encode_wav(&samples, 48_000, 2, format).unwrap();
            assert_eq!(&bytes[0..4], b"RIFF");
            let decoded = decode_wav(&bytes).unwrap();
            assert_eq!(decoded.sample_rate, 48_000);
            assert_eq!(decoded.channels, 2);
            assert_eq!(decoded.format, format);
            assert_eq!(decoded.frames(), 2400);
            let tolerance = match format {
                WavFormat::Pcm16 => 1.0 / 32_767.0,
                WavFormat::Pcm24 => 1.0 / 8_388_607.0,
                WavFormat::Float32 => 0.0,
            };
            for (a, b) in samples.iter().zip(decoded.samples.iter()) {
                assert!((a - b).abs() <= tolerance + 1e-9, "{format:?}: {a} vs {b}");
            }
            assert!((decoded.duration_seconds() - 0.05).abs() < 1e-9);
            assert_eq!(decoded.channel(0).len(), 2400);
            assert!(decoded.channel(2).is_empty(), "channel 2 must be empty");
        }
    }

    #[test]
    fn extra_chunks_are_skipped() {
        let samples = vec![0.0f32, 0.5, -0.5, 1.0];
        let mut bytes = encode_wav(&samples, 44_100, 1, WavFormat::Pcm16).unwrap();
        // Insert a LIST chunk (odd length, padded) before data.
        let data_pos = bytes.windows(4).position(|w| w == b"data").unwrap();
        let mut list = Vec::new();
        list.extend_from_slice(b"LIST");
        list.extend_from_slice(&5u32.to_le_bytes());
        list.extend_from_slice(b"hello");
        list.push(0); // pad
        let tail = bytes.split_off(data_pos);
        bytes.extend_from_slice(&list);
        bytes.extend_from_slice(&tail);
        let decoded = decode_wav(&bytes).unwrap();
        assert_eq!(decoded.samples.len(), 4);
        assert!((decoded.samples[3] - 1.0).abs() < 1e-4);
    }

    #[test]
    fn corrupt_files_are_typed_errors() {
        assert!(decode_wav(&[]).is_err());
        assert!(decode_wav(b"NOPE not a wav file at all, padding padding").is_err());
        let mut bytes = encode_wav(&[0.0f32; 100], 48_000, 1, WavFormat::Pcm16).unwrap();
        bytes.truncate(60);
        assert!(decode_wav(&bytes).is_err());
        assert!(encode_wav(&[0.0; 3], 48_000, 2, WavFormat::Pcm16).is_err());
        assert!(encode_wav(&[0.0; 4], 0, 2, WavFormat::Pcm16).is_err());
        assert!(encode_wav(&[0.0; 4], 48_000, 0, WavFormat::Pcm16).is_err());
    }

    #[test]
    fn pcm_clamps_and_float_preserves() {
        let bytes = encode_wav(&[2.0f32, -2.0], 48_000, 1, WavFormat::Pcm16).unwrap();
        let decoded = decode_wav(&bytes).unwrap();
        assert!((decoded.samples[0] - 1.0).abs() < 1e-4);
        assert!((decoded.samples[1] + 1.0).abs() < 1e-4);
        let bytes = encode_wav(&[2.0f32, -2.0], 48_000, 1, WavFormat::Float32).unwrap();
        let decoded = decode_wav(&bytes).unwrap();
        assert_eq!(decoded.samples, vec![2.0, -2.0]);
    }
}
