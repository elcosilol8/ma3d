//! Clock synchronisation and rate limiting for netcode.
//!
//! - [`ClockSync`]: estimates the offset and drift between the
//!   local clock and the server clock from ping samples
//!   (NTP-style four timestamps), using least-squares regression
//!   over a sliding window with outlier rejection. This is what
//!   lets clients render remote entities at `server_time -
//!   interpolation_delay` and timestamp inputs for lag compensation.
//! - [`TokenBucket`]: classic rate limiter for per-client bandwidth
//!   budgets and anti-spam on unreliable channels. Pure state
//!   machine over injected time, like the rest of the crate.

use super::{NetError, NetResult};

/// One ping exchange: client sends at `client_send`, server receives
/// at `server_receive`, replies at `server_send`, client receives
/// at `client_receive`. All seconds, each in its own clock.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct ClockSample {
    pub client_send: f64,
    pub server_receive: f64,
    pub server_send: f64,
    pub client_receive: f64,
}

impl ClockSample {
    /// Round-trip time excluding server processing.
    #[must_use]
    pub fn rtt(&self) -> f64 {
        (self.client_receive - self.client_send) - (self.server_send - self.server_receive)
    }

    /// NTP offset estimate: `server_time - client_time`.
    #[must_use]
    pub fn offset(&self) -> f64 {
        ((self.server_receive - self.client_send) + (self.server_send - self.client_receive)) * 0.5
    }

    fn validate(&self) -> NetResult<()> {
        let all_finite = self.client_send.is_finite()
            && self.server_receive.is_finite()
            && self.server_send.is_finite()
            && self.client_receive.is_finite();
        if !all_finite || self.client_receive < self.client_send || self.rtt() < 0.0 {
            return Err(NetError("clock sample timestamps inconsistent"));
        }
        Ok(())
    }
}

/// Offset + drift estimator over a sliding window of ping samples.
#[derive(Debug, Clone)]
pub struct ClockSync {
    samples: Vec<ClockSample>,
    capacity: usize,
    /// Regression result: server = client * (1 + drift) + offset,
    /// anchored at `anchor_client_time` to keep numbers small.
    offset_at_anchor: f64,
    drift: f64,
    anchor_client_time: f64,
    best_rtt: f64,
}

impl ClockSync {
    pub fn new(capacity: usize) -> NetResult<Self> {
        if capacity < 4 {
            return Err(NetError("clock sync capacity must be >= 4"));
        }
        Ok(Self {
            samples: Vec::new(),
            capacity,
            offset_at_anchor: 0.0,
            drift: 0.0,
            anchor_client_time: 0.0,
            best_rtt: f64::INFINITY,
        })
    }

    /// Adds a sample and refits. Samples whose RTT is more than
    /// 3x the best observed (plus 5 ms) are rejected as queueing
    /// outliers once enough samples exist — their offset estimate
    /// is biased by asymmetric delay. Returns true when accepted.
    pub fn add_sample(&mut self, sample: ClockSample) -> NetResult<bool> {
        sample.validate()?;
        let rtt = sample.rtt();
        if self.samples.len() >= 8 && rtt > self.best_rtt * 3.0 + 0.005 {
            return Ok(false);
        }
        self.best_rtt = self.best_rtt.min(rtt);
        self.samples.push(sample);
        while self.samples.len() > self.capacity {
            self.samples.remove(0);
        }
        self.refit();
        Ok(true)
    }

    fn refit(&mut self) {
        if self.samples.is_empty() {
            return;
        }
        // Least squares: offset(client_time) = offset_at_anchor +
        // drift * (client_time - anchor). Points are (mid client
        // time, measured offset), weighted toward low-RTT samples
        // (weight = 1 / (rtt + 1ms)).
        let anchor = self.samples[0].client_send;
        self.anchor_client_time = anchor;
        let mut sum_w = 0.0f64;
        let mut sum_wx = 0.0f64;
        let mut sum_wy = 0.0f64;
        let mut sum_wxx = 0.0f64;
        let mut sum_wxy = 0.0f64;
        for sample in &self.samples {
            let x = (sample.client_send + sample.client_receive) * 0.5 - anchor;
            let y = sample.offset();
            let w = 1.0 / (sample.rtt() + 0.001);
            sum_w += w;
            sum_wx += w * x;
            sum_wy += w * y;
            sum_wxx += w * x * x;
            sum_wxy += w * x * y;
        }
        let denominator = sum_w * sum_wxx - sum_wx * sum_wx;
        if denominator.abs() < 1e-12 || self.samples.len() < 2 {
            self.offset_at_anchor = sum_wy / sum_w;
            self.drift = 0.0;
            return;
        }
        self.drift = (sum_w * sum_wxy - sum_wx * sum_wy) / denominator;
        // Clamp drift to physically plausible crystal error
        // (+-1000 ppm); beyond that the fit is fitting noise.
        self.drift = self.drift.clamp(-0.001, 0.001);
        self.offset_at_anchor = (sum_wy - self.drift * sum_wx) / sum_w;
    }

    #[must_use]
    pub fn sample_count(&self) -> usize {
        self.samples.len()
    }

    #[must_use]
    pub fn best_rtt_seconds(&self) -> f64 {
        self.best_rtt
    }

    /// Estimated drift (server seconds per client second, minus 1).
    #[must_use]
    pub fn drift(&self) -> f64 {
        self.drift
    }

    /// Converts a client timestamp to estimated server time.
    #[must_use]
    pub fn to_server_time(&self, client_time: f64) -> f64 {
        client_time + self.offset_at_anchor + self.drift * (client_time - self.anchor_client_time)
    }

    /// Converts a server timestamp to estimated client time.
    #[must_use]
    pub fn to_client_time(&self, server_time: f64) -> f64 {
        // Invert server = client + offset + drift*(client-anchor).
        (server_time - self.offset_at_anchor + self.drift * self.anchor_client_time)
            / (1.0 + self.drift)
    }

    /// Current offset estimate at `client_time`.
    #[must_use]
    pub fn offset_at(&self, client_time: f64) -> f64 {
        self.to_server_time(client_time) - client_time
    }
}

/// Token-bucket rate limiter over injected time (seconds).
#[derive(Debug, Clone)]
pub struct TokenBucket {
    rate_per_second: f64,
    burst: f64,
    tokens: f64,
    last_refill: f64,
}

impl TokenBucket {
    /// Starts full. `rate_per_second` is the sustained budget
    /// (bytes or packets), `burst` the bucket capacity.
    pub fn new(rate_per_second: f64, burst: f64, now_seconds: f64) -> NetResult<Self> {
        if !rate_per_second.is_finite() || rate_per_second <= 0.0 {
            return Err(NetError("token bucket rate must be > 0"));
        }
        if !burst.is_finite() || burst < 1.0 {
            return Err(NetError("token bucket burst must be >= 1"));
        }
        Ok(Self {
            rate_per_second,
            burst,
            tokens: burst,
            last_refill: now_seconds,
        })
    }

    fn refill(&mut self, now_seconds: f64) {
        if now_seconds > self.last_refill {
            let elapsed = now_seconds - self.last_refill;
            self.tokens = (self.tokens + elapsed * self.rate_per_second).min(self.burst);
            self.last_refill = now_seconds;
        }
    }

    /// Tries to spend `cost` tokens at `now_seconds`.
    pub fn try_consume(&mut self, cost: f64, now_seconds: f64) -> bool {
        if cost <= 0.0 {
            return true;
        }
        self.refill(now_seconds);
        if self.tokens >= cost {
            self.tokens -= cost;
            true
        } else {
            false
        }
    }

    /// Tokens available at `now_seconds` (after refill).
    pub fn available(&mut self, now_seconds: f64) -> f64 {
        self.refill(now_seconds);
        self.tokens
    }

    /// Seconds until `cost` tokens will be available (0 if now).
    pub fn time_until_available(&mut self, cost: f64, now_seconds: f64) -> f64 {
        self.refill(now_seconds);
        if self.tokens >= cost {
            0.0
        } else if cost > self.burst {
            f64::INFINITY
        } else {
            (cost - self.tokens) / self.rate_per_second
        }
    }

    pub fn reset(&mut self, now_seconds: f64) {
        self.tokens = self.burst;
        self.last_refill = now_seconds;
    }
}

/// Interest management: which entities are relevant to a viewer,
/// by distance with hysteresis so entities at the boundary do not
/// flicker in/out of the replication set every tick.
#[derive(Debug, Clone)]
pub struct InterestSet {
    enter_radius: f32,
    exit_radius: f32,
    inside: std::collections::BTreeSet<u32>,
}

impl InterestSet {
    pub fn new(enter_radius: f32, exit_radius: f32) -> NetResult<Self> {
        if !enter_radius.is_finite() || enter_radius <= 0.0 {
            return Err(NetError("interest enter radius must be > 0"));
        }
        if !exit_radius.is_finite() || exit_radius < enter_radius {
            return Err(NetError("interest exit radius must be >= enter radius"));
        }
        Ok(Self {
            enter_radius,
            exit_radius,
            inside: std::collections::BTreeSet::new(),
        })
    }

    /// Updates membership from entity positions; returns
    /// `(entered, exited)` id lists, ascending.
    pub fn update(
        &mut self,
        viewer: [f32; 3],
        positions: &[(u32, [f32; 3])],
    ) -> (Vec<u32>, Vec<u32>) {
        let mut entered = Vec::new();
        let mut exited = Vec::new();
        let mut seen = std::collections::BTreeSet::new();
        for &(id, position) in positions {
            seen.insert(id);
            let dx = position[0] - viewer[0];
            let dy = position[1] - viewer[1];
            let dz = position[2] - viewer[2];
            let distance_sq = dx * dx + dy * dy + dz * dz;
            if self.inside.contains(&id) {
                if distance_sq > self.exit_radius * self.exit_radius {
                    self.inside.remove(&id);
                    exited.push(id);
                }
            } else if distance_sq <= self.enter_radius * self.enter_radius {
                self.inside.insert(id);
                entered.push(id);
            }
        }
        // Entities that vanished from the world exit the set.
        let vanished: Vec<u32> = self
            .inside
            .iter()
            .filter(|id| !seen.contains(id))
            .copied()
            .collect();
        for id in vanished {
            self.inside.remove(&id);
            exited.push(id);
        }
        entered.sort_unstable();
        exited.sort_unstable();
        (entered, exited)
    }

    #[must_use]
    pub fn contains(&self, id: u32) -> bool {
        self.inside.contains(&id)
    }

    #[must_use]
    pub fn len(&self) -> usize {
        self.inside.len()
    }

    #[must_use]
    pub fn is_empty(&self) -> bool {
        self.inside.is_empty()
    }

    #[must_use]
    pub fn members(&self) -> Vec<u32> {
        self.inside.iter().copied().collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Simulates a client clock offset by `offset` and drifting by
    /// `drift`, pinging a server every second with symmetric delay.
    fn simulated_samples(offset: f64, drift: f64, count: usize) -> Vec<ClockSample> {
        let mut samples = Vec::new();
        for i in 0..count {
            let client_send = i as f64;
            // Server time at send: client runs slow/fast by drift.
            let server_at_send = client_send * (1.0 + drift) + offset;
            let one_way = 0.025; // 25 ms each way
            let server_receive = server_at_send + one_way;
            let server_send = server_receive + 0.001;
            // Client clock advances 51 ms of real time at its rate.
            let client_receive = client_send + 0.051 / (1.0 + drift);
            samples.push(ClockSample {
                client_send,
                server_receive,
                server_send,
                client_receive,
            });
        }
        samples
    }

    #[test]
    fn clock_sync_recovers_offset_and_drift() {
        let mut sync = ClockSync::new(64).unwrap();
        for sample in simulated_samples(12.5, 0.000_2, 60) {
            assert!(sync.add_sample(sample).unwrap());
        }
        // At client time 60, server = 60*1.0002 + 12.5 = 72.512.
        let estimated = sync.to_server_time(60.0);
        assert!((estimated - 72.512).abs() < 0.005, "estimated {estimated}");
        assert!(
            (sync.drift() - 0.000_2).abs() < 0.000_05,
            "drift {}",
            sync.drift()
        );
        let back = sync.to_client_time(estimated);
        assert!((back - 60.0).abs() < 1e-6);
        assert!(sync.best_rtt_seconds() < 0.06);
    }

    #[test]
    fn clock_sync_rejects_outliers_and_bad_samples() {
        let mut sync = ClockSync::new(64).unwrap();
        for sample in simulated_samples(5.0, 0.0, 20) {
            sync.add_sample(sample).unwrap();
        }
        let before = sync.offset_at(20.0);
        // A sample stuck in a queue for 2 seconds.
        let outlier = ClockSample {
            client_send: 20.0,
            server_receive: 27.0,
            server_send: 27.001,
            client_receive: 22.051,
        };
        assert!(!sync.add_sample(outlier).unwrap());
        assert!((sync.offset_at(20.0) - before).abs() < 1e-9);
        assert!(sync
            .add_sample(ClockSample {
                client_send: 30.0,
                server_receive: 35.0,
                server_send: 35.0,
                client_receive: 29.0,
            })
            .is_err());
        assert!(ClockSync::new(2).is_err());
    }

    #[test]
    fn token_bucket_limits_and_refills() {
        let mut bucket = TokenBucket::new(100.0, 50.0, 0.0).unwrap();
        assert!(bucket.try_consume(50.0, 0.0));
        assert!(!bucket.try_consume(1.0, 0.0));
        assert!((bucket.time_until_available(10.0, 0.0) - 0.1).abs() < 1e-9);
        assert!(bucket.try_consume(10.0, 0.1));
        // Refill caps at burst even after long idle.
        assert_eq!(bucket.available(100.0), 50.0);
        assert_eq!(bucket.time_until_available(51.0, 100.0), f64::INFINITY);
        assert!(TokenBucket::new(0.0, 10.0, 0.0).is_err());
    }

    #[test]
    fn interest_set_hysteresis() {
        let mut interest = InterestSet::new(10.0, 12.0).unwrap();
        let (entered, exited) =
            interest.update([0.0; 3], &[(1, [5.0, 0.0, 0.0]), (2, [50.0, 0.0, 0.0])]);
        assert_eq!(entered, vec![1]);
        assert!(exited.is_empty(), "no exits expected");
        // Entity 1 drifts to 11: inside exit radius, stays.
        let (entered, exited) = interest.update([0.0; 3], &[(1, [11.0, 0.0, 0.0])]);
        assert!(entered.is_empty() && exited.is_empty(), "no churn expected");
        assert!(interest.contains(1));
        // Past exit radius: leaves. Then at 11 it does not re-enter
        // (enter radius is 10) — that gap is the hysteresis.
        let (_, exited) = interest.update([0.0; 3], &[(1, [13.0, 0.0, 0.0])]);
        assert_eq!(exited, vec![1]);
        let (entered, _) = interest.update([0.0; 3], &[(1, [11.0, 0.0, 0.0])]);
        assert!(entered.is_empty(), "no entries expected");
        // Vanished entities exit.
        interest.update([0.0; 3], &[(1, [5.0, 0.0, 0.0])]);
        let (_, exited) = interest.update([0.0; 3], &[]);
        assert_eq!(exited, vec![1]);
        assert!(interest.is_empty(), "interest set must be empty");
        assert!(InterestSet::new(12.0, 10.0).is_err());
    }
}
