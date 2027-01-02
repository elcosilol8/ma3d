//! Low-level networking core: GF(256) Reed-Solomon FEC, RTT and
//! congestion estimation, the UDP wire codec, ack tracking and an
//! adaptive jitter buffer.
//!
//! Migrated from Kotlin `dev.ma3d.net` (`ForwardErrorCorrection.kt`,
//! `UdpReliableTransport.kt` codec/sequence parts) per ADR-0044.
//! Everything here is a pure state machine over injected time: no
//! sockets, no clocks, no allocation surprises on the packet path.
//! Kotlin keeps socket ownership and channel policy; Rust owns the
//! per-packet math that runs at line rate. Wire formats and estimator
//! arithmetic match Kotlin exactly (see
//! `native/equivalence/net.json`).

pub mod clock;
pub mod prediction;
pub mod snapshot;

pub use clock::{ClockSample, ClockSync, InterestSet, TokenBucket};
pub use prediction::{
    InputRing, KinematicState, PlayerInput, PriorityAccumulator, Reconciler, ReconciliationReport,
    RewindBuffer,
};
pub use snapshot::{
    apply_delta, encode_delta, EntityState, InterpolationBuffer, Quantization, Snapshot,
};

use std::collections::BTreeMap;

/// Typed validation failure for net construction parameters.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct NetError(pub &'static str);

impl std::fmt::Display for NetError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "net validation: {}", self.0)
    }
}

impl std::error::Error for NetError {}

pub type NetResult<T> = Result<T, NetError>;

/// Galois field GF(2^8) arithmetic with polynomial 0x11D
/// (x^8+x^4+x^3+x^2+1, the Reed-Solomon/QR field), generator 2 —
/// exactly as Kotlin `GaloisField256` builds its tables. (The Kotlin
/// comment calls it the AES polynomial; the code has always used
/// 0x11D, and the wire format depends on the code, so Rust matches
/// the code.)
#[derive(Debug)]
pub struct GaloisField256;

const fn build_gf_tables() -> ([u8; 512], [u8; 256]) {
    let mut exp = [0u8; 512];
    let mut log = [0u8; 256];
    let mut value: u16 = 1;
    let mut i = 0;
    while i < 255 {
        exp[i] = value as u8;
        log[value as usize] = i as u8;
        value <<= 1;
        if value & 0x100 != 0 {
            value ^= 0x11D;
        }
        i += 1;
    }
    let mut i = 255;
    while i < 512 {
        exp[i] = exp[i - 255];
        i += 1;
    }
    (exp, log)
}

static GF_TABLES: ([u8; 512], [u8; 256]) = build_gf_tables();

impl GaloisField256 {
    #[must_use]
    pub fn multiply(a: u8, b: u8) -> u8 {
        if a == 0 || b == 0 {
            return 0;
        }
        let (exp, log) = &GF_TABLES;
        exp[log[a as usize] as usize + log[b as usize] as usize]
    }

    pub fn divide(a: u8, b: u8) -> NetResult<u8> {
        if b == 0 {
            return Err(NetError("division by zero in GF(256)"));
        }
        if a == 0 {
            return Ok(0);
        }
        let (exp, log) = &GF_TABLES;
        let index = (i32::from(log[a as usize]) - i32::from(log[b as usize]) + 255) % 255;
        Ok(exp[index as usize])
    }

    #[must_use]
    pub fn power(a: u8, exponent: i32) -> u8 {
        if exponent == 0 {
            return 1;
        }
        if a == 0 {
            return 0;
        }
        let (exp, log) = &GF_TABLES;
        exp[((i32::from(log[a as usize]) * exponent) % 255) as usize]
    }

    pub fn inverse(a: u8) -> NetResult<u8> {
        if a == 0 {
            return Err(NetError("zero has no inverse in GF(256)"));
        }
        let (exp, log) = &GF_TABLES;
        Ok(exp[255 - log[a as usize] as usize])
    }

    /// Polynomial evaluation at `x`, coefficients in ascending order.
    #[must_use]
    pub fn evaluate_polynomial(coefficients: &[u8], x: u8) -> u8 {
        let mut result = 0u8;
        for &coefficient in coefficients.iter().rev() {
            result = Self::multiply(result, x) ^ coefficient;
        }
        result
    }
}

/// Systematic Reed-Solomon erasure code: `k` data shards plus `m`
/// parity shards, any `k` of which reconstruct the original.
/// Encoding builds a Vandermonde matrix made systematic by
/// inversion, so data shards pass through unchanged and only parity
/// shards are computed (Kotlin `ReedSolomon`).
#[derive(Debug, Clone)]
pub struct ReedSolomon {
    pub data_shards: usize,
    pub parity_shards: usize,
    encode_matrix: Vec<Vec<u8>>,
}

impl ReedSolomon {
    pub fn new(data_shards: usize, parity_shards: usize) -> NetResult<Self> {
        if data_shards < 1 {
            return Err(NetError("dataShards must be positive"));
        }
        if parity_shards < 1 {
            return Err(NetError("parityShards must be positive"));
        }
        if data_shards + parity_shards > 256 {
            return Err(NetError("total shards must not exceed 256"));
        }
        let total = data_shards + parity_shards;
        let vandermonde: Vec<Vec<u8>> = (0..total)
            .map(|row| {
                (0..data_shards)
                    .map(|column| GaloisField256::power(row as u8, column as i32))
                    .collect()
            })
            .collect();
        let top_inverse = invert_matrix(&vandermonde[..data_shards])?;
        let encode_matrix: Vec<Vec<u8>> = (0..total)
            .map(|row| {
                (0..data_shards)
                    .map(|column| {
                        let mut sum = 0u8;
                        for k in 0..data_shards {
                            sum ^= GaloisField256::multiply(
                                vandermonde[row][k],
                                top_inverse[k][column],
                            );
                        }
                        sum
                    })
                    .collect()
            })
            .collect();
        Ok(Self {
            data_shards,
            parity_shards,
            encode_matrix,
        })
    }

    #[must_use]
    pub fn total_shards(&self) -> usize {
        self.data_shards + self.parity_shards
    }

    /// Computes parity shards for exactly `data_shards` equal-length
    /// data shards. Returns only the parity shards.
    pub fn encode_parity(&self, data: &[Vec<u8>]) -> NetResult<Vec<Vec<u8>>> {
        if data.len() != self.data_shards {
            return Err(NetError("wrong number of data shards"));
        }
        let shard_size = data[0].len();
        if data.iter().any(|shard| shard.len() != shard_size) {
            return Err(NetError("shards must share a length"));
        }
        let mut parity = vec![vec![0u8; shard_size]; self.parity_shards];
        for (parity_index, output) in parity.iter_mut().enumerate() {
            let row = &self.encode_matrix[self.data_shards + parity_index];
            apply_row(row, data, output);
        }
        Ok(parity)
    }

    /// Reconstructs data shards from a sparse set of received shards
    /// (index -> bytes). `Ok(None)` when fewer than `data_shards`
    /// shards are present.
    pub fn decode(&self, received: &BTreeMap<usize, Vec<u8>>) -> NetResult<Option<Vec<Vec<u8>>>> {
        let present: Vec<usize> = received
            .keys()
            .copied()
            .filter(|index| *index < self.total_shards())
            .collect();
        if present.len() < self.data_shards {
            return Ok(None);
        }
        let chosen = &present[..self.data_shards];
        let shard_size = received[&chosen[0]].len();
        if chosen
            .iter()
            .any(|index| received[index].len() != shard_size)
        {
            return Err(NetError("shards must share a length"));
        }
        if chosen.iter().enumerate().all(|(i, &index)| index == i) {
            return Ok(Some(
                (0..self.data_shards)
                    .map(|i| received[&i].clone())
                    .collect(),
            ));
        }
        let sub_matrix: Vec<Vec<u8>> = chosen
            .iter()
            .map(|&row| self.encode_matrix[row].clone())
            .collect();
        let inverse = invert_matrix(&sub_matrix)?;
        let inputs: Vec<Vec<u8>> = chosen.iter().map(|index| received[index].clone()).collect();
        let mut data = vec![vec![0u8; shard_size]; self.data_shards];
        for (row, output) in data.iter_mut().enumerate() {
            apply_row(&inverse[row], &inputs, output);
        }
        Ok(Some(data))
    }

    /// Verifies parity shards match the data (detects corruption,
    /// not just loss).
    pub fn verify(&self, data: &[Vec<u8>], parity: &[Vec<u8>]) -> bool {
        if parity.len() != self.parity_shards {
            return false;
        }
        match self.encode_parity(data) {
            Ok(expected) => expected == parity,
            Err(_) => false,
        }
    }
}

fn apply_row(row: &[u8], inputs: &[Vec<u8>], output: &mut [u8]) {
    for (column, &coefficient) in row.iter().enumerate() {
        if coefficient == 0 {
            continue;
        }
        let input = &inputs[column];
        if coefficient == 1 {
            for i in 0..output.len() {
                output[i] ^= input[i];
            }
        } else {
            for i in 0..output.len() {
                output[i] ^= GaloisField256::multiply(coefficient, input[i]);
            }
        }
    }
}

// Gauss-Jordan over GF(256): index loops mirror the textbook
// algorithm and keep row/column roles explicit.
#[allow(clippy::needless_range_loop)]
fn invert_matrix(matrix: &[Vec<u8>]) -> NetResult<Vec<Vec<u8>>> {
    let size = matrix.len();
    let mut augmented: Vec<Vec<u8>> = (0..size)
        .map(|row| {
            (0..size * 2)
                .map(|column| {
                    if column < size {
                        matrix[row][column]
                    } else {
                        u8::from(column - size == row)
                    }
                })
                .collect()
        })
        .collect();
    for column in 0..size {
        let mut pivot = None;
        for row in column..size {
            if augmented[row][column] != 0 {
                pivot = Some(row);
                break;
            }
        }
        let pivot = pivot.ok_or(NetError("singular matrix over GF(256)"))?;
        if pivot != column {
            augmented.swap(column, pivot);
        }
        let pivot_value = augmented[column][column];
        if pivot_value != 1 {
            let inverse = GaloisField256::inverse(pivot_value)?;
            for k in 0..size * 2 {
                augmented[column][k] = GaloisField256::multiply(augmented[column][k], inverse);
            }
        }
        for row in 0..size {
            if row == column {
                continue;
            }
            let factor = augmented[row][column];
            if factor == 0 {
                continue;
            }
            for k in 0..size * 2 {
                let value = GaloisField256::multiply(factor, augmented[column][k]);
                augmented[row][k] ^= value;
            }
        }
    }
    Ok(augmented
        .into_iter()
        .map(|row| row[size..size * 2].to_vec())
        .collect())
}

/// Splits a payload into FEC shards with a length header and
/// reassembles it from any sufficient subset (Kotlin `FecPacketizer`).
#[derive(Debug, Clone)]
pub struct FecPacketizer {
    codec: ReedSolomon,
}

impl FecPacketizer {
    pub fn new(data_shards: usize, parity_shards: usize) -> NetResult<Self> {
        Ok(Self {
            codec: ReedSolomon::new(data_shards, parity_shards)?,
        })
    }

    #[must_use]
    pub fn total_shards(&self) -> usize {
        self.codec.total_shards()
    }

    #[must_use]
    pub fn data_shard_count(&self) -> usize {
        self.codec.data_shards
    }

    /// Encodes `payload` into `total_shards` equal-length shards.
    pub fn packetize(&self, payload: &[u8]) -> NetResult<Vec<Vec<u8>>> {
        let header_size = 4;
        let shard_size = (payload.len() + header_size)
            .div_ceil(self.codec.data_shards)
            .max(1);
        let mut framed = vec![0u8; self.codec.data_shards * shard_size];
        framed[..header_size].copy_from_slice(&(payload.len() as u32).to_le_bytes());
        framed[header_size..header_size + payload.len()].copy_from_slice(payload);
        let data: Vec<Vec<u8>> = (0..self.codec.data_shards)
            .map(|shard| framed[shard * shard_size..(shard + 1) * shard_size].to_vec())
            .collect();
        let parity = self.codec.encode_parity(&data)?;
        Ok(data.into_iter().chain(parity).collect())
    }

    /// Reassembles the payload from received shards, or `None` when
    /// insufficient/corrupt.
    pub fn reassemble(&self, received: &BTreeMap<usize, Vec<u8>>) -> Option<Vec<u8>> {
        let data = self.codec.decode(received).ok()??;
        let shard_size = data[0].len();
        let mut framed = vec![0u8; self.codec.data_shards * shard_size];
        for (shard, bytes) in data.iter().enumerate() {
            framed[shard * shard_size..(shard + 1) * shard_size].copy_from_slice(bytes);
        }
        let length = u32::from_le_bytes([framed[0], framed[1], framed[2], framed[3]]) as usize;
        if length > framed.len() - 4 {
            return None;
        }
        Some(framed[4..4 + length].to_vec())
    }
}

/// Jacobson/Karels RTT estimator with Karn's rule handled by the
/// caller (Kotlin `RttEstimator`).
#[derive(Debug, Clone)]
pub struct RttEstimator {
    smoothed_rtt_millis: f64,
    rtt_variation_millis: f64,
    min_rtt_millis: f64,
    sample_count: i64,
}

impl Default for RttEstimator {
    fn default() -> Self {
        Self::new(100.0)
    }
}

impl RttEstimator {
    #[must_use]
    pub fn new(initial_rtt_millis: f64) -> Self {
        Self {
            smoothed_rtt_millis: initial_rtt_millis,
            rtt_variation_millis: initial_rtt_millis / 2.0,
            min_rtt_millis: f64::INFINITY,
            sample_count: 0,
        }
    }

    #[must_use]
    pub fn smoothed_rtt_millis(&self) -> f64 {
        self.smoothed_rtt_millis
    }

    #[must_use]
    pub fn rtt_variation_millis(&self) -> f64 {
        self.rtt_variation_millis
    }

    #[must_use]
    pub fn min_rtt_millis(&self) -> f64 {
        self.min_rtt_millis
    }

    #[must_use]
    pub fn sample_count(&self) -> i64 {
        self.sample_count
    }

    /// Feeds one unambiguous RTT sample (never from a retransmitted
    /// packet).
    pub fn sample(&mut self, rtt_millis: f64) -> NetResult<()> {
        if rtt_millis < 0.0 {
            return Err(NetError("RTT must not be negative"));
        }
        if self.sample_count == 0 {
            self.smoothed_rtt_millis = rtt_millis;
            self.rtt_variation_millis = rtt_millis / 2.0;
        } else {
            let error = (self.smoothed_rtt_millis - rtt_millis).abs();
            self.rtt_variation_millis = 0.75 * self.rtt_variation_millis + 0.25 * error;
            self.smoothed_rtt_millis = 0.875 * self.smoothed_rtt_millis + 0.125 * rtt_millis;
        }
        self.min_rtt_millis = self.min_rtt_millis.min(rtt_millis);
        self.sample_count += 1;
        Ok(())
    }

    /// Retransmission timeout: SRTT + 4 * RTTVAR, clamped.
    #[must_use]
    pub fn retransmission_timeout_millis(&self) -> f64 {
        (self.smoothed_rtt_millis + 4.0 * self.rtt_variation_millis).clamp(20.0, 10_000.0)
    }

    /// One-way delay estimate above the observed minimum.
    #[must_use]
    pub fn queueing_delay_millis(&self) -> f64 {
        if self.min_rtt_millis.is_finite() {
            (self.smoothed_rtt_millis - self.min_rtt_millis).max(0.0)
        } else {
            0.0
        }
    }
}

/// Window-based congestion controller with CUBIC growth and loss
/// response, plus a pacing rate derived from window and RTT
/// (Kotlin `CongestionController`). All times are caller-supplied
/// milliseconds so behaviour is testable and replayable.
#[derive(Debug, Clone)]
pub struct CongestionController {
    pub rtt: RttEstimator,
    max_window_bytes: f64,
    congestion_window_bytes: f64,
    bytes_in_flight: i64,
    slow_start_threshold_bytes: f64,
    loss_events: i64,
    window_at_loss: f64,
    loss_epoch_millis: i64,
    last_loss_millis: i64,
}

impl Default for CongestionController {
    fn default() -> Self {
        Self::new(12_000.0, 4_000_000.0)
    }
}

impl CongestionController {
    const BETA: f64 = 0.7;
    const CUBIC_C: f64 = 0.4;
    const MIN_WINDOW_BYTES: f64 = 2400.0;

    #[must_use]
    pub fn new(initial_window_bytes: f64, max_window_bytes: f64) -> Self {
        Self {
            rtt: RttEstimator::default(),
            max_window_bytes,
            congestion_window_bytes: initial_window_bytes,
            bytes_in_flight: 0,
            slow_start_threshold_bytes: f64::INFINITY,
            loss_events: 0,
            window_at_loss: initial_window_bytes,
            loss_epoch_millis: 0,
            last_loss_millis: -1_000_000,
        }
    }

    #[must_use]
    pub fn congestion_window_bytes(&self) -> f64 {
        self.congestion_window_bytes
    }

    #[must_use]
    pub fn bytes_in_flight(&self) -> i64 {
        self.bytes_in_flight
    }

    #[must_use]
    pub fn slow_start_threshold_bytes(&self) -> f64 {
        self.slow_start_threshold_bytes
    }

    #[must_use]
    pub fn loss_events(&self) -> i64 {
        self.loss_events
    }

    #[must_use]
    pub fn in_slow_start(&self) -> bool {
        self.congestion_window_bytes < self.slow_start_threshold_bytes
    }

    #[must_use]
    pub fn can_send(&self, packet_bytes: i32) -> bool {
        (self.bytes_in_flight + i64::from(packet_bytes)) as f64 <= self.congestion_window_bytes
    }

    /// Pacing rate in bytes per second implied by window and RTT.
    #[must_use]
    pub fn pacing_rate_bytes_per_second(&self) -> f64 {
        let rtt_seconds = self.rtt.smoothed_rtt_millis().max(1.0) / 1000.0;
        self.congestion_window_bytes / rtt_seconds * 1.25
    }

    pub fn on_send(&mut self, packet_bytes: i32) {
        self.bytes_in_flight += i64::from(packet_bytes);
    }

    /// Acknowledgement of `acked_bytes` with an optional RTT sample.
    /// Window growth is exponential in slow start, CUBIC afterwards.
    pub fn on_ack(&mut self, acked_bytes: i32, rtt_sample_millis: Option<f64>, now_millis: i64) {
        self.bytes_in_flight = (self.bytes_in_flight - i64::from(acked_bytes)).max(0);
        if let Some(sample) = rtt_sample_millis {
            let _ = self.rtt.sample(sample);
        }
        if self.in_slow_start() {
            self.congestion_window_bytes += f64::from(acked_bytes);
        } else {
            let elapsed_seconds = (now_millis - self.loss_epoch_millis).max(0) as f64 / 1000.0;
            let cubic_target = self.cubic_window(elapsed_seconds);
            let increase = if cubic_target > self.congestion_window_bytes {
                (cubic_target - self.congestion_window_bytes) / self.congestion_window_bytes
                    * f64::from(acked_bytes)
            } else {
                f64::from(acked_bytes) * 0.1 * 1200.0 / self.congestion_window_bytes
            };
            self.congestion_window_bytes += increase;
        }
        self.congestion_window_bytes = self.congestion_window_bytes.min(self.max_window_bytes);
    }

    /// Loss signal. Multiple losses inside one RTT collapse into a
    /// single window reduction, as in TCP; returns true when the
    /// window was cut.
    pub fn on_loss(&mut self, now_millis: i64) -> bool {
        if ((now_millis - self.last_loss_millis) as f64) < self.rtt.smoothed_rtt_millis() {
            return false;
        }
        self.last_loss_millis = now_millis;
        self.loss_epoch_millis = now_millis;
        self.loss_events += 1;
        self.window_at_loss = self.congestion_window_bytes;
        self.slow_start_threshold_bytes =
            (self.congestion_window_bytes * Self::BETA).max(Self::MIN_WINDOW_BYTES);
        self.congestion_window_bytes = self.slow_start_threshold_bytes;
        true
    }

    /// Timeout: the harshest signal, window resets to the minimum.
    pub fn on_timeout(&mut self, now_millis: i64) {
        self.loss_events += 1;
        self.last_loss_millis = now_millis;
        self.loss_epoch_millis = now_millis;
        self.window_at_loss = self.congestion_window_bytes;
        self.slow_start_threshold_bytes =
            (self.congestion_window_bytes / 2.0).max(Self::MIN_WINDOW_BYTES);
        self.congestion_window_bytes = Self::MIN_WINDOW_BYTES;
        self.bytes_in_flight = 0;
    }

    fn cubic_window(&self, elapsed_seconds: f64) -> f64 {
        let k = (self.window_at_loss * (1.0 - Self::BETA) / Self::CUBIC_C).cbrt();
        let offset = elapsed_seconds - k;
        Self::CUBIC_C * offset * offset * offset + self.window_at_loss
    }
}

/// Channel kinds over the one UDP socket (Kotlin `ChannelKind`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ChannelKind {
    Unreliable,
    UnreliableSequenced,
    ReliableUnordered,
    ReliableOrdered,
}

impl ChannelKind {
    #[must_use]
    pub fn id(self) -> i32 {
        match self {
            Self::Unreliable => 0,
            Self::UnreliableSequenced => 1,
            Self::ReliableUnordered => 2,
            Self::ReliableOrdered => 3,
        }
    }

    #[must_use]
    pub fn reliable(self) -> bool {
        matches!(self, Self::ReliableUnordered | Self::ReliableOrdered)
    }

    #[must_use]
    pub fn ordered(self) -> bool {
        matches!(self, Self::UnreliableSequenced | Self::ReliableOrdered)
    }

    #[must_use]
    pub fn by_id(id: i32) -> Option<Self> {
        Some(match id {
            0 => Self::Unreliable,
            1 => Self::UnreliableSequenced,
            2 => Self::ReliableUnordered,
            3 => Self::ReliableOrdered,
            _ => return None,
        })
    }
}

/// Serial-number comparison (RFC 1982 style) for wrapping sequences.
/// Kotlin `SequenceMath` uses wrapping `Int` subtraction; Rust uses
/// `wrapping_sub` for the identical result.
#[derive(Debug)]
pub struct SequenceMath;

impl SequenceMath {
    /// Positive when `a` is after `b`, negative when before.
    #[must_use]
    pub fn difference(a: i32, b: i32) -> i32 {
        a.wrapping_sub(b)
    }

    #[must_use]
    pub fn is_after(a: i32, b: i32) -> bool {
        Self::difference(a, b) > 0
    }

    #[must_use]
    pub fn is_after_or_equal(a: i32, b: i32) -> bool {
        Self::difference(a, b) >= 0
    }
}

/// One decoded UDP packet (Kotlin `UdpPacketCodec.Packet`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UdpPacket {
    pub channel_id: i32,
    pub packet_sequence: i32,
    pub ack: i32,
    pub ack_bits: i32,
    pub message_id: i32,
    pub fragment_index: i32,
    pub fragment_count: i32,
    pub payload: Vec<u8>,
}

/// Wire header, 24 bytes little-endian: magic u16, version u8,
/// channel u8, packetSeq i32, ack i32, ackBits i32, messageId i32,
/// fragmentIndex u16, fragmentCount u16. Channel 255 marks a
/// pure-ack packet with no payload.
#[derive(Debug)]
pub struct UdpPacketCodec;

impl UdpPacketCodec {
    pub const MAGIC: i32 = 0x4D33;
    pub const VERSION: i32 = 1;
    pub const ACK_ONLY_CHANNEL: i32 = 255;
    pub const HEADER_BYTES: usize = 24;

    #[must_use]
    pub fn encode(packet: &UdpPacket) -> Vec<u8> {
        let mut out = vec![0u8; Self::HEADER_BYTES + packet.payload.len()];
        put_short(&mut out, 0, Self::MAGIC);
        out[2] = Self::VERSION as u8;
        out[3] = packet.channel_id as u8;
        put_int(&mut out, 4, packet.packet_sequence);
        put_int(&mut out, 8, packet.ack);
        put_int(&mut out, 12, packet.ack_bits);
        put_int(&mut out, 16, packet.message_id);
        put_short(&mut out, 20, packet.fragment_index);
        put_short(&mut out, 22, packet.fragment_count);
        out[Self::HEADER_BYTES..].copy_from_slice(&packet.payload);
        out
    }

    /// `None` for malformed datagrams; never fails on network input.
    #[must_use]
    pub fn decode(bytes: &[u8]) -> Option<UdpPacket> {
        if bytes.len() < Self::HEADER_BYTES {
            return None;
        }
        if get_short(bytes, 0) != Self::MAGIC {
            return None;
        }
        if i32::from(bytes[2]) != Self::VERSION {
            return None;
        }
        let channel_id = i32::from(bytes[3]);
        if channel_id != Self::ACK_ONLY_CHANNEL && ChannelKind::by_id(channel_id).is_none() {
            return None;
        }
        let fragment_index = get_short(bytes, 20);
        let fragment_count = get_short(bytes, 22);
        if channel_id != Self::ACK_ONLY_CHANNEL
            && (fragment_count < 1 || fragment_index < 0 || fragment_index >= fragment_count)
        {
            return None;
        }
        Some(UdpPacket {
            channel_id,
            packet_sequence: get_int(bytes, 4),
            ack: get_int(bytes, 8),
            ack_bits: get_int(bytes, 12),
            message_id: get_int(bytes, 16),
            fragment_index,
            fragment_count,
            payload: bytes[Self::HEADER_BYTES..].to_vec(),
        })
    }
}

fn put_short(out: &mut [u8], offset: usize, value: i32) {
    out[offset] = (value & 0xFF) as u8;
    out[offset + 1] = ((value >> 8) & 0xFF) as u8;
}

fn put_int(out: &mut [u8], offset: usize, value: i32) {
    for i in 0..4 {
        out[offset + i] = ((value >> (8 * i)) & 0xFF) as u8;
    }
}

fn get_short(bytes: &[u8], offset: usize) -> i32 {
    i32::from(bytes[offset]) | (i32::from(bytes[offset + 1]) << 8)
}

fn get_int(bytes: &[u8], offset: usize) -> i32 {
    let mut value = 0i32;
    for i in 0..4 {
        value |= i32::from(bytes[offset + i]) << (8 * i);
    }
    value
}

/// Tracks received packet sequences and produces the `(ack, ack_bits)`
/// pair piggybacked on outgoing packets: `ack` is the highest
/// sequence received, bit `i` of `ack_bits` marks `ack - 1 - i` as
/// received (selective-repeat window of 33 packets).
#[derive(Debug, Clone, Default)]
pub struct AckTracker {
    highest: Option<i32>,
    received: std::collections::BTreeSet<i32>,
}

impl AckTracker {
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    /// Records a received sequence; returns true when it is new
    /// (not a duplicate inside the tracked window).
    pub fn record(&mut self, sequence: i32) -> bool {
        let is_new = self.received.insert(sequence);
        match self.highest {
            None => self.highest = Some(sequence),
            Some(highest) if SequenceMath::is_after(sequence, highest) => {
                self.highest = Some(sequence);
            }
            _ => {}
        }
        if let Some(highest) = self.highest {
            self.received
                .retain(|&seq| SequenceMath::difference(highest, seq) <= 64);
        }
        is_new
    }

    /// `(ack, ack_bits)` for the next outgoing packet; ack is -1
    /// before anything was received.
    #[must_use]
    pub fn ack_and_bits(&self) -> (i32, i32) {
        let Some(highest) = self.highest else {
            return (-1, 0);
        };
        let mut bits = 0i32;
        for i in 0..32 {
            let sequence = highest.wrapping_sub(1 + i);
            if self.received.contains(&sequence) {
                bits |= 1 << i;
            }
        }
        (highest, bits)
    }

    /// Expands a received `(ack, ack_bits)` into the sequence list it
    /// acknowledges, ascending.
    #[must_use]
    pub fn expand_ack(ack: i32, ack_bits: i32) -> Vec<i32> {
        if ack < 0 && ack_bits == 0 {
            return Vec::new();
        }
        let mut out = vec![ack];
        for i in 0..32 {
            if ack_bits & (1 << i) != 0 {
                out.push(ack.wrapping_sub(1 + i));
            }
        }
        out.sort_unstable();
        out
    }
}

/// Adaptive jitter buffer for voice/snapshot playback: estimates
/// jitter and holds packets just long enough to smooth it, dropping
/// late arrivals instead of stalling playback (Kotlin
/// `AdaptiveJitterBuffer`, payload-generic).
#[derive(Debug, Clone)]
pub struct AdaptiveJitterBuffer<T> {
    target_delay_millis: f64,
    max_delay_millis: f64,
    entries: BTreeMap<i64, (i64, i64, T)>,
    jitter_estimate_millis: f64,
    last_transit_millis: Option<f64>,
    next_playout_sequence: Option<i64>,
    received_count: i64,
    dropped_late_count: i64,
    played_count: i64,
}

impl<T> AdaptiveJitterBuffer<T> {
    #[must_use]
    pub fn new(target_delay_millis: f64, max_delay_millis: f64) -> Self {
        Self {
            target_delay_millis,
            max_delay_millis,
            entries: BTreeMap::new(),
            jitter_estimate_millis: 0.0,
            last_transit_millis: None,
            next_playout_sequence: None,
            received_count: 0,
            dropped_late_count: 0,
            played_count: 0,
        }
    }

    #[must_use]
    pub fn buffered_count(&self) -> usize {
        self.entries.len()
    }

    #[must_use]
    pub fn received_count(&self) -> i64 {
        self.received_count
    }

    #[must_use]
    pub fn dropped_late_count(&self) -> i64 {
        self.dropped_late_count
    }

    #[must_use]
    pub fn played_count(&self) -> i64 {
        self.played_count
    }

    /// Current playout delay: target plus a jitter margin, clamped.
    #[must_use]
    pub fn current_delay_millis(&self) -> f64 {
        (self.target_delay_millis + 2.0 * self.jitter_estimate_millis)
            .clamp(self.target_delay_millis, self.max_delay_millis)
    }

    #[must_use]
    pub fn jitter_millis(&self) -> f64 {
        self.jitter_estimate_millis
    }

    /// Offers a packet; false when it is already too late to play.
    pub fn offer(
        &mut self,
        sequence: i64,
        sender_timestamp_millis: i64,
        arrival_millis: i64,
        payload: T,
    ) -> bool {
        if let Some(next) = self.next_playout_sequence {
            if sequence < next {
                self.dropped_late_count += 1;
                return false;
            }
        }
        let transit = (arrival_millis - sender_timestamp_millis) as f64;
        if let Some(previous) = self.last_transit_millis {
            let deviation = (transit - previous).abs();
            self.jitter_estimate_millis += (deviation - self.jitter_estimate_millis) / 16.0;
        }
        self.last_transit_millis = Some(transit);
        self.entries
            .insert(sequence, (sender_timestamp_millis, arrival_millis, payload));
        self.received_count += 1;
        true
    }

    /// Pops every packet whose playout time has arrived by
    /// `now_millis`, in sequence order. Gaps do not block later
    /// packets (loss concealment is the caller's job), but playout
    /// sequence only moves forward.
    pub fn poll(&mut self, now_millis: i64) -> Vec<(i64, T)> {
        let delay = self.current_delay_millis();
        let due: Vec<i64> = self
            .entries
            .iter()
            .filter(|(_, (_, arrival, _))| *arrival as f64 + delay <= now_millis as f64)
            .map(|(&sequence, _)| sequence)
            .collect();
        let mut out = Vec::with_capacity(due.len());
        for sequence in due {
            if let Some((_, _, payload)) = self.entries.remove(&sequence) {
                self.next_playout_sequence = Some(sequence + 1);
                self.played_count += 1;
                out.push((sequence, payload));
            }
        }
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn gf256_arithmetic() {
        assert_eq!(GaloisField256::multiply(0x57, 0x83), 0x31);
        assert_eq!(GaloisField256::multiply(0, 0x53), 0);
        assert_eq!(GaloisField256::divide(0x31, 0x83).unwrap(), 0x57);
        assert!(GaloisField256::divide(1, 0).is_err());
        for a in 1..=255u8 {
            let inverse = GaloisField256::inverse(a).unwrap();
            assert_eq!(GaloisField256::multiply(a, inverse), 1);
        }
        assert_eq!(GaloisField256::power(2, 8), 0x1D);
        assert_eq!(
            GaloisField256::evaluate_polynomial(&[1, 2, 3], 1),
            1 ^ 2 ^ 3
        );
    }

    #[test]
    fn reed_solomon_recovers_from_any_loss_pattern() {
        let codec = ReedSolomon::new(4, 2).unwrap();
        let data: Vec<Vec<u8>> = (0..4)
            .map(|shard| (0..16).map(|i| (shard * 37 + i * 11) as u8).collect())
            .collect();
        let parity = codec.encode_parity(&data).unwrap();
        assert!(codec.verify(&data, &parity));
        let all: Vec<Vec<u8>> = data.iter().chain(parity.iter()).cloned().collect();
        for mask in 0..64u32 {
            if mask.count_ones() != 4 {
                continue;
            }
            let received: BTreeMap<usize, Vec<u8>> = (0..6)
                .filter(|i| mask & (1 << i) != 0)
                .map(|i| (i, all[i].clone()))
                .collect();
            assert_eq!(
                codec.decode(&received).unwrap().unwrap(),
                data,
                "mask {mask:b}"
            );
        }
        let too_few: BTreeMap<usize, Vec<u8>> = (0..3).map(|i| (i, all[i].clone())).collect();
        assert!(codec.decode(&too_few).unwrap().is_none());
    }

    #[test]
    fn fec_packetizer_round_trip_with_loss() {
        let packetizer = FecPacketizer::new(8, 3).unwrap();
        let payload: Vec<u8> = (0..1000).map(|i| (i * 13 % 256) as u8).collect();
        let shards = packetizer.packetize(&payload).unwrap();
        assert_eq!(shards.len(), 11);
        let received: BTreeMap<usize, Vec<u8>> = shards
            .iter()
            .enumerate()
            .filter(|(i, _)| ![1, 5, 10].contains(i))
            .map(|(i, shard)| (i, shard.clone()))
            .collect();
        assert_eq!(packetizer.reassemble(&received).unwrap(), payload);
        let empty = packetizer.packetize(&[]).unwrap();
        let received: BTreeMap<usize, Vec<u8>> = empty.into_iter().enumerate().collect();
        assert_eq!(packetizer.reassemble(&received).unwrap(), Vec::<u8>::new());
    }

    #[test]
    fn rtt_estimator_jacobson_karels() {
        let mut rtt = RttEstimator::default();
        rtt.sample(100.0).unwrap();
        assert_eq!(rtt.smoothed_rtt_millis(), 100.0);
        assert_eq!(rtt.rtt_variation_millis(), 50.0);
        rtt.sample(120.0).unwrap();
        assert!((rtt.smoothed_rtt_millis() - 102.5).abs() < 1e-9);
        assert!((rtt.rtt_variation_millis() - 42.5).abs() < 1e-9);
        assert_eq!(rtt.min_rtt_millis(), 100.0);
        assert!((rtt.retransmission_timeout_millis() - 272.5).abs() < 1e-9);
        assert!(rtt.sample(-1.0).is_err());
    }

    #[test]
    fn congestion_slow_start_loss_and_timeout() {
        let mut cc = CongestionController::default();
        assert!(cc.in_slow_start());
        assert!(cc.can_send(1200));
        cc.on_send(1200);
        cc.on_ack(1200, Some(50.0), 0);
        assert_eq!(cc.bytes_in_flight(), 0);
        assert_eq!(cc.congestion_window_bytes(), 13_200.0);
        assert!(cc.on_loss(1000));
        assert!(!cc.in_slow_start());
        assert!((cc.congestion_window_bytes() - 9240.0).abs() < 1e-9);
        assert!(!cc.on_loss(1010));
        assert_eq!(cc.loss_events(), 1);
        cc.on_timeout(5000);
        assert_eq!(cc.congestion_window_bytes(), 2400.0);
        assert!(cc.pacing_rate_bytes_per_second() > 0.0);
    }

    #[test]
    fn packet_codec_round_trip_and_rejection() {
        let packet = UdpPacket {
            channel_id: 3,
            packet_sequence: 42,
            ack: 40,
            ack_bits: 0b101,
            message_id: 7,
            fragment_index: 1,
            fragment_count: 3,
            payload: b"hello".to_vec(),
        };
        let bytes = UdpPacketCodec::encode(&packet);
        assert_eq!(bytes.len(), 24 + 5);
        assert_eq!(UdpPacketCodec::decode(&bytes).unwrap(), packet);
        assert!(UdpPacketCodec::decode(&bytes[..10]).is_none());
        let mut corrupt = bytes.clone();
        corrupt[0] = 0;
        assert!(UdpPacketCodec::decode(&corrupt).is_none());
        let mut bad_channel = bytes.clone();
        bad_channel[3] = 99;
        assert!(UdpPacketCodec::decode(&bad_channel).is_none());
        let ack_only = UdpPacket {
            channel_id: 255,
            fragment_index: 0,
            fragment_count: 0,
            payload: Vec::new(),
            ..packet.clone()
        };
        assert_eq!(
            UdpPacketCodec::decode(&UdpPacketCodec::encode(&ack_only)).unwrap(),
            ack_only
        );
    }

    #[test]
    fn ack_tracker_bitfield_and_sequence_wrap() {
        let mut tracker = AckTracker::new();
        assert_eq!(tracker.ack_and_bits(), (-1, 0));
        for sequence in [10, 11, 13, 14] {
            assert!(tracker.record(sequence));
        }
        assert!(!tracker.record(13));
        let (ack, bits) = tracker.ack_and_bits();
        assert_eq!(ack, 14);
        assert_eq!(bits, 0b1101);
        assert_eq!(AckTracker::expand_ack(ack, bits), vec![10, 11, 13, 14]);
        assert!(SequenceMath::is_after(i32::MIN + 5, i32::MAX - 5));
        assert_eq!(SequenceMath::difference(3, 5), -2);
    }

    #[test]
    fn jitter_buffer_holds_then_plays_in_order() {
        let mut buffer = AdaptiveJitterBuffer::new(60.0, 300.0);
        assert!(buffer.offer(0, 0, 100, "a"));
        assert!(buffer.offer(1, 20, 118, "b"));
        assert_eq!(buffer.poll(150), [] as [(i64, &str); 0]);
        let played = buffer.poll(200);
        assert_eq!(played, vec![(0, "a"), (1, "b")]);
        assert!(!buffer.offer(1, 20, 210, "late"));
        assert_eq!(buffer.dropped_late_count(), 1);
        assert_eq!(buffer.played_count(), 2);
    }
}
