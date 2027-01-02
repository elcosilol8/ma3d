//! Deterministic codecs for Ma3d: checksums, the M3DZ container
//! (LZ77 + canonical Huffman), integer-sequence codecs and SHA-256.
//!
//! This crate is the Rust migration of the Kotlin `dev.ma3d.core`
//! compression code (`Compression.kt`: `Checksums`, `Ma3dDeflate`,
//! `IntSequenceCodec`) behind the same observable contract, per ADR-0044:
//! same inputs produce byte-identical outputs on every platform, which
//! replays, lockstep checks and content addressing rely on. The shared
//! equivalence vectors live in `native/equivalence/codecs.json` and are
//! executed by both this crate's tests and (once wired by the
//! coordinator) the Kotlin test suite.
//!
//! Errors are typed values ([`CodecError`]), never panics: corrupt or
//! truncated input is data, not a bug. This matches the engine rule
//! "typed results, no exceptions" (ADR-0029) across the FFI boundary.

pub mod base64;
pub mod deflate;
pub mod delta;
pub mod intseq;
pub mod json;
pub mod lz4;
pub mod sha256;

pub use deflate::{compress, decompress, MAX_DECOMPRESSED_BYTES};
pub use intseq::IntSequenceCodec;

/// Typed failure for every codec operation in this crate.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CodecError {
    /// Container magic is not `M3DZ`.
    BadMagic,
    /// Container format version this build does not understand.
    UnsupportedVersion(u8),
    /// Declared original size is outside the supported range.
    DeclaredSizeOutOfRange(u64),
    /// Input ended before the format said it should.
    UnexpectedEnd,
    /// A LEB128/varint value overflowed 64 bits.
    VarintTooLarge,
    /// Huffman alphabet with no symbols at all.
    EmptyHuffmanAlphabet,
    /// Bit stream contains a code the alphabet does not define.
    InvalidHuffmanCode,
    /// Literal/length symbol outside the defined range.
    InvalidSymbol(u32),
    /// Match distance points before the start of the output.
    DistanceBeyondStart { distance: usize, written: usize },
    /// Decoded data overruns the declared original size.
    OutputOverrun,
    /// Stream ended before producing the declared original size.
    StreamEndedEarly { written: usize, expected: usize },
    /// CRC-32 of the decoded data does not match the container header.
    CrcMismatch,
    /// Frame-of-reference header is inconsistent (count or bit width).
    InvalidFrameOfReference(&'static str),
    /// Run-length stream overruns the expected output size.
    RunLengthOverrun,
    /// Caller asked for more values than the input can provide.
    TruncatedInput,
}

impl std::fmt::Display for CodecError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::BadMagic => write!(f, "bad magic, not an M3DZ container"),
            Self::UnsupportedVersion(v) => write!(f, "unsupported M3DZ version {v}"),
            Self::DeclaredSizeOutOfRange(n) => {
                write!(f, "declared size {n} out of supported range")
            }
            Self::UnexpectedEnd => write!(f, "unexpected end of container"),
            Self::VarintTooLarge => write!(f, "LEB128 value too large"),
            Self::EmptyHuffmanAlphabet => write!(f, "empty Huffman alphabet"),
            Self::InvalidHuffmanCode => write!(f, "invalid Huffman code in stream"),
            Self::InvalidSymbol(s) => write!(f, "invalid literal/length symbol {s}"),
            Self::DistanceBeyondStart { distance, written } => {
                write!(
                    f,
                    "distance {distance} beyond start of output ({written} written)"
                )
            }
            Self::OutputOverrun => write!(f, "decoded data overruns declared size"),
            Self::StreamEndedEarly { written, expected } => {
                write!(f, "stream ended at {written} of {expected} bytes")
            }
            Self::CrcMismatch => write!(f, "CRC-32 mismatch"),
            Self::InvalidFrameOfReference(why) => {
                write!(f, "invalid frame-of-reference stream: {why}")
            }
            Self::RunLengthOverrun => write!(f, "run length overruns output"),
            Self::TruncatedInput => write!(f, "truncated input"),
        }
    }
}

impl std::error::Error for CodecError {}

/// Result alias for codec operations.
pub type CodecResult<T> = Result<T, CodecError>;

const fn build_crc_table() -> [u32; 256] {
    let mut table = [0u32; 256];
    let mut i = 0;
    while i < 256 {
        let mut value = i as u32;
        let mut bit = 0;
        while bit < 8 {
            value = if value & 1 != 0 {
                (value >> 1) ^ 0xEDB8_8320
            } else {
                value >> 1
            };
            bit += 1;
        }
        table[i] = value;
        i += 1;
    }
    table
}

static CRC_TABLE: [u32; 256] = build_crc_table();

/// Checksums shared by containers, packets and content addressing.
/// Bit-exact ports of Kotlin `Checksums`.
pub mod checksums {
    use super::CRC_TABLE;

    /// CRC-32 (IEEE 802.3 polynomial), the value stored in M3DZ containers.
    /// Kotlin returns it as a signed `Int`; the bit pattern is identical.
    #[must_use]
    pub fn crc32(data: &[u8]) -> u32 {
        let mut crc = !0u32;
        for &byte in data {
            crc = (crc >> 8) ^ CRC_TABLE[((crc ^ u32::from(byte)) & 0xFF) as usize];
        }
        crc ^ !0u32
    }

    /// Incremental CRC-32 for streaming writers (asset cooking, saves).
    #[derive(Debug, Clone)]
    pub struct Crc32 {
        state: u32,
    }

    impl Default for Crc32 {
        fn default() -> Self {
            Self::new()
        }
    }

    impl Crc32 {
        #[must_use]
        pub fn new() -> Self {
            Self { state: !0u32 }
        }

        pub fn update(&mut self, data: &[u8]) {
            let mut crc = self.state;
            for &byte in data {
                crc = (crc >> 8) ^ CRC_TABLE[((crc ^ u32::from(byte)) & 0xFF) as usize];
            }
            self.state = crc;
        }

        #[must_use]
        pub fn finish(&self) -> u32 {
            self.state ^ !0u32
        }
    }

    /// Adler-32, cheap enough for per-packet integrity where CRC is overkill.
    #[must_use]
    pub fn adler32(data: &[u8]) -> u32 {
        let mut a: u32 = 1;
        let mut b: u32 = 0;
        let mut index = 0;
        while index < data.len() {
            let chunk_end = (index + 5552).min(data.len());
            while index < chunk_end {
                a += u32::from(data[index]);
                b += a;
                index += 1;
            }
            a %= 65521;
            b %= 65521;
        }
        (b << 16) | a
    }

    /// FNV-1a 64-bit, for hash tables and content addressing of small blobs.
    /// Kotlin returns it as a signed `Long`; the bit pattern is identical.
    #[must_use]
    pub fn fnv1a64(data: &[u8]) -> u64 {
        let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
        for &byte in data {
            hash ^= u64::from(byte);
            hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
        }
        hash
    }

    /// FNV-1a 64-bit continued from a previous hash (state hashing folds
    /// fields one at a time; see the physics `state_hash`).
    #[must_use]
    pub fn fnv1a64_mix(mut hash: u64, value: u64) -> u64 {
        let mut v = value;
        for _ in 0..8 {
            hash ^= v & 0xFF;
            hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
            v >>= 8;
        }
        hash
    }

    /// FNV-1a offset basis, the seed every Ma3d state hash starts from.
    pub const FNV_OFFSET: u64 = 0xcbf2_9ce4_8422_2325;
}

/// Unsigned LEB128 helpers shared by the container and sequence codecs.
pub mod varint {
    use super::{CodecError, CodecResult};

    /// Appends `value` as unsigned LEB128.
    pub fn write_uleb128(out: &mut Vec<u8>, mut value: u64) {
        loop {
            let low = (value & 0x7F) as u8;
            value >>= 7;
            if value == 0 {
                out.push(low);
                return;
            }
            out.push(low | 0x80);
        }
    }

    /// Encoded length of `value` as unsigned LEB128, in bytes.
    #[must_use]
    pub fn uleb128_len(mut value: u64) -> usize {
        let mut len = 1;
        while value >= 0x80 {
            value >>= 7;
            len += 1;
        }
        len
    }

    /// Reads one unsigned LEB128 value, advancing `cursor`.
    pub fn read_uleb128(data: &[u8], cursor: &mut usize) -> CodecResult<u64> {
        let mut result: u64 = 0;
        let mut shift = 0u32;
        loop {
            if *cursor >= data.len() {
                return Err(CodecError::UnexpectedEnd);
            }
            let byte = data[*cursor];
            *cursor += 1;
            if shift >= 64 {
                return Err(CodecError::VarintTooLarge);
            }
            result |= u64::from(byte & 0x7F) << shift;
            if byte & 0x80 == 0 {
                return Ok(result);
            }
            shift += 7;
            if shift > 63 {
                return Err(CodecError::VarintTooLarge);
            }
        }
    }

    /// Zigzag encode: small-magnitude signed values become small unsigned.
    #[must_use]
    pub fn zigzag_encode(value: i32) -> u32 {
        ((value << 1) ^ (value >> 31)) as u32
    }

    /// Inverse of [`zigzag_encode`].
    #[must_use]
    pub fn zigzag_decode(value: u32) -> i32 {
        ((value >> 1) as i32) ^ -((value & 1) as i32)
    }

    /// Zigzag encode for 64-bit values (snapshot deltas, tick counts).
    #[must_use]
    pub fn zigzag_encode64(value: i64) -> u64 {
        ((value << 1) ^ (value >> 63)) as u64
    }

    /// Inverse of [`zigzag_encode64`].
    #[must_use]
    pub fn zigzag_decode64(value: u64) -> i64 {
        ((value >> 1) as i64) ^ -((value & 1) as i64)
    }
}

#[cfg(test)]
mod tests {
    use super::checksums::*;
    use super::varint::*;

    #[test]
    fn crc32_known_vectors() {
        // Standard CRC-32 check values.
        assert_eq!(crc32(b""), 0);
        assert_eq!(crc32(b"123456789"), 0xCBF4_3926);
        assert_eq!(crc32(b"abc"), 0x3524_41C2);
        assert_eq!(
            crc32(b"The quick brown fox jumps over the lazy dog"),
            0x414F_A339
        );
    }

    #[test]
    fn crc32_incremental_matches_one_shot() {
        let data: Vec<u8> = (0..10_000u32).map(|i| (i * 31 % 251) as u8).collect();
        let mut inc = Crc32::new();
        for chunk in data.chunks(97) {
            inc.update(chunk);
        }
        assert_eq!(inc.finish(), crc32(&data));
    }

    #[test]
    fn adler32_known_vectors() {
        assert_eq!(adler32(b""), 1);
        assert_eq!(adler32(b"Wikipedia"), 0x11E6_0398);
        assert_eq!(adler32(b"123456789"), 0x091E_01DE);
    }

    #[test]
    fn fnv1a64_known_vectors() {
        assert_eq!(fnv1a64(b""), FNV_OFFSET);
        assert_eq!(fnv1a64(b"a"), 0xaf63_dc4c_8601_ec8c);
        assert_eq!(fnv1a64(b"foobar"), 0x8594_4171_f739_67e8);
    }

    #[test]
    fn varint_round_trip_edges() {
        for value in [0u64, 1, 63, 127, 128, 300, 16_384, u64::MAX, 1 << 63] {
            let mut buf = Vec::new();
            write_uleb128(&mut buf, value);
            assert_eq!(buf.len(), uleb128_len(value));
            let mut cursor = 0;
            assert_eq!(read_uleb128(&buf, &mut cursor).unwrap(), value);
            assert_eq!(cursor, buf.len());
        }
    }

    #[test]
    fn varint_rejects_truncated_and_overlong() {
        let mut cursor = 0;
        assert!(read_uleb128(&[0x80], &mut cursor).is_err());
        let mut cursor = 0;
        assert!(read_uleb128(&[0xFF; 12], &mut cursor).is_err());
    }

    #[test]
    fn zigzag_round_trip() {
        for v in [0i32, -1, 1, -2, 2, i32::MIN, i32::MAX, -123_456] {
            assert_eq!(zigzag_decode(zigzag_encode(v)), v);
        }
        assert_eq!(zigzag_encode(-1), 1);
        assert_eq!(zigzag_encode(1), 2);
        for v in [0i64, -1, i64::MIN, i64::MAX] {
            assert_eq!(zigzag_decode64(zigzag_encode64(v)), v);
        }
    }
}
