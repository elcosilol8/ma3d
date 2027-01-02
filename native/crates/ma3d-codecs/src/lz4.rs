//! LZ4 block format (the raw block codec, not the frame format):
//! the fast compression used for save-game blobs, network snapshots
//! and asset streaming where decompression speed matters more than
//! ratio. Implemented from the LZ4 block specification so blocks
//! interchange with any conforming LZ4 implementation.
//!
//! Format recap: a block is a sequence of sequences. Each sequence
//! starts with a token byte: high nibble = literal length (15 means
//! "read extension bytes, summing, until a byte < 255"), then the
//! literals, then — unless the block ends — a 2-byte little-endian
//! match offset, then low nibble = match length - 4 (15 means
//! extension bytes again). The last sequence contains literals only.

use super::{CodecError, CodecResult};

const MIN_MATCH: usize = 4;
const MAX_OFFSET: usize = 65_535;
/// Hash table size for the match finder (12-bit hash of 4 bytes).
const HASH_BITS: u32 = 12;
const HASH_SIZE: usize = 1 << HASH_BITS;
/// Refuse absurd declared outputs (zip-bomb guard), matching the
/// M3DZ container limit philosophy.
pub const MAX_LZ4_DECOMPRESSED_BYTES: usize = 256 * 1024 * 1024;

fn hash4(bytes: &[u8], at: usize) -> usize {
    let value = u32::from_le_bytes([bytes[at], bytes[at + 1], bytes[at + 2], bytes[at + 3]]);
    ((value.wrapping_mul(2_654_435_761)) >> (32 - HASH_BITS)) as usize
}

fn write_length(out: &mut Vec<u8>, mut length: usize) {
    while length >= 255 {
        out.push(255);
        length -= 255;
    }
    out.push(length as u8);
}

/// Worst-case compressed size for `input_len` bytes (all literals).
#[must_use]
pub fn max_compressed_len(input_len: usize) -> usize {
    input_len + input_len / 255 + 16
}

/// Compresses one LZ4 block. Deterministic: same input, same block.
#[must_use]
pub fn compress_block(input: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(max_compressed_len(input.len()));
    if input.len() < MIN_MATCH + 1 {
        // Too small to match: one literal-only sequence.
        write_literal_sequence(&mut out, input);
        return out;
    }
    let mut table = vec![usize::MAX; HASH_SIZE];
    let mut anchor = 0usize; // start of pending literals
    let mut pos = 0usize;
    // Matches may not start in the last 12 bytes nor extend into
    // the last 5 (spec end conditions), so decoders can use fast
    // wide copies. We keep a safety margin of the same shape.
    let match_limit = input.len().saturating_sub(12);
    while pos < match_limit {
        let hash = hash4(input, pos);
        let candidate = table[hash];
        table[hash] = pos;
        if candidate == usize::MAX
            || pos - candidate > MAX_OFFSET
            || input[candidate..candidate + MIN_MATCH] != input[pos..pos + MIN_MATCH]
        {
            pos += 1;
            continue;
        }
        // Extend the match as far as possible (not into last 5 bytes).
        let max_match_end = input.len() - 5;
        let mut match_len = MIN_MATCH;
        while pos + match_len < max_match_end
            && input[candidate + match_len] == input[pos + match_len]
        {
            match_len += 1;
        }
        // Emit sequence: literals since anchor, then the match.
        let literal_len = pos - anchor;
        let match_code = match_len - MIN_MATCH;
        let token = ((literal_len.min(15) as u8) << 4) | (match_code.min(15) as u8);
        out.push(token);
        if literal_len >= 15 {
            write_length(&mut out, literal_len - 15);
        }
        out.extend_from_slice(&input[anchor..pos]);
        out.extend_from_slice(&((pos - candidate) as u16).to_le_bytes());
        if match_code >= 15 {
            write_length(&mut out, match_code - 15);
        }
        pos += match_len;
        anchor = pos;
        // Seed the table inside the match tail so following bytes
        // can match against it (standard LZ4 acceleration).
        if pos >= 2 && pos + MIN_MATCH <= input.len() {
            table[hash4(input, pos - 2)] = pos - 2;
        }
    }
    write_literal_sequence(&mut out, &input[anchor..]);
    out
}

fn write_literal_sequence(out: &mut Vec<u8>, literals: &[u8]) {
    let len = literals.len();
    out.push((len.min(15) as u8) << 4);
    if len >= 15 {
        write_length(out, len - 15);
    }
    out.extend_from_slice(literals);
}

fn read_length(input: &[u8], cursor: &mut usize, initial: usize) -> CodecResult<usize> {
    let mut length = initial;
    if initial == 15 {
        loop {
            let byte = *input.get(*cursor).ok_or(CodecError::UnexpectedEnd)?;
            *cursor += 1;
            length += byte as usize;
            if length > MAX_LZ4_DECOMPRESSED_BYTES {
                return Err(CodecError::OutputOverrun);
            }
            if byte != 255 {
                break;
            }
        }
    }
    Ok(length)
}

/// Decompresses one LZ4 block, expecting exactly `expected_len`
/// output bytes (the block format does not store the size; callers
/// keep it in their container header, as LZ4 frame does).
pub fn decompress_block(input: &[u8], expected_len: usize) -> CodecResult<Vec<u8>> {
    if expected_len > MAX_LZ4_DECOMPRESSED_BYTES {
        return Err(CodecError::DeclaredSizeOutOfRange(expected_len as u64));
    }
    let mut out: Vec<u8> = Vec::with_capacity(expected_len);
    let mut cursor = 0usize;
    while cursor < input.len() {
        let token = input[cursor];
        cursor += 1;
        let literal_len = read_length(input, &mut cursor, (token >> 4) as usize)?;
        if cursor + literal_len > input.len() {
            return Err(CodecError::UnexpectedEnd);
        }
        if out.len() + literal_len > expected_len {
            return Err(CodecError::OutputOverrun);
        }
        out.extend_from_slice(&input[cursor..cursor + literal_len]);
        cursor += literal_len;
        if cursor >= input.len() {
            break; // last sequence: literals only
        }
        if cursor + 2 > input.len() {
            return Err(CodecError::UnexpectedEnd);
        }
        let offset = usize::from(u16::from_le_bytes([input[cursor], input[cursor + 1]]));
        cursor += 2;
        if offset == 0 || offset > out.len() {
            return Err(CodecError::DistanceBeyondStart {
                distance: offset,
                written: out.len(),
            });
        }
        let match_len = read_length(input, &mut cursor, (token & 0x0F) as usize)? + MIN_MATCH;
        if out.len() + match_len > expected_len {
            return Err(CodecError::OutputOverrun);
        }
        // Byte-by-byte copy: matches may overlap the output tail.
        let start = out.len() - offset;
        for i in 0..match_len {
            let byte = out[start + i];
            out.push(byte);
        }
    }
    if out.len() != expected_len {
        return Err(CodecError::StreamEndedEarly {
            written: out.len(),
            expected: expected_len,
        });
    }
    Ok(out)
}

/// Self-describing wrapper used by Ma3d containers: 4-byte
/// little-endian original length + LZ4 block.
#[must_use]
pub fn compress_framed(input: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(4 + max_compressed_len(input.len()));
    out.extend_from_slice(&(input.len() as u32).to_le_bytes());
    out.extend_from_slice(&compress_block(input));
    out
}

pub fn decompress_framed(input: &[u8]) -> CodecResult<Vec<u8>> {
    if input.len() < 4 {
        return Err(CodecError::UnexpectedEnd);
    }
    let expected = u32::from_le_bytes([input[0], input[1], input[2], input[3]]) as usize;
    decompress_block(&input[4..], expected)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn round_trip(data: &[u8]) {
        let compressed = compress_block(data);
        let restored = decompress_block(&compressed, data.len()).unwrap();
        assert_eq!(restored, data);
        let framed = compress_framed(data);
        assert_eq!(decompress_framed(&framed).unwrap(), data);
    }

    #[test]
    fn round_trips_various_inputs() {
        round_trip(&[]);
        round_trip(&[42]);
        round_trip(b"hello hello hello hello hello");
        round_trip(&vec![7u8; 100_000]);
        let text: Vec<u8> = (0..50_000u32)
            .map(|i| b"the quick brown fox jumps over the lazy dog. "[(i % 45) as usize])
            .collect();
        round_trip(&text);
        // Incompressible pseudo-random data.
        let mut state = 0xDEAD_BEEFu32;
        let random: Vec<u8> = (0..20_000)
            .map(|_| {
                state ^= state << 13;
                state ^= state >> 17;
                state ^= state << 5;
                (state >> 24) as u8
            })
            .collect();
        round_trip(&random);
        let compressed = compress_block(&random);
        assert!(compressed.len() <= max_compressed_len(random.len()));
    }

    #[test]
    fn compressible_data_actually_shrinks() {
        let data = vec![0u8; 10_000];
        let compressed = compress_block(&data);
        assert!(compressed.len() < 200, "len {}", compressed.len());
        let text: Vec<u8> = b"Ma3d Rotlang "
            .iter()
            .copied()
            .cycle()
            .take(20_000)
            .collect();
        assert!(compress_block(&text).len() < 2_000);
    }

    #[test]
    fn spec_example_block_decodes() {
        // Hand-built block: literals "abcd", match offset 4 len 8
        // (token 0x44), final literals "ef" (token 0x20).
        let block = [
            0x44, b'a', b'b', b'c', b'd', 4, 0, // abcd + copy 8 from -4
            0x20, b'e', b'f',
        ];
        let decoded = decompress_block(&block, 14).unwrap();
        assert_eq!(
            decoded,
            b"abcdabcdabcd"
                .iter()
                .chain(b"ef")
                .copied()
                .collect::<Vec<_>>()
        );
    }

    #[test]
    fn corrupt_blocks_are_typed_errors() {
        // Offset beyond start.
        assert!(decompress_block(&[0x10, b'a', 5, 0], 10).is_err());
        // Zero offset.
        assert!(decompress_block(&[0x10, b'a', 0, 0], 10).is_err());
        // Truncated literals.
        assert!(decompress_block(&[0x50, b'a'], 10).is_err());
        // Wrong expected length.
        let compressed = compress_block(b"hello world hello world");
        assert!(decompress_block(&compressed, 999).is_err());
        assert!(decompress_block(&compressed, 3).is_err());
        assert!(decompress_framed(&[1, 2]).is_err());
    }
}
