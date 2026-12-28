// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

//! Bandwidth estimation: keeps the video bitrate just under what the link carries.
//!
//! The controller reports, every 50 ms, how many packets it expected and received
//! and how much queuing delay it sees. The controlled phone adjusts the encoder:
//!
//! * **Queuing delay is the main signal.** Growing delay means a router or Wi-Fi
//!   buffer is filling. That's exactly the lag we must avoid, so it triggers a cut.
//!   It's the median of the last half second, so a jitter spike on one report doesn't.
//! * **Loss alone is not.** Wi-Fi loses packets to interference without being
//!   congested; parity already covers that. Only heavy packet loss cuts. A lost
//!   frame is repaired by retransmission, so it doesn't cut on its own.
//! * **Ramp-up** is fast until the first sign of congestion, then gentle.

use std::collections::VecDeque;

/// Controller → controlled report.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Feedback {
    pub packets_expected: u32,
    pub packets_received: u32,
    /// Frames the controller gave up on since the last report.
    pub frames_lost: u32,
    /// Queuing on the network: the round trip above the route's own delay (not the sender's queue).
    pub queue_delay_us: u32,
}

impl Feedback {
    pub const LEN: usize = 16;

    pub fn encode(&self) -> [u8; Self::LEN] {
        let mut b = [0u8; Self::LEN];
        b[0..4].copy_from_slice(&self.packets_expected.to_be_bytes());
        b[4..8].copy_from_slice(&self.packets_received.to_be_bytes());
        b[8..12].copy_from_slice(&self.frames_lost.to_be_bytes());
        b[12..16].copy_from_slice(&self.queue_delay_us.to_be_bytes());
        b
    }

    pub fn decode(b: &[u8]) -> Option<Self> {
        if b.len() != Self::LEN {
            return None;
        }
        let u = |i: usize| u32::from_be_bytes(b[i..i + 4].try_into().unwrap());
        Some(Self { packets_expected: u(0), packets_received: u(4), frames_lost: u(8), queue_delay_us: u(12) })
    }

    pub fn loss(&self) -> f64 {
        if self.packets_expected == 0 {
            return 0.0;
        }
        1.0 - (self.packets_received.min(self.packets_expected) as f64 / self.packets_expected as f64)
    }
}

const DECREASE_INTERVAL_US: u64 = 200_000;
const QUEUE_CONGESTED_US: u32 = 60_000;
const QUEUE_SEVERE_US: u32 = 120_000;
const QUEUE_RISING_US: u32 = 40_000;
/// Reports the queue median is taken over: half a second at one report per 50 ms.
const QUEUE_WINDOW: usize = 10;
const LOSS_CONGESTED: f64 = 0.08;
/// Only report a new bitrate when it moved this much, to spare the encoder.
const REPORT_THRESHOLD: f64 = 0.05;

pub struct BitrateController {
    bitrate: f64,
    min: f64,
    max: f64,
    reported: f64,
    last_decrease_us: Option<u64>,
    slow_start: bool,
    loss_ewma: f64,
    /// The last few queue reports; their median is the queue.
    queue_samples: VecDeque<u32>,
}

impl BitrateController {
    pub fn new(start: u32, min: u32, max: u32) -> Self {
        let start = (start.clamp(min, max)) as f64;
        Self {
            bitrate: start,
            min: min as f64,
            max: max as f64,
            reported: start,
            last_decrease_us: None,
            slow_start: true,
            loss_ewma: 0.0,
            queue_samples: VecDeque::with_capacity(QUEUE_WINDOW),
        }
    }

    pub fn bitrate(&self) -> u32 {
        self.bitrate as u32
    }

    /// Smoothed packet loss, used to size video parity.
    pub fn loss_estimate(&self) -> f64 {
        self.loss_ewma
    }

    /// Applies one report. Returns the new bitrate when it changed enough to apply.
    pub fn on_feedback(&mut self, fb: &Feedback, now_us: u64) -> Option<u32> {
        let loss = fb.loss();
        self.loss_ewma = 0.8 * self.loss_ewma + 0.2 * loss;

        // Wi-Fi jitter spikes single reports (60 ms over a 12 ms baseline is ordinary on 2.4 GHz),
        // so the queue is the median of the last half second: only a queue that stays up counts.
        if self.queue_samples.len() == QUEUE_WINDOW {
            self.queue_samples.pop_front();
        }
        self.queue_samples.push_back(fb.queue_delay_us);
        // Until the window is full there is no median to trust: a session's first reports carry the
        // first keyframe and Wi-Fi waking up. Loss can still cut during that time.
        let queue = if self.queue_samples.len() == QUEUE_WINDOW { median(&self.queue_samples) } else { 0 };

        let severe = queue >= QUEUE_SEVERE_US;
        // Lost frames aren't a signal of their own: retransmission and parity repair most of them,
        // and the packet loss above counts what they missed.
        let congested = severe || queue >= QUEUE_CONGESTED_US || loss >= LOSS_CONGESTED;
        let rising = queue >= QUEUE_RISING_US;

        if congested {
            self.slow_start = false;
            let can_cut = self.last_decrease_us.is_none_or(|t| now_us.saturating_sub(t) >= DECREASE_INTERVAL_US);
            if can_cut {
                self.bitrate *= if severe { 0.6 } else { 0.8 };
                self.last_decrease_us = Some(now_us);
            }
        } else if !rising {
            // Per 50 ms report: ~50%/s while probing, ~10%/s afterwards.
            self.bitrate *= if self.slow_start { 1.02 } else { 1.005 };
        }
        self.bitrate = self.bitrate.clamp(self.min, self.max);

        if (self.bitrate - self.reported).abs() / self.reported >= REPORT_THRESHOLD {
            self.reported = self.bitrate;
            Some(self.bitrate as u32)
        } else {
            None
        }
    }
}

/// The median of the samples (the upper middle value when the count is even).
fn median(samples: &VecDeque<u32>) -> u32 {
    let mut sorted: Vec<u32> = samples.iter().copied().collect();
    sorted.sort_unstable();
    sorted[sorted.len() / 2]
}

/// Measures the bitrate that actually arrives, one second at a time.
#[derive(Default)]
pub struct RateMeter {
    window_start_us: Option<u64>,
    bytes: u64,
    bps: u32,
}

impl RateMeter {
    const WINDOW_US: u64 = 1_000_000;

    pub fn new() -> Self {
        Self::default()
    }

    /// Counts `bytes` arriving at `now_us`. The rate changes when a window closes.
    pub fn add(&mut self, bytes: usize, now_us: u64) {
        let start = *self.window_start_us.get_or_insert(now_us);
        self.bytes += bytes as u64;
        let elapsed = now_us.saturating_sub(start);
        if elapsed >= Self::WINDOW_US {
            self.bps = (self.bytes * 8 * 1_000_000 / elapsed) as u32;
            self.bytes = 0;
            self.window_start_us = Some(now_us);
        }
    }

    /// Bits per second over the last closed window.
    pub fn bps(&self) -> u32 {
        self.bps
    }
}

/// Controller side: estimates queuing delay from frame capture and arrival times.
///
/// `arrival - capture` is the one-way delay plus an unknown but constant clock
/// offset. Its minimum over a sliding window is the uncongested baseline; whatever
/// sits above the baseline is time spent waiting in queues.
pub struct DelayEstimator {
    buckets: [i64; 10],
    bucket_start_us: u64,
    current: usize,
    smoothed_us: f64,
}

const BUCKET_US: u64 = 1_000_000;

impl Default for DelayEstimator {
    fn default() -> Self {
        Self::new()
    }
}

impl DelayEstimator {
    pub fn new() -> Self {
        Self { buckets: [i64::MAX; 10], bucket_start_us: 0, current: 0, smoothed_us: 0.0 }
    }

    pub fn on_frame(&mut self, capture_us: u64, arrival_us: u64) {
        if arrival_us.saturating_sub(self.bucket_start_us) >= BUCKET_US {
            self.bucket_start_us = arrival_us;
            self.current = (self.current + 1) % self.buckets.len();
            self.buckets[self.current] = i64::MAX;
        }
        let owd = arrival_us as i64 - capture_us as i64;
        self.buckets[self.current] = self.buckets[self.current].min(owd);
        let base = *self.buckets.iter().min().unwrap();
        let queued = (owd - base).max(0) as f64;
        self.smoothed_us = 0.7 * self.smoothed_us + 0.3 * queued;
    }

    pub fn queue_delay_us(&self) -> u32 {
        self.smoothed_us.min(u32::MAX as f64) as u32
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const MS: u64 = 1_000;

    fn clean() -> Feedback {
        Feedback { packets_expected: 100, packets_received: 100, frames_lost: 0, queue_delay_us: 2_000 }
    }

    #[test]
    fn feedback_round_trip() {
        let fb = Feedback { packets_expected: 1, packets_received: 2, frames_lost: 3, queue_delay_us: 4 };
        assert_eq!(Feedback::decode(&fb.encode()), Some(fb));
        assert_eq!(Feedback::decode(&[0; 3]), None);
    }

    #[test]
    fn ramps_up_on_a_clean_link_then_backs_off_on_queuing() {
        let mut c = BitrateController::new(4_000_000, 2_000_000, 40_000_000);
        let mut now = 0;
        for _ in 0..40 {
            now += 50 * MS;
            c.on_feedback(&clean(), now);
        }
        assert!(c.bitrate() > 8_000_000, "slow start should have doubled it: {}", c.bitrate());

        // Queuing has to last: the median of the recent reports must cross the threshold.
        let before = c.bitrate();
        for _ in 0..8 {
            now += 50 * MS;
            c.on_feedback(&Feedback { queue_delay_us: 80_000, ..clean() }, now);
        }
        let low = c.bitrate();
        assert!((low as f64) < before as f64 * 0.9, "{before} -> {low}");

        // After congestion, growth is gentle.
        for _ in 0..20 {
            now += 50 * MS;
            c.on_feedback(&clean(), now);
        }
        assert!((c.bitrate() as f64) < low as f64 * 1.2);
    }

    #[test]
    fn light_wifi_loss_does_not_cut() {
        let mut c = BitrateController::new(10_000_000, 2_000_000, 40_000_000);
        for i in 1..=20 {
            c.on_feedback(&Feedback { packets_received: 97, ..clean() }, i * 50 * MS);
        }
        assert!(c.bitrate() >= 10_000_000);
        assert!(c.loss_estimate() > 0.02);
    }

    #[test]
    fn a_lost_frame_repaired_by_retransmission_does_not_cut() {
        // One frame missing from a 50 ms window is a few packets, and retransmission repairs it.
        // Cutting on it walked the bitrate down to its floor during a plain scroll.
        let mut c = BitrateController::new(12_000_000, 2_000_000, 40_000_000);
        let before = c.bitrate();
        c.on_feedback(&Feedback { frames_lost: 1, ..clean() }, 50 * MS);
        assert!(c.bitrate() >= before, "cut from {before} to {}", c.bitrate());
    }

    #[test]
    fn heavy_packet_loss_still_cuts() {
        let mut c = BitrateController::new(12_000_000, 2_000_000, 40_000_000);
        let before = c.bitrate();
        c.on_feedback(&Feedback { packets_received: 80, ..clean() }, 50 * MS);
        assert!(c.bitrate() < before);
    }

    #[test]
    fn wifi_jitter_spikes_do_not_cut() {
        // A 60 ms spike every third report is Wi-Fi jitter over a 12 ms baseline, not a queue.
        let mut c = BitrateController::new(12_000_000, 2_000_000, 40_000_000);
        let start = c.bitrate();
        for i in 1..=30 {
            let queue = if i % 3 == 0 { 60_000 } else { 12_000 };
            c.on_feedback(&Feedback { queue_delay_us: queue, ..clean() }, i * 50 * MS);
        }
        assert!(c.bitrate() >= start, "jitter cut the bitrate to {}", c.bitrate());
    }

    #[test]
    fn startup_spikes_do_not_cut() {
        // The first reports of a session carry the first keyframe and Wi-Fi waking up. A 160 ms
        // queue there is not congestion: with only two samples the median was the spike itself.
        let mut c = BitrateController::new(12_000_000, 2_000_000, 40_000_000);
        let start = c.bitrate();
        for i in 1..=5 {
            c.on_feedback(&Feedback { queue_delay_us: 160_000, ..clean() }, i * 50 * MS);
        }
        assert!(c.bitrate() >= start, "a start-up spike cut the bitrate to {}", c.bitrate());
    }

    #[test]
    fn respects_bounds() {
        let mut c = BitrateController::new(3_000_000, 2_000_000, 40_000_000);
        for i in 1..=50 {
            c.on_feedback(&Feedback { queue_delay_us: 200_000, ..clean() }, i * 300 * MS);
        }
        assert_eq!(c.bitrate(), 2_000_000);
    }

    #[test]
    fn rate_meter_reports_the_bits_that_arrived_per_second() {
        let mut m = RateMeter::new();
        for i in 0..10 {
            m.add(1_000, i * 100 * MS);
        }
        assert_eq!(m.bps(), 0, "the first window has not closed yet");
        m.add(1_000, 1_000 * MS);
        assert_eq!(m.bps(), 88_000, "11 kB in one second is 88 kbit/s");
    }

    #[test]
    fn delay_estimator_sees_queue_above_baseline() {
        let mut d = DelayEstimator::new();
        // Clock offset 5 s, base delay 3 ms.
        let offset = 5_000_000i64;
        let mut t = 10_000_000u64;
        for _ in 0..100 {
            t += 16_000;
            d.on_frame((t as i64 - offset - 3_000) as u64, t);
        }
        assert!(d.queue_delay_us() < 500);
        for _ in 0..20 {
            t += 16_000;
            d.on_frame((t as i64 - offset - 33_000) as u64, t);
        }
        assert!(d.queue_delay_us() > 25_000, "{}", d.queue_delay_us());
    }
}
