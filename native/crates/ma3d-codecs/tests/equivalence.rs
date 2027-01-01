//! Shared Kotlin<->Rust equivalence vectors (native/equivalence/).
//! Expected values were generated independently from the Kotlin
//! semantics by `generate_vectors.py`, not by this crate.

use ma3d_codecs::checksums::{adler32, crc32, fnv1a64};
use ma3d_codecs::json::Json;
use ma3d_codecs::sha256::{sha256, to_hex};
use ma3d_codecs::{compress, decompress, IntSequenceCodec};

fn load(name: &str) -> Json {
    let path = format!("{}/../../equivalence/{name}", env!("CARGO_MANIFEST_DIR"));
    let text = std::fs::read_to_string(&path).unwrap_or_else(|e| panic!("read {path}: {e}"));
    Json::parse(&text).expect("valid equivalence JSON")
}

fn hex(text: &str) -> Vec<u8> {
    ma3d_codecs::sha256::from_hex(text).expect("hex in vectors")
}

#[test]
fn codecs_vectors_match_kotlin_contract() {
    let doc = load("codecs.json");
    for vector in doc.get("vectors").unwrap().as_array().unwrap() {
        let input = hex(vector.get("inputHex").unwrap().as_str().unwrap());
        assert_eq!(
            u64::from(crc32(&input)),
            vector.get("crc32").unwrap().as_u64().unwrap(),
            "{}",
            vector.get("name").unwrap().as_str().unwrap()
        );
        assert_eq!(
            u64::from(adler32(&input)),
            vector.get("adler32").unwrap().as_u64().unwrap()
        );
        assert_eq!(
            fnv1a64(&input).to_string(),
            vector.get("fnv1a64").unwrap().as_str().unwrap()
        );
        assert_eq!(
            to_hex(&sha256(&input)),
            vector.get("sha256Hex").unwrap().as_str().unwrap()
        );
        // The M3DZ container must be byte-identical to Kotlin's.
        let expected_container = hex(vector.get("m3dzHex").unwrap().as_str().unwrap());
        assert_eq!(compress(&input), expected_container);
        assert_eq!(decompress(&expected_container).unwrap(), input);
    }
}

#[test]
fn int_sequence_vectors_match() {
    let doc = load("codecs.json");
    for sequence in doc.get("intSequences").unwrap().as_array().unwrap() {
        let values: Vec<i32> = sequence
            .get("values")
            .unwrap()
            .as_array()
            .unwrap()
            .iter()
            .map(|v| v.as_i64().unwrap() as i32)
            .collect();
        assert_eq!(
            IntSequenceCodec::encode_varints(&values),
            hex(sequence.get("varintsHex").unwrap().as_str().unwrap())
        );
        assert_eq!(
            IntSequenceCodec::encode_deltas(&values),
            hex(sequence.get("deltasHex").unwrap().as_str().unwrap())
        );
        assert_eq!(
            IntSequenceCodec::encode_frame_of_reference(&values),
            hex(sequence
                .get("frameOfReferenceHex")
                .unwrap()
                .as_str()
                .unwrap())
        );
    }
    for case in doc.get("runLength").unwrap().as_array().unwrap() {
        let input = hex(case.get("inputHex").unwrap().as_str().unwrap());
        assert_eq!(
            IntSequenceCodec::encode_run_length(&input),
            hex(case.get("encodedHex").unwrap().as_str().unwrap())
        );
    }
}
