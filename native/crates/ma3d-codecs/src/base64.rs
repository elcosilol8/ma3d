//! Base64 (RFC 4648) standard and URL-safe alphabets, with strict
//! and lenient decoding. Used for embedding binary payloads (save
//! blobs, thumbnails, tokens) in JSON/text channels.
//!
//! Strict mode rejects whitespace, wrong padding and non-alphabet
//! bytes — the mode for verifying untrusted input. Lenient mode
//! skips ASCII whitespace and accepts missing padding — the mode
//! for human-pasted text.

use super::{CodecError, CodecResult};

const STANDARD: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
const URL_SAFE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";

fn encode_with(data: &[u8], alphabet: &[u8; 64], padding: bool) -> String {
    let mut out = String::with_capacity(data.len().div_ceil(3) * 4);
    for chunk in data.chunks(3) {
        let b0 = u32::from(chunk[0]);
        let b1 = u32::from(*chunk.get(1).unwrap_or(&0));
        let b2 = u32::from(*chunk.get(2).unwrap_or(&0));
        let triple = (b0 << 16) | (b1 << 8) | b2;
        out.push(alphabet[(triple >> 18) as usize & 63] as char);
        out.push(alphabet[(triple >> 12) as usize & 63] as char);
        if chunk.len() > 1 {
            out.push(alphabet[(triple >> 6) as usize & 63] as char);
        } else if padding {
            out.push('=');
        }
        if chunk.len() > 2 {
            out.push(alphabet[triple as usize & 63] as char);
        } else if padding {
            out.push('=');
        }
    }
    out
}

/// Standard alphabet with `=` padding.
#[must_use]
pub fn encode(data: &[u8]) -> String {
    encode_with(data, STANDARD, true)
}

/// URL-safe alphabet (`-`/`_`), no padding (JWT-style).
#[must_use]
pub fn encode_url_safe(data: &[u8]) -> String {
    encode_with(data, URL_SAFE, false)
}

fn value_of(byte: u8, url_safe: bool) -> Option<u32> {
    match byte {
        b'A'..=b'Z' => Some(u32::from(byte - b'A')),
        b'a'..=b'z' => Some(u32::from(byte - b'a') + 26),
        b'0'..=b'9' => Some(u32::from(byte - b'0') + 52),
        b'+' if !url_safe => Some(62),
        b'/' if !url_safe => Some(63),
        b'-' if url_safe => Some(62),
        b'_' if url_safe => Some(63),
        _ => None,
    }
}

fn decode_inner(text: &str, url_safe: bool, strict: bool) -> CodecResult<Vec<u8>> {
    let bytes = text.as_bytes();
    let mut values: Vec<u32> = Vec::with_capacity(bytes.len());
    let mut padding = 0usize;
    for &byte in bytes {
        if byte == b'=' {
            padding += 1;
            continue;
        }
        if padding > 0 {
            return Err(CodecError::InvalidSymbol(u32::from(byte)));
        }
        if byte.is_ascii_whitespace() {
            if strict {
                return Err(CodecError::InvalidSymbol(u32::from(byte)));
            }
            continue;
        }
        match value_of(byte, url_safe) {
            Some(value) => values.push(value),
            None => return Err(CodecError::InvalidSymbol(u32::from(byte))),
        }
    }
    if strict {
        // Canonical form: total length multiple of 4, padding 0..2
        // consistent with the value count.
        if bytes.len() % 4 != 0 || padding > 2 {
            return Err(CodecError::TruncatedInput);
        }
        let expected_padding = (4 - values.len() % 4) % 4;
        if padding != expected_padding {
            return Err(CodecError::TruncatedInput);
        }
    }
    if values.len() % 4 == 1 {
        // A single dangling 6-bit value cannot encode a byte.
        return Err(CodecError::TruncatedInput);
    }
    let mut out = Vec::with_capacity(values.len() / 4 * 3 + 3);
    for chunk in values.chunks(4) {
        let mut triple = 0u32;
        for (index, &value) in chunk.iter().enumerate() {
            triple |= value << (18 - 6 * index);
        }
        out.push((triple >> 16) as u8);
        if chunk.len() > 2 {
            out.push((triple >> 8) as u8);
        }
        if chunk.len() > 3 {
            out.push(triple as u8);
        }
    }
    Ok(out)
}

/// Strict standard-alphabet decode.
pub fn decode(text: &str) -> CodecResult<Vec<u8>> {
    decode_inner(text, false, true)
}

/// Lenient standard decode: whitespace skipped, padding optional.
pub fn decode_lenient(text: &str) -> CodecResult<Vec<u8>> {
    decode_inner(text, false, false)
}

/// URL-safe decode (padding optional, whitespace rejected).
pub fn decode_url_safe(text: &str) -> CodecResult<Vec<u8>> {
    decode_inner(text, true, false)
}

/// Hex encoding (lowercase), the other text embedding workhorse.
#[must_use]
pub fn encode_hex(data: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(data.len() * 2);
    for &byte in data {
        out.push(HEX[(byte >> 4) as usize] as char);
        out.push(HEX[(byte & 0x0F) as usize] as char);
    }
    out
}

pub fn decode_hex(text: &str) -> CodecResult<Vec<u8>> {
    let bytes = text.as_bytes();
    if bytes.len() % 2 != 0 {
        return Err(CodecError::TruncatedInput);
    }
    let nibble = |byte: u8| -> CodecResult<u8> {
        match byte {
            b'0'..=b'9' => Ok(byte - b'0'),
            b'a'..=b'f' => Ok(byte - b'a' + 10),
            b'A'..=b'F' => Ok(byte - b'A' + 10),
            _ => Err(CodecError::InvalidSymbol(u32::from(byte))),
        }
    };
    let mut out = Vec::with_capacity(bytes.len() / 2);
    for pair in bytes.chunks(2) {
        out.push((nibble(pair[0])? << 4) | nibble(pair[1])?);
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rfc4648_test_vectors() {
        // RFC 4648 section 10.
        let vectors = [
            ("", ""),
            ("f", "Zg=="),
            ("fo", "Zm8="),
            ("foo", "Zm9v"),
            ("foob", "Zm9vYg=="),
            ("fooba", "Zm9vYmE="),
            ("foobar", "Zm9vYmFy"),
        ];
        for (plain, encoded) in vectors {
            assert_eq!(encode(plain.as_bytes()), encoded);
            assert_eq!(decode(encoded).unwrap(), plain.as_bytes());
        }
    }

    #[test]
    fn url_safe_round_trip_and_alphabet() {
        let data = [0xFB, 0xFF, 0xFE, 0x00, 0x01];
        let standard = encode(&data);
        let url_safe = encode_url_safe(&data);
        assert!(standard.contains('+') || standard.contains('/'));
        assert!(!url_safe.contains('+') && !url_safe.contains('/') && !url_safe.contains('='));
        assert_eq!(decode_url_safe(&url_safe).unwrap(), data);
        assert_eq!(decode(&standard).unwrap(), data);
    }

    #[test]
    fn strict_rejects_what_lenient_accepts() {
        assert!(decode("Zm9v Yg==").is_err());
        assert_eq!(decode_lenient("Zm9v Yg==").unwrap(), b"foob");
        assert!(decode("Zm9vYg").is_err()); // missing padding
        assert_eq!(decode_lenient("Zm9vYg").unwrap(), b"foob");
        assert!(decode("Zm9vYg=").is_err()); // wrong padding count
        assert!(decode("!!!!").is_err());
        assert!(decode_lenient("Z").is_err()); // dangling value
        assert!(decode("Zg==Zg==").is_err()); // data after padding
    }

    #[test]
    fn hex_round_trip_and_errors() {
        assert_eq!(encode_hex(&[0xDE, 0xAD, 0xBE, 0xEF]), "deadbeef");
        assert_eq!(
            decode_hex("deadBEEF").unwrap(),
            vec![0xDE, 0xAD, 0xBE, 0xEF]
        );
        assert!(decode_hex("abc").is_err());
        assert!(decode_hex("zz").is_err());
        assert_eq!(decode_hex("").unwrap(), Vec::<u8>::new());
    }

    #[test]
    fn binary_round_trip_all_lengths() {
        let mut state = 0x1357_9BDFu32;
        for len in 0..300usize {
            let data: Vec<u8> = (0..len)
                .map(|_| {
                    state ^= state << 13;
                    state ^= state >> 17;
                    state ^= state << 5;
                    (state >> 16) as u8
                })
                .collect();
            assert_eq!(decode(&encode(&data)).unwrap(), data, "len {len}");
            assert_eq!(decode_url_safe(&encode_url_safe(&data)).unwrap(), data);
        }
    }
}
