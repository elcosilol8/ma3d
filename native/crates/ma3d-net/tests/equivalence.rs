//! Shared Kotlin<->Rust equivalence vectors (native/equivalence/net.json).

use ma3d_codecs::json::Json;
use ma3d_codecs::sha256::from_hex;
use ma3d_net::{AckTracker, ReedSolomon, RttEstimator, UdpPacket, UdpPacketCodec};

fn load() -> Json {
    let path = format!("{}/../../equivalence/net.json", env!("CARGO_MANIFEST_DIR"));
    Json::parse(&std::fs::read_to_string(path).unwrap()).unwrap()
}

#[test]
fn reed_solomon_parity_matches_kotlin() {
    let doc = load();
    let spec = doc.get("reedSolomon").unwrap();
    let codec = ReedSolomon::new(
        spec.get("dataShards").unwrap().as_u64().unwrap() as usize,
        spec.get("parityShards").unwrap().as_u64().unwrap() as usize,
    )
    .unwrap();
    let data: Vec<Vec<u8>> = spec
        .get("dataHex")
        .unwrap()
        .as_array()
        .unwrap()
        .iter()
        .map(|h| from_hex(h.as_str().unwrap()).unwrap())
        .collect();
    let parity = codec.encode_parity(&data).unwrap();
    let expected: Vec<Vec<u8>> = spec
        .get("expectedParityHex")
        .unwrap()
        .as_array()
        .unwrap()
        .iter()
        .map(|h| from_hex(h.as_str().unwrap()).unwrap())
        .collect();
    assert_eq!(parity, expected);
}

#[test]
fn packet_codec_bytes_match_kotlin() {
    let doc = load();
    let spec = doc.get("packetCodec").unwrap();
    let packet_spec = spec.get("packet").unwrap();
    let packet = UdpPacket {
        channel_id: packet_spec.get("channelId").unwrap().as_i64().unwrap() as i32,
        packet_sequence: packet_spec.get("packetSequence").unwrap().as_i64().unwrap() as i32,
        ack: packet_spec.get("ack").unwrap().as_i64().unwrap() as i32,
        ack_bits: packet_spec.get("ackBits").unwrap().as_i64().unwrap() as i32,
        message_id: packet_spec.get("messageId").unwrap().as_i64().unwrap() as i32,
        fragment_index: packet_spec.get("fragmentIndex").unwrap().as_i64().unwrap() as i32,
        fragment_count: packet_spec.get("fragmentCount").unwrap().as_i64().unwrap() as i32,
        payload: from_hex(packet_spec.get("payloadHex").unwrap().as_str().unwrap()).unwrap(),
    };
    let encoded = UdpPacketCodec::encode(&packet);
    assert_eq!(
        encoded,
        from_hex(spec.get("encodedHex").unwrap().as_str().unwrap()).unwrap()
    );
    assert_eq!(UdpPacketCodec::decode(&encoded).unwrap(), packet);
}

#[test]
fn rtt_trace_and_ack_tracker_match() {
    let doc = load();
    let spec = doc.get("rttEstimator").unwrap();
    let mut estimator = RttEstimator::new(spec.get("initialRttMillis").unwrap().as_f64().unwrap());
    for step in spec.get("trace").unwrap().as_array().unwrap() {
        estimator
            .sample(step.get("sample").unwrap().as_f64().unwrap())
            .unwrap();
        assert!(
            (estimator.smoothed_rtt_millis() - step.get("smoothed").unwrap().as_f64().unwrap())
                .abs()
                < 1e-9
        );
        assert!(
            (estimator.rtt_variation_millis() - step.get("variation").unwrap().as_f64().unwrap())
                .abs()
                < 1e-9
        );
        assert!(
            (estimator.retransmission_timeout_millis()
                - step.get("rto").unwrap().as_f64().unwrap())
            .abs()
                < 1e-9
        );
    }
    let ack_spec = doc.get("ackTracker").unwrap();
    let mut tracker = AckTracker::new();
    for sequence in ack_spec.get("recorded").unwrap().as_array().unwrap() {
        tracker.record(sequence.as_i64().unwrap() as i32);
    }
    let (ack, bits) = tracker.ack_and_bits();
    assert_eq!(
        i64::from(ack),
        ack_spec.get("expectedAck").unwrap().as_i64().unwrap()
    );
    assert_eq!(
        i64::from(bits),
        ack_spec.get("expectedAckBits").unwrap().as_i64().unwrap()
    );
}
