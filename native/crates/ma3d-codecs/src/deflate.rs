//! M3DZ container: LZ77 matcher (hash chains over a 32 KiB window)
//! feeding canonical Huffman codes for literals/lengths and distances,
//! in the spirit of DEFLATE but with a simpler, fully documented
//! container so every platform produces byte-identical output for the
//! same input.
//!
//! This is a line-for-line semantic port of Kotlin `Ma3dDeflate`
//! (`core/.../Compression.kt`). The encoder must never depend on
//! hash-map iteration order or wall-clock budgets: tokenization, the
//! length-limited Huffman construction (frequency halving on overflow)
//! and tie-breaking all match the Kotlin original exactly, which the
//! shared vectors in `native/equivalence/codecs.json` pin down.
//!
//! Container layout (all integers little-endian unless noted):
//! magic `M3DZ`, version byte, original size as unsigned LEB128,
//! CRC-32 of the original data (4 bytes), then one Huffman block:
//! 288 literal/length code lengths packed as nibbles, 32 distance code
//! lengths as nibbles, then the bit stream (LSB-first) of tokens
//! terminated by the end-of-block symbol.

use super::checksums::crc32;
use super::{CodecError, CodecResult};

const WINDOW_SIZE: usize = 32_768;
const MIN_MATCH: usize = 3;
const MAX_MATCH: usize = 258;
const HASH_BITS: u32 = 15;
const HASH_SIZE: usize = 1 << HASH_BITS;
const MAX_CHAIN: usize = 128;
const MAX_CODE_LENGTH: u8 = 15;
const LITERAL_SYMBOLS: usize = 288;
const DISTANCE_SYMBOLS: usize = 32;
const END_OF_BLOCK: usize = 256;
const FORMAT_VERSION: u8 = 1;

/// Upper bound accepted by [`decompress`], guarding against zip-bomb
/// containers. Same value as Kotlin `Ma3dDeflate.MAX_DECOMPRESSED_BYTES`.
pub const MAX_DECOMPRESSED_BYTES: u64 = 512 * 1024 * 1024;

const LENGTH_BASE: [usize; 29] = [
    3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115, 131,
    163, 195, 227, 258,
];
const LENGTH_EXTRA: [u32; 29] = [
    0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0,
];
const DISTANCE_BASE: [usize; 30] = [
    1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513, 769, 1025, 1537,
    2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577,
];
const DISTANCE_EXTRA: [u32; 30] = [
    0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13,
    13,
];

#[derive(Debug, Clone, Copy)]
struct Token {
    literal: u8,
    length: usize,
    distance: usize,
}

/// Compresses `data` into an M3DZ container; empty input round-trips
/// through a valid container. Byte-identical to Kotlin
/// `Ma3dDeflate.compress` for every input.
#[must_use]
pub fn compress(data: &[u8]) -> Vec<u8> {
    let tokens = tokenize(data);
    let mut literal_frequencies = [0u64; LITERAL_SYMBOLS];
    let mut distance_frequencies = [0u64; DISTANCE_SYMBOLS];
    for token in &tokens {
        if token.length == 0 {
            literal_frequencies[token.literal as usize] += 1;
        } else {
            literal_frequencies[257 + length_code(token.length)] += 1;
            distance_frequencies[distance_code(token.distance)] += 1;
        }
    }
    literal_frequencies[END_OF_BLOCK] = 1;
    if distance_frequencies.iter().all(|&f| f == 0) {
        distance_frequencies[0] = 1;
    }
    let literal_lengths = huffman::code_lengths(&literal_frequencies, MAX_CODE_LENGTH);
    let distance_lengths = huffman::code_lengths(&distance_frequencies, MAX_CODE_LENGTH);
    let literal_codes = huffman::canonical_codes(&literal_lengths);
    let distance_codes = huffman::canonical_codes(&distance_lengths);

    let mut out = Vec::with_capacity(data.len() / 2 + 200);
    out.extend_from_slice(b"M3DZ");
    out.push(FORMAT_VERSION);
    super::varint::write_uleb128(&mut out, data.len() as u64);
    out.extend_from_slice(&crc32(data).to_le_bytes());
    write_nibbles(&mut out, &literal_lengths);
    write_nibbles(&mut out, &distance_lengths);
    let mut bits = BitWriter::new(&mut out);
    for token in &tokens {
        if token.length == 0 {
            let symbol = token.literal as usize;
            bits.write_code(literal_codes[symbol], literal_lengths[symbol]);
        } else {
            let length_index = length_code(token.length);
            let symbol = 257 + length_index;
            bits.write_code(literal_codes[symbol], literal_lengths[symbol]);
            if LENGTH_EXTRA[length_index] > 0 {
                bits.write_bits(
                    (token.length - LENGTH_BASE[length_index]) as u32,
                    LENGTH_EXTRA[length_index],
                );
            }
            let distance_index = distance_code(token.distance);
            bits.write_code(
                distance_codes[distance_index],
                distance_lengths[distance_index],
            );
            if DISTANCE_EXTRA[distance_index] > 0 {
                bits.write_bits(
                    (token.distance - DISTANCE_BASE[distance_index]) as u32,
                    DISTANCE_EXTRA[distance_index],
                );
            }
        }
    }
    bits.write_code(literal_codes[END_OF_BLOCK], literal_lengths[END_OF_BLOCK]);
    bits.flush();
    out
}

/// Decompresses a container produced by [`compress`] (or by Kotlin
/// `Ma3dDeflate.compress`), verifying size and CRC-32.
pub fn decompress(container: &[u8]) -> CodecResult<Vec<u8>> {
    let mut reader = ByteReader::new(container);
    let magic = reader.read_bytes(4)?;
    if magic != b"M3DZ" {
        return Err(CodecError::BadMagic);
    }
    let version = reader.read_byte()?;
    if version != FORMAT_VERSION {
        return Err(CodecError::UnsupportedVersion(version));
    }
    let original_size = reader.read_uleb128()?;
    if original_size > MAX_DECOMPRESSED_BYTES {
        return Err(CodecError::DeclaredSizeOutOfRange(original_size));
    }
    let mut expected_crc: u32 = 0;
    for shift in (0..32).step_by(8) {
        expected_crc |= u32::from(reader.read_byte()?) << shift;
    }
    let literal_lengths = read_nibbles(&mut reader, LITERAL_SYMBOLS)?;
    let distance_lengths = read_nibbles(&mut reader, DISTANCE_SYMBOLS)?;
    let literal_decoder = huffman::Decoder::new(&literal_lengths)?;
    let distance_decoder = huffman::Decoder::new(&distance_lengths)?;
    let mut bits = BitReader::new(&mut reader);
    let mut out = vec![0u8; original_size as usize];
    let mut written = 0usize;
    loop {
        let symbol = literal_decoder.decode(&mut bits)?;
        if symbol < END_OF_BLOCK {
            if written >= out.len() {
                return Err(CodecError::OutputOverrun);
            }
            out[written] = symbol as u8;
            written += 1;
        } else if symbol == END_OF_BLOCK {
            if written != out.len() {
                return Err(CodecError::StreamEndedEarly {
                    written,
                    expected: out.len(),
                });
            }
            if crc32(&out) != expected_crc {
                return Err(CodecError::CrcMismatch);
            }
            return Ok(out);
        } else if symbol <= 285 {
            let length_index = symbol - 257;
            if length_index >= LENGTH_BASE.len() {
                return Err(CodecError::InvalidSymbol(symbol as u32));
            }
            let mut length = LENGTH_BASE[length_index];
            if LENGTH_EXTRA[length_index] > 0 {
                length += bits.read_bits(LENGTH_EXTRA[length_index]) as usize;
            }
            let distance_index = distance_decoder.decode(&mut bits)?;
            if distance_index >= DISTANCE_BASE.len() {
                return Err(CodecError::InvalidSymbol(distance_index as u32));
            }
            let mut distance = DISTANCE_BASE[distance_index];
            if DISTANCE_EXTRA[distance_index] > 0 {
                distance += bits.read_bits(DISTANCE_EXTRA[distance_index]) as usize;
            }
            if distance > written {
                return Err(CodecError::DistanceBeyondStart { distance, written });
            }
            if written + length > out.len() {
                return Err(CodecError::OutputOverrun);
            }
            for source in (written - distance..).take(length) {
                out[written] = out[source];
                written += 1;
            }
        } else {
            return Err(CodecError::InvalidSymbol(symbol as u32));
        }
    }
}

fn tokenize(data: &[u8]) -> Vec<Token> {
    let mut tokens = Vec::new();
    if data.is_empty() {
        return tokens;
    }
    let mut heads = vec![-1i64; HASH_SIZE];
    let mut previous = vec![-1i64; data.len()];
    let mut position = 0usize;
    while position < data.len() {
        let mut best_length = 0usize;
        let mut best_distance = 0usize;
        if position + MIN_MATCH <= data.len() {
            let mut candidate = heads[hash(data, position)];
            let mut chain = 0usize;
            while candidate >= 0
                && position - candidate as usize <= WINDOW_SIZE
                && chain < MAX_CHAIN
            {
                let length = match_length(data, candidate as usize, position);
                if length > best_length {
                    best_length = length;
                    best_distance = position - candidate as usize;
                    if length >= MAX_MATCH {
                        break;
                    }
                }
                candidate = previous[candidate as usize];
                chain += 1;
            }
        }
        if best_length >= MIN_MATCH {
            tokens.push(Token {
                literal: 0,
                length: best_length,
                distance: best_distance,
            });
            let end = position + best_length;
            while position < end {
                insert(data, position, &mut heads, &mut previous);
                position += 1;
            }
        } else {
            tokens.push(Token {
                literal: data[position],
                length: 0,
                distance: 0,
            });
            insert(data, position, &mut heads, &mut previous);
            position += 1;
        }
    }
    tokens
}

fn insert(data: &[u8], position: usize, heads: &mut [i64], previous: &mut [i64]) {
    if position + MIN_MATCH > data.len() {
        return;
    }
    let bucket = hash(data, position);
    previous[position] = heads[bucket];
    heads[bucket] = position as i64;
}

fn hash(data: &[u8], position: usize) -> usize {
    let value = (u32::from(data[position]) << 16)
        | (u32::from(data[position + 1]) << 8)
        | u32::from(data[position + 2]);
    // Kotlin: (value * -1640531527) ushr (32 - HASH_BITS), 32-bit wrap.
    (value.wrapping_mul(0x9E37_79B1) >> (32 - HASH_BITS)) as usize
}

fn match_length(data: &[u8], candidate: usize, position: usize) -> usize {
    let limit = MAX_MATCH.min(data.len() - position);
    let mut length = 0;
    while length < limit && data[candidate + length] == data[position + length] {
        length += 1;
    }
    length
}

fn length_code(length: usize) -> usize {
    let mut index = LENGTH_BASE.len() - 1;
    while LENGTH_BASE[index] > length {
        index -= 1;
    }
    index
}

fn distance_code(distance: usize) -> usize {
    let mut index = DISTANCE_BASE.len() - 1;
    while DISTANCE_BASE[index] > distance {
        index -= 1;
    }
    index
}

fn write_nibbles(out: &mut Vec<u8>, lengths: &[u8]) {
    let mut index = 0;
    while index < lengths.len() {
        let low = lengths[index];
        let high = if index + 1 < lengths.len() {
            lengths[index + 1]
        } else {
            0
        };
        out.push(low | (high << 4));
        index += 2;
    }
}

fn read_nibbles(reader: &mut ByteReader<'_>, count: usize) -> CodecResult<Vec<u8>> {
    let mut lengths = vec![0u8; count];
    let mut index = 0;
    while index < count {
        let packed = reader.read_byte()?;
        lengths[index] = packed & 0x0F;
        if index + 1 < count {
            lengths[index + 1] = (packed >> 4) & 0x0F;
        }
        index += 2;
    }
    Ok(lengths)
}

struct ByteReader<'a> {
    data: &'a [u8],
    position: usize,
}

impl<'a> ByteReader<'a> {
    fn new(data: &'a [u8]) -> Self {
        Self { data, position: 0 }
    }

    fn read_byte(&mut self) -> CodecResult<u8> {
        if self.position >= self.data.len() {
            return Err(CodecError::UnexpectedEnd);
        }
        let byte = self.data[self.position];
        self.position += 1;
        Ok(byte)
    }

    fn read_bytes(&mut self, count: usize) -> CodecResult<&'a [u8]> {
        if self.position + count > self.data.len() {
            return Err(CodecError::UnexpectedEnd);
        }
        let out = &self.data[self.position..self.position + count];
        self.position += count;
        Ok(out)
    }

    fn read_uleb128(&mut self) -> CodecResult<u64> {
        let mut cursor = self.position;
        let value = super::varint::read_uleb128(self.data, &mut cursor)?;
        self.position = cursor;
        Ok(value)
    }

    fn has_more(&self) -> bool {
        self.position < self.data.len()
    }
}

struct BitWriter<'a> {
    sink: &'a mut Vec<u8>,
    accumulator: u32,
    bit_count: u32,
}

impl<'a> BitWriter<'a> {
    fn new(sink: &'a mut Vec<u8>) -> Self {
        Self {
            sink,
            accumulator: 0,
            bit_count: 0,
        }
    }

    fn write_bits(&mut self, value: u32, count: u32) {
        self.accumulator |= value << self.bit_count;
        self.bit_count += count;
        while self.bit_count >= 8 {
            self.sink.push((self.accumulator & 0xFF) as u8);
            self.accumulator >>= 8;
            self.bit_count -= 8;
        }
    }

    /// Huffman codes are written most-significant-bit first within the
    /// LSB-first stream (same convention as the Kotlin writer).
    fn write_code(&mut self, code: u32, length: u8) {
        let mut reversed = 0u32;
        for i in 0..length {
            reversed = (reversed << 1) | ((code >> i) & 1);
        }
        self.write_bits(reversed, u32::from(length));
    }

    fn flush(&mut self) {
        if self.bit_count > 0 {
            self.sink.push((self.accumulator & 0xFF) as u8);
            self.accumulator = 0;
            self.bit_count = 0;
        }
    }
}

struct BitReader<'a, 'b> {
    reader: &'a mut ByteReader<'b>,
    accumulator: u32,
    bit_count: u32,
}

impl<'a, 'b> BitReader<'a, 'b> {
    fn new(reader: &'a mut ByteReader<'b>) -> Self {
        Self {
            reader,
            accumulator: 0,
            bit_count: 0,
        }
    }

    fn read_bit(&mut self) -> u32 {
        if self.bit_count == 0 {
            self.accumulator = if self.reader.has_more() {
                u32::from(self.reader.read_byte().unwrap_or(0))
            } else {
                0
            };
            self.bit_count = 8;
        }
        let bit = self.accumulator & 1;
        self.accumulator >>= 1;
        self.bit_count -= 1;
        bit
    }

    fn read_bits(&mut self, count: u32) -> u32 {
        let mut value = 0u32;
        for i in 0..count {
            value |= self.read_bit() << i;
        }
        value
    }
}

/// Canonical Huffman construction shared by both alphabets.
mod huffman {
    use super::super::{CodecError, CodecResult};
    use super::BitReader;

    /// Length-limited code lengths from symbol frequencies. Frequencies
    /// are halved and retried when the natural tree exceeds
    /// `max_length`, which keeps the result deterministic and
    /// near-optimal for skewed inputs (Kotlin `Huffman.codeLengths`).
    pub fn code_lengths(frequencies: &[u64], max_length: u8) -> Vec<u8> {
        let mut lengths = vec![0u8; frequencies.len()];
        let used: Vec<usize> = frequencies
            .iter()
            .enumerate()
            .filter(|(_, &f)| f > 0)
            .map(|(i, _)| i)
            .collect();
        if used.is_empty() {
            return lengths;
        }
        if used.len() == 1 {
            lengths[used[0]] = 1;
            return lengths;
        }
        let mut scaled: Vec<u64> = frequencies.to_vec();
        loop {
            let depths = tree_depths(&scaled);
            if depths.iter().max().copied().unwrap_or(0) <= max_length {
                return depths;
            }
            scaled = scaled
                .iter()
                .map(|&f| if f > 0 { (f / 2).max(1) } else { 0 })
                .collect();
        }
    }

    fn tree_depths(frequencies: &[u64]) -> Vec<u8> {
        let mut depths = vec![0u8; frequencies.len()];
        // Node ids: 0..n-1 leaves, then internal nodes in merge order.
        let mut weights: Vec<u64> = frequencies.to_vec();
        let mut parents: Vec<i64> = vec![-1; frequencies.len()];
        let mut active: Vec<usize> = frequencies
            .iter()
            .enumerate()
            .filter(|(_, &f)| f > 0)
            .map(|(i, _)| i)
            .collect();
        while active.len() > 1 {
            active.sort_by(|&a, &b| weights[a].cmp(&weights[b]).then(a.cmp(&b)));
            let first = active.remove(0);
            let second = active.remove(0);
            let merged = weights.len();
            weights.push(weights[first] + weights[second]);
            parents.push(-1);
            parents[first] = merged as i64;
            parents[second] = merged as i64;
            active.push(merged);
        }
        for (leaf, &frequency) in frequencies.iter().enumerate() {
            if frequency == 0 {
                continue;
            }
            let mut depth = 0u8;
            let mut node = leaf as i64;
            while parents[node as usize] >= 0 {
                depth += 1;
                node = parents[node as usize];
            }
            depths[leaf] = depth;
        }
        depths
    }

    /// Canonical codes: symbols ordered by (length, symbol), codes
    /// assigned incrementally.
    pub fn canonical_codes(lengths: &[u8]) -> Vec<u32> {
        let max_length = lengths.iter().max().copied().unwrap_or(0) as usize;
        let mut bl_count = vec![0u32; max_length + 1];
        for &length in lengths {
            if length > 0 {
                bl_count[length as usize] += 1;
            }
        }
        let mut next_code = vec![0u32; max_length + 1];
        let mut code = 0u32;
        for bits in 1..=max_length {
            code = (code + bl_count[bits - 1]) << 1;
            next_code[bits] = code;
        }
        let mut codes = vec![0u32; lengths.len()];
        for (symbol, &length) in lengths.iter().enumerate() {
            if length > 0 {
                codes[symbol] = next_code[length as usize];
                next_code[length as usize] += 1;
            }
        }
        codes
    }

    /// Bit-by-bit canonical decoder; simple and fast enough for the
    /// payload sizes here (same algorithm as the Kotlin decoder).
    pub struct Decoder {
        counts: Vec<u32>,
        symbols_by_code: Vec<usize>,
        max_length: usize,
    }

    impl Decoder {
        pub fn new(lengths: &[u8]) -> CodecResult<Self> {
            let max_length = lengths.iter().max().copied().unwrap_or(0) as usize;
            if max_length == 0 {
                return Err(CodecError::EmptyHuffmanAlphabet);
            }
            let mut counts = vec![0u32; max_length + 1];
            for &length in lengths {
                if length > 0 {
                    counts[length as usize] += 1;
                }
            }
            let mut offsets = vec![0usize; max_length + 1];
            for bits in 1..max_length {
                offsets[bits + 1] = offsets[bits] + counts[bits] as usize;
            }
            let mut symbols_by_code = vec![0usize; lengths.iter().filter(|&&l| l > 0).count()];
            for (symbol, &length) in lengths.iter().enumerate() {
                if length > 0 {
                    symbols_by_code[offsets[length as usize]] = symbol;
                    offsets[length as usize] += 1;
                }
            }
            Ok(Self {
                counts,
                symbols_by_code,
                max_length,
            })
        }

        pub fn decode(&self, bits: &mut BitReader<'_, '_>) -> CodecResult<usize> {
            let mut code: i64 = 0;
            let mut first: i64 = 0;
            let mut index: i64 = 0;
            for length in 1..=self.max_length {
                code = (code << 1) | i64::from(bits.read_bit());
                let count = i64::from(self.counts[length]);
                if code - first < count {
                    return Ok(self.symbols_by_code[(index + (code - first)) as usize]);
                }
                index += count;
                first = (first + count) << 1;
            }
            Err(CodecError::InvalidHuffmanCode)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn round_trip(data: &[u8]) {
        let packed = compress(data);
        assert_eq!(&packed[0..4], b"M3DZ");
        let back = decompress(&packed).expect("round trip");
        assert_eq!(back, data);
    }

    #[test]
    fn round_trip_empty_and_tiny() {
        round_trip(b"");
        round_trip(b"a");
        round_trip(b"ab");
        round_trip(b"aaa");
        round_trip(&[0u8; 1]);
        round_trip(&[255u8; 300]);
    }

    #[test]
    fn round_trip_text_and_binary() {
        round_trip(b"hello ma3d hello ma3d hello rotlang hello ma3d");
        let mut data = Vec::new();
        for i in 0..50_000u32 {
            data.push(((i * i + i / 7) % 251) as u8);
        }
        round_trip(&data);
        // Incompressible-ish data (xorshift) must still round-trip.
        let mut state = 0x1234_5678u32;
        let random: Vec<u8> = (0..8192)
            .map(|_| {
                state ^= state << 13;
                state ^= state >> 17;
                state ^= state << 5;
                state as u8
            })
            .collect();
        round_trip(&random);
    }

    #[test]
    fn compression_actually_shrinks_repetitive_data() {
        let data = vec![b'x'; 10_000];
        let packed = compress(&data);
        assert!(packed.len() < 400, "packed {} bytes", packed.len());
        let text = b"the quick brown fox jumps over the lazy dog. ".repeat(200);
        assert!(compress(&text).len() < text.len() / 3);
    }

    #[test]
    fn deterministic_output() {
        let data = b"determinism determinism determinism 12345".repeat(50);
        assert_eq!(compress(&data), compress(&data));
    }

    #[test]
    fn rejects_corrupt_containers() {
        assert_eq!(decompress(b"NOPE...."), Err(CodecError::BadMagic));
        assert!(decompress(b"M3").is_err());
        let mut packed = compress(b"some payload some payload");
        packed[4] = 99;
        assert_eq!(decompress(&packed), Err(CodecError::UnsupportedVersion(99)));
        let mut packed = compress(b"some payload some payload");
        let last = packed.len() - 1;
        packed[last] ^= 0xFF;
        assert!(decompress(&packed).is_err());
        let packed = compress(b"truncate me truncate me truncate me");
        assert!(decompress(&packed[..packed.len() / 2]).is_err());
    }

    #[test]
    fn header_layout_matches_spec() {
        let packed = compress(b"abc");
        assert_eq!(&packed[0..4], b"M3DZ");
        assert_eq!(packed[4], 1);
        assert_eq!(packed[5], 3); // ULEB128 size
                                  // CRC-32("abc") little-endian.
        assert_eq!(&packed[6..10], &0x3524_41C2u32.to_le_bytes());
        // 288 literal nibbles = 144 bytes, 32 distance nibbles = 16 bytes.
        assert!(packed.len() > 10 + 144 + 16);
    }
}
