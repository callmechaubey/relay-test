// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

//! Video frames over lossy UDP: sharding, Reed-Solomon parity, retransmission, reassembly.
//!
//! Each encoded frame is cut into equal shards plus parity shards. Any `k` of the `k + m`
//! shards rebuild the frame, so most losses cost nothing. When a frame is still short of
//! `k` shards after a short wait, the assembler asks the sender to retransmit exactly the
//! shards it needs (a NACK). Only a frame that is still unrecoverable after its deadline is
//! declared lost, and then the assembler asks for a keyframe. Frames are delivered strictly
//! in order, as soon as they're complete; there is no jitter buffer.
//!
//! Every shard carries the frame's timestamps, so the receiver can split the delay into
//! encoder, sender queue and network without any extra messages.

use crate::wire::{MAX_PLAINTEXT, channel};
use std::collections::{BTreeMap, VecDeque};

/// Bytes of the per-shard header that follow the channel byte.
pub const HEADER_LEN: usize = 31;
/// Frame bytes carried by one shard (even, as Reed-Solomon requires).
pub const SHARD_BYTES: usize = MAX_PLAINTEXT - 1 - HEADER_LEN;
pub const MAX_SHARDS_PER_FRAME: usize = 2048;
pub const MAX_FRAME_BYTES: usize = 2 * 1024 * 1024;
pub const FLAG_KEY_FRAME: u8 = 0x01;
/// The most shard indices one NACK asks for.
pub const MAX_NACK_SHARDS: usize = 32;

/// How long sent frames stay available for retransmission. Older than this a frame is too late to
/// show, and a repair would only add to the queue.
const RETRANSMIT_WINDOW_US: u64 = 300_000;
const RETRANSMIT_MAX_BYTES: usize = 8 * 1024 * 1024;

/// Parity is sized so a frame is unrecoverable with at most this probability.
const TARGET_FRAME_LOSS: f64 = 5e-4;
/// Loss estimates are clamped to this range: some parity always, and bounded cost.
const MIN_LOSS_ESTIMATE: f64 = 0.01;
const MAX_LOSS_ESTIMATE: f64 = 0.25;
const MAX_PENDING_FRAMES: usize = 64;
/// A missing frame is declared lost once a later frame is this many frames ahead: about 70 ms at
/// 60 fps, long enough for one NACK round trip on Wi-Fi.
const MAX_REORDER_FRAMES: u64 = 4;
/// NACK rounds for one missing frame before the assembler stops asking.
const MAX_NACK_ROUNDS: u8 = 3;

/// The times one frame passed through the sender, all on the sender's monotonic clock.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct FrameTimes {
    /// When the frame's pixels were captured.
    pub capture_us: u64,
    /// When the encoder produced the frame.
    pub encoded_us: u64,
    /// When the frame entered the sender's queue.
    pub enqueued_us: u64,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct ShardHeader {
    frame_id: u32,
    index: u16,
    data_shards: u16,
    parity_shards: u16,
    flags: u8,
    frame_len: u32,
    capture_us: u64,
    /// Encoder output time, in microseconds after capture (saturating).
    encoded_delta_us: u32,
    /// Sender queue entry time, in microseconds after capture (saturating).
    enqueued_delta_us: u32,
}

impl ShardHeader {
    fn write(&self, out: &mut Vec<u8>) {
        out.extend_from_slice(&self.frame_id.to_be_bytes()); // 0..4
        out.extend_from_slice(&self.index.to_be_bytes()); // 4..6
        out.extend_from_slice(&self.data_shards.to_be_bytes()); // 6..8
        out.extend_from_slice(&self.parity_shards.to_be_bytes()); // 8..10
        out.push(self.flags); // 10
        out.extend_from_slice(&self.frame_len.to_be_bytes()); // 11..15
        out.extend_from_slice(&self.capture_us.to_be_bytes()); // 15..23
        out.extend_from_slice(&self.encoded_delta_us.to_be_bytes()); // 23..27
        out.extend_from_slice(&self.enqueued_delta_us.to_be_bytes()); // 27..31
    }

    /// Parses and validates a header; `None` for anything inconsistent.
    fn parse(b: &[u8]) -> Option<Self> {
        if b.len() < HEADER_LEN {
            return None;
        }
        let h = Self {
            frame_id: u32::from_be_bytes(b[0..4].try_into().unwrap()),
            index: u16::from_be_bytes(b[4..6].try_into().unwrap()),
            data_shards: u16::from_be_bytes(b[6..8].try_into().unwrap()),
            parity_shards: u16::from_be_bytes(b[8..10].try_into().unwrap()),
            flags: b[10],
            frame_len: u32::from_be_bytes(b[11..15].try_into().unwrap()),
            capture_us: u64::from_be_bytes(b[15..23].try_into().unwrap()),
            encoded_delta_us: u32::from_be_bytes(b[23..27].try_into().unwrap()),
            enqueued_delta_us: u32::from_be_bytes(b[27..31].try_into().unwrap()),
        };
        let k = h.data_shards as usize;
        let total = k + h.parity_shards as usize;
        let len = h.frame_len as usize;
        let ok = k >= 1
            && total <= MAX_SHARDS_PER_FRAME
            && (h.index as usize) < total
            && len <= MAX_FRAME_BYTES
            && len <= k * SHARD_BYTES
            && (k == 1 || len > (k - 1) * SHARD_BYTES);
        ok.then_some(h)
    }

    fn times(&self) -> FrameTimes {
        FrameTimes {
            capture_us: self.capture_us,
            encoded_us: self.capture_us.saturating_add(self.encoded_delta_us as u64),
            enqueued_us: self.capture_us.saturating_add(self.enqueued_delta_us as u64),
        }
    }
}

/// Probability that more than `m` of `n` packets are lost, each independently with probability `p`.
fn loss_tail(n: usize, m: usize, p: f64) -> f64 {
    let q = 1.0 - p;
    let mut pmf = q.powi(n as i32);
    let mut cdf = pmf;
    for i in 0..m.min(n) {
        pmf *= (n - i) as f64 / (i + 1) as f64 * p / q;
        cdf += pmf;
    }
    (1.0 - cdf).max(0.0)
}

/// Fewest parity shards that keep a `k`-shard frame's loss probability under target.
fn parity_count(k: usize, loss: f64) -> usize {
    let cap = (k * 3).div_ceil(5).max(3).min(MAX_SHARDS_PER_FRAME - k);
    (1..=cap).find(|&m| loss_tail(k + m, m, loss) < TARGET_FRAME_LOSS).unwrap_or(cap)
}

/// The shards of one frame, ready to send. Each payload starts with the channel byte.
pub struct Shards {
    pub frame_id: u32,
    /// Data shards first, then parity; the position is the shard index.
    pub payloads: Vec<Vec<u8>>,
}

/// Sender side: turns encoded frames into channel payloads.
pub struct FrameSharder {
    next_frame_id: u32,
    loss_estimate: f64,
}

impl Default for FrameSharder {
    fn default() -> Self {
        Self::new()
    }
}

impl FrameSharder {
    pub fn new() -> Self {
        Self { next_frame_id: 0, loss_estimate: 0.02 }
    }

    /// Packet loss rate reported by the receiver (0..1); parity adapts to it.
    pub fn set_loss_estimate(&mut self, loss: f64) {
        self.loss_estimate = loss.clamp(MIN_LOSS_ESTIMATE, MAX_LOSS_ESTIMATE);
    }

    /// Shards one frame. Returns `None` if the frame is too large.
    pub fn shard(&mut self, frame: &[u8], flags: u8, times: FrameTimes) -> Option<Shards> {
        if frame.len() > MAX_FRAME_BYTES {
            return None;
        }
        let k = frame.len().div_ceil(SHARD_BYTES).max(1);
        let m = parity_count(k, self.loss_estimate);

        // Every data shard but the last is borrowed straight from the frame; the last is
        // zero-padded to full size, as Reed-Solomon needs equal shards.
        let last_start = (k - 1) * SHARD_BYTES;
        let mut last = vec![0u8; SHARD_BYTES];
        let tail = &frame[last_start.min(frame.len())..];
        last[..tail.len()].copy_from_slice(tail);
        let data: Vec<&[u8]> =
            (0..k).map(|i| if i == k - 1 { &last[..] } else { &frame[i * SHARD_BYTES..(i + 1) * SHARD_BYTES] }).collect();
        let parity = reed_solomon_simd::encode(k, m, &data).expect("shard counts and sizes are always valid");

        let frame_id = self.next_frame_id;
        self.next_frame_id = self.next_frame_id.wrapping_add(1);
        let delta = |t: u64| t.saturating_sub(times.capture_us).min(u32::MAX as u64) as u32;
        let mut header = ShardHeader {
            frame_id,
            index: 0,
            data_shards: k as u16,
            parity_shards: m as u16,
            flags,
            frame_len: frame.len() as u32,
            capture_us: times.capture_us,
            encoded_delta_us: delta(times.encoded_us),
            enqueued_delta_us: delta(times.enqueued_us),
        };
        let payloads = data
            .iter()
            .copied()
            .chain(parity.iter().map(Vec::as_slice))
            .enumerate()
            .map(|(i, shard)| {
                header.index = i as u16;
                let mut p = Vec::with_capacity(1 + HEADER_LEN + SHARD_BYTES);
                p.push(channel::VIDEO);
                header.write(&mut p);
                p.extend_from_slice(shard);
                p
            })
            .collect();
        Some(Shards { frame_id, payloads })
    }
}

struct SentFrame {
    frame_id: u32,
    sent_us: u64,
    payloads: Vec<Vec<u8>>,
}

/// Recently sent frames, kept so a NACK can be answered without encoding again.
#[derive(Default)]
pub struct SentFrames {
    frames: VecDeque<SentFrame>,
    bytes: usize,
}

impl SentFrames {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn remember(&mut self, frame_id: u32, now_us: u64, payloads: Vec<Vec<u8>>) {
        self.bytes += payloads.iter().map(Vec::len).sum::<usize>();
        self.frames.push_back(SentFrame { frame_id, sent_us: now_us, payloads });
        self.prune(now_us);
    }

    /// Payloads for the requested shard indices of one frame, if the frame is still remembered.
    pub fn fetch(&self, frame_id: u32, indices: &[u16]) -> Vec<Vec<u8>> {
        let Some(frame) = self.frames.iter().rev().find(|f| f.frame_id == frame_id) else {
            return Vec::new();
        };
        indices.iter().filter_map(|&i| frame.payloads.get(i as usize).cloned()).collect()
    }

    /// Forgets frames that are too old, or that would take too much memory.
    pub fn prune(&mut self, now_us: u64) {
        while let Some(front) = self.frames.front() {
            let too_old = now_us.saturating_sub(front.sent_us) > RETRANSMIT_WINDOW_US;
            let too_big = self.bytes > RETRANSMIT_MAX_BYTES;
            if !too_old && !too_big {
                break;
            }
            self.bytes -= front.payloads.iter().map(Vec::len).sum::<usize>();
            self.frames.pop_front();
        }
    }
}

#[derive(Debug, PartialEq, Eq)]
pub enum VideoEvent {
    /// A complete frame, in order.
    Frame { frame_id: u32, flags: u8, times: FrameTimes, data: Vec<u8> },
    /// Shard indices to ask the sender to retransmit for a frame that holds up the stream.
    Nack { frame_id: u32, indices: Vec<u16> },
    /// A frame was lost (or none has arrived yet): ask the sender for a keyframe.
    NeedKeyFrame,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct AssemblerStats {
    pub shards: u64,
    pub delivered: u64,
    /// Frames rebuilt from parity because data shards were missing.
    pub recovered: u64,
    /// Frames that were not complete when they came due, but arrived before being declared lost.
    pub late: u64,
    /// Frames declared lost.
    pub lost: u64,
    /// NACK requests sent for frames that held up the stream.
    pub nacks: u64,
}

struct Assembly {
    header: ShardHeader,
    shards: Vec<Option<Box<[u8]>>>,
    received: usize,
    data_received: usize,
    done: Option<Vec<u8>>,
    nack_rounds: u8,
    last_nack_us: u64,
}

impl Assembly {
    fn is_key(&self) -> bool {
        self.header.flags & FLAG_KEY_FRAME != 0
    }

    /// Rebuilds the frame once any `k` shards are present. Returns `Some(recovered)` when it
    /// completed now, where `recovered` means parity was needed.
    fn try_complete(&mut self) -> Option<bool> {
        let k = self.header.data_shards as usize;
        if self.done.is_some() || self.received < k {
            return None;
        }
        let recovered = self.data_received < k;
        let mut restored = BTreeMap::new();
        if recovered {
            let originals = self.shards[..k].iter().enumerate().filter_map(|(i, s)| s.as_ref().map(|s| (i, s)));
            let parity = self.shards[k..].iter().enumerate().filter_map(|(i, s)| s.as_ref().map(|s| (i, s)));
            restored = reed_solomon_simd::decode(k, self.header.parity_shards as usize, originals, parity).ok()?;
        }
        let mut data = Vec::with_capacity(k * SHARD_BYTES);
        for i in 0..k {
            match (&self.shards[i], restored.get(&i)) {
                (Some(s), _) => data.extend_from_slice(s),
                (None, Some(r)) => data.extend_from_slice(r),
                (None, None) => return None,
            }
        }
        data.truncate(self.header.frame_len as usize);
        self.done = Some(data);
        self.shards = Vec::new();
        Some(recovered)
    }
}

/// Receiver side: rebuilds frames, asks for retransmissions, and releases frames in order.
pub struct FrameAssembler {
    pending: BTreeMap<u64, Assembly>,
    next_expected: u64,
    awaiting_key: bool,
    blocked_since_us: Option<u64>,
    /// The frame at the head of the stream was not complete when newer frames came in.
    head_waited: bool,
    loss_timeout_us: u64,
    nack_after_us: u64,
    nack_interval_us: u64,
    rerequest_us: u64,
    last_request_us: u64,
    stats: AssemblerStats,
}

impl FrameAssembler {
    /// `loss_timeout_us`: how long a missing frame may hold up newer ones before it's
    /// declared lost. `rerequest_us`: how often to repeat a keyframe request.
    pub fn new(now_us: u64, loss_timeout_us: u64, rerequest_us: u64) -> Self {
        Self {
            pending: BTreeMap::new(),
            next_expected: 0,
            awaiting_key: true,
            blocked_since_us: None,
            head_waited: false,
            loss_timeout_us,
            nack_after_us: 5_000,
            nack_interval_us: 20_000,
            rerequest_us,
            last_request_us: now_us,
            stats: AssemblerStats::default(),
        }
    }

    pub fn stats(&self) -> AssemblerStats {
        self.stats
    }

    pub fn set_timing(&mut self, loss_timeout_us: u64, rerequest_us: u64) {
        self.loss_timeout_us = loss_timeout_us;
        self.rerequest_us = rerequest_us;
    }

    /// `after_us`: how long a frame may be blocked before asking for retransmission.
    /// `interval_us`: the least time between two requests for the same frame.
    pub fn set_nack_timing(&mut self, after_us: u64, interval_us: u64) {
        self.nack_after_us = after_us;
        self.nack_interval_us = interval_us;
    }

    /// Feeds one video payload (the bytes after the channel byte).
    pub fn push(&mut self, payload: &[u8], now_us: u64, events: &mut Vec<VideoEvent>) {
        let Some(header) = ShardHeader::parse(payload) else { return };
        if payload.len() != HEADER_LEN + SHARD_BYTES {
            return;
        }
        let id = header.frame_id as u64;
        if id < self.next_expected {
            return; // Already delivered or given up on.
        }
        self.stats.shards += 1;

        if !self.pending.contains_key(&id) && self.pending.len() >= MAX_PENDING_FRAMES {
            // Bounded memory: give up on the oldest frame to make room.
            let (&oldest, _) = self.pending.iter().next().unwrap();
            self.pending.remove(&oldest);
            if !self.awaiting_key && oldest <= self.next_expected {
                self.declare_lost(now_us, events);
            }
        }
        let total = (header.data_shards + header.parity_shards) as usize;
        let asm = self.pending.entry(id).or_insert_with(|| Assembly {
            header,
            shards: vec![None; total],
            received: 0,
            data_received: 0,
            done: None,
            nack_rounds: 0,
            last_nack_us: 0,
        });
        let consistent = ShardHeader { index: 0, ..asm.header } == ShardHeader { index: 0, ..header };
        if !consistent || asm.done.is_some() {
            return;
        }
        let slot = &mut asm.shards[header.index as usize];
        if slot.is_none() {
            *slot = Some(payload[HEADER_LEN..].into());
            asm.received += 1;
            if header.index < header.data_shards {
                asm.data_received += 1;
            }
            if asm.try_complete() == Some(true) {
                self.stats.recovered += 1;
            }
        }
        self.drain(now_us, events);
    }

    /// Call periodically (every few ms) to enforce deadlines, NACKs and repeat requests.
    pub fn poll(&mut self, now_us: u64, events: &mut Vec<VideoEvent>) {
        self.drain(now_us, events);
        self.maybe_nack(now_us, events);
        if self.awaiting_key && now_us.saturating_sub(self.last_request_us) >= self.rerequest_us {
            self.last_request_us = now_us;
            events.push(VideoEvent::NeedKeyFrame);
        }
    }

    /// Asks for the shards the blocked frame still needs, once it has waited `nack_after_us`.
    fn maybe_nack(&mut self, now_us: u64, events: &mut Vec<VideoEvent>) {
        let Some(since) = self.blocked_since_us else { return };
        if self.awaiting_key || now_us.saturating_sub(since) < self.nack_after_us {
            return;
        }
        let Some(asm) = self.pending.get_mut(&self.next_expected) else { return };
        if asm.done.is_some() || asm.nack_rounds >= MAX_NACK_ROUNDS {
            return;
        }
        if asm.nack_rounds > 0 && now_us.saturating_sub(asm.last_nack_us) < self.nack_interval_us {
            return;
        }
        // Enough shards to reach `k`; data shards come first in the index order.
        let k = asm.header.data_shards as usize;
        let needed = k.saturating_sub(asm.received).clamp(1, MAX_NACK_SHARDS);
        let indices: Vec<u16> =
            asm.shards.iter().enumerate().filter(|(_, slot)| slot.is_none()).take(needed).map(|(i, _)| i as u16).collect();
        if indices.is_empty() {
            return;
        }
        asm.nack_rounds += 1;
        asm.last_nack_us = now_us;
        self.stats.nacks += 1;
        events.push(VideoEvent::Nack { frame_id: self.next_expected as u32, indices });
    }

    fn declare_lost(&mut self, now_us: u64, events: &mut Vec<VideoEvent>) {
        self.stats.lost += 1;
        self.pending.remove(&self.next_expected);
        self.next_expected += 1;
        self.blocked_since_us = None;
        self.head_waited = false;
        if !self.awaiting_key {
            self.awaiting_key = true;
            self.last_request_us = now_us;
            events.push(VideoEvent::NeedKeyFrame);
        }
    }

    fn drain(&mut self, now_us: u64, events: &mut Vec<VideoEvent>) {
        loop {
            if self.awaiting_key {
                // Nothing decodes until a keyframe resets the decoder. Frames newer
                // than it (which may arrive first) stay pending; older ones go.
                let Some(key_id) = self.pending.iter().find(|(_, a)| a.is_key() && a.done.is_some()).map(|(&id, _)| id) else {
                    return;
                };
                self.pending.retain(|&id, _| id >= key_id);
                self.next_expected = key_id;
                self.awaiting_key = false;
                self.blocked_since_us = None;
                self.head_waited = false;
            }

            let next_done = self.pending.get(&self.next_expected).is_some_and(|a| a.done.is_some());
            if next_done {
                let a = self.pending.remove(&self.next_expected).unwrap();
                if std::mem::take(&mut self.head_waited) {
                    self.stats.late += 1;
                }
                events.push(VideoEvent::Frame {
                    frame_id: a.header.frame_id,
                    flags: a.header.flags,
                    times: a.header.times(),
                    data: a.done.unwrap(),
                });
                self.stats.delivered += 1;
                self.next_expected += 1;
                self.blocked_since_us = None;
                continue;
            }

            let Some((&newest, _)) = self.pending.iter().next_back() else { return };
            if newest <= self.next_expected {
                return; // Only the expected frame is in flight; nothing is blocked.
            }
            let since = *self.blocked_since_us.get_or_insert(now_us);
            self.head_waited = true;
            let timed_out = now_us.saturating_sub(since) >= self.loss_timeout_us;
            if timed_out || newest - self.next_expected >= MAX_REORDER_FRAMES {
                self.declare_lost(now_us, events);
                continue;
            }
            return;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    struct Lcg(u64);
    impl Lcg {
        fn next(&mut self) -> u64 {
            self.0 = self.0.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
            self.0 >> 33
        }
        fn chance(&mut self, p: f64) -> bool {
            (self.next() % 10_000) as f64 / 10_000.0 < p
        }
    }

    fn frame_bytes(n: usize, seed: u8) -> Vec<u8> {
        (0..n).map(|i| (i as u8).wrapping_mul(31).wrapping_add(seed)).collect()
    }

    fn times(pts: u64) -> FrameTimes {
        FrameTimes { capture_us: pts, encoded_us: pts + 3_000, enqueued_us: pts + 4_000 }
    }

    /// The payloads of one frame, without the channel byte, as the assembler is fed them.
    fn shard_all(s: &mut FrameSharder, frame: &[u8], flags: u8, pts: u64) -> Vec<Vec<u8>> {
        s.shard(frame, flags, times(pts)).unwrap().payloads.into_iter().map(|p| p[1..].to_vec()).collect()
    }

    fn frames(events: &[VideoEvent]) -> Vec<(u32, Vec<u8>)> {
        events
            .iter()
            .filter_map(|e| match e {
                VideoEvent::Frame { frame_id, data, .. } => Some((*frame_id, data.clone())),
                _ => None,
            })
            .collect()
    }

    #[test]
    fn shard_size_is_even_and_fills_datagram() {
        assert_eq!(SHARD_BYTES % 2, 0);
        assert_eq!(1 + HEADER_LEN + SHARD_BYTES, MAX_PLAINTEXT);
    }

    #[test]
    fn header_round_trips_timestamps() {
        let h = ShardHeader {
            frame_id: 7,
            index: 3,
            data_shards: 4,
            parity_shards: 2,
            flags: FLAG_KEY_FRAME,
            frame_len: 4000,
            capture_us: 123_456_789,
            encoded_delta_us: 4_000,
            enqueued_delta_us: 4_500,
        };
        let mut bytes = Vec::new();
        h.write(&mut bytes);
        assert_eq!(bytes.len(), HEADER_LEN);
        assert_eq!(ShardHeader::parse(&bytes), Some(h));
        assert_eq!(h.times(), FrameTimes { capture_us: 123_456_789, encoded_us: 123_460_789, enqueued_us: 123_461_289 });
    }

    #[test]
    fn lossless_stream_in_order() {
        let mut s = FrameSharder::new();
        let mut a = FrameAssembler::new(0, 25_000, 50_000);
        let mut ev = Vec::new();
        let sizes = [40_000, 3_000, 0, 1, SHARD_BYTES, SHARD_BYTES + 1, 9_000];
        let originals: Vec<Vec<u8>> = sizes.iter().enumerate().map(|(i, &n)| frame_bytes(n, i as u8)).collect();
        for (i, f) in originals.iter().enumerate() {
            let flags = if i == 0 { FLAG_KEY_FRAME } else { 0 };
            for p in shard_all(&mut s, f, flags, i as u64 * 16_666) {
                a.push(&p, i as u64 * 16_666, &mut ev);
            }
        }
        let got = frames(&ev);
        assert_eq!(got.len(), originals.len());
        for (i, (id, data)) in got.iter().enumerate() {
            assert_eq!(*id as usize, i);
            assert_eq!(data, &originals[i]);
        }
        assert_eq!(a.stats().recovered, 0);
        // Timestamps survive the trip.
        let Some(VideoEvent::Frame { times: t, .. }) = ev.iter().find(|e| matches!(e, VideoEvent::Frame { .. })) else {
            panic!("no frame")
        };
        assert_eq!(*t, times(0));
    }

    #[test]
    fn parity_adapts_to_frame_size_and_loss() {
        // Small frames need proportionally more parity than big ones.
        assert!(parity_count(1, 0.10) >= 3);
        assert!(parity_count(2, 0.10) as f64 / 2.0 > parity_count(80, 0.10) as f64 / 80.0);
        // More loss, more parity.
        assert!(parity_count(40, 0.10) > parity_count(40, 0.01));
        for k in [1, 2, 5, 30, 100, 400] {
            let m = parity_count(k, 0.05);
            assert!(loss_tail(k + m, m, 0.05) < TARGET_FRAME_LOSS, "k={k} m={m}");
        }
    }

    /// Frames that came out of a lossy stream, the frames sent, and the receiver's stats.
    type LossyOutcome = (Vec<(u32, Vec<u8>)>, Vec<Vec<u8>>, AssemblerStats);

    /// Streams frames through random loss. Like the real sender, it answers a keyframe
    /// request by making its next frame a keyframe.
    fn lossy_stream(seed: u64, loss: f64, frames_to_send: u64) -> LossyOutcome {
        let mut rng = Lcg(seed);
        let mut s = FrameSharder::new();
        s.set_loss_estimate(loss);
        let mut a = FrameAssembler::new(0, 25_000, 50_000);
        let mut ev = Vec::new();
        let mut originals = Vec::new();
        let mut want_key = true;
        let mut delivered = Vec::new();
        for i in 0..frames_to_send {
            let f = frame_bytes(2_000 + (rng.next() % 30_000) as usize, i as u8);
            let flags = if want_key { FLAG_KEY_FRAME } else { 0 };
            want_key = false;
            let now = i * 8_333;
            for p in shard_all(&mut s, &f, flags, now) {
                if !rng.chance(loss) {
                    a.push(&p, now, &mut ev);
                }
            }
            a.poll(now, &mut ev);
            want_key |= ev.contains(&VideoEvent::NeedKeyFrame);
            delivered.extend(frames(&ev));
            ev.clear();
            originals.push(f);
        }
        (delivered, originals, a.stats())
    }

    #[test]
    fn recovers_from_random_loss() {
        let (got, originals, st) = lossy_stream(7, 0.10, 600);
        // Every delivered frame is byte-exact and in order.
        let mut last = None;
        for (id, data) in &got {
            assert_eq!(data, &originals[*id as usize]);
            assert!(last.is_none_or(|l| *id > l));
            last = Some(*id);
        }
        assert!(st.recovered > 100, "parity should have repaired many frames: {st:?}");
        assert!(got.len() >= 590, "10% loss should cost almost nothing: {} of 600 delivered, {st:?}", got.len());
    }

    #[test]
    fn survives_heavy_loss() {
        // 20% loss is far worse than home Wi-Fi; the stream must keep flowing.
        let (got, _, st) = lossy_stream(11, 0.20, 600);
        assert!(got.len() >= 540, "{} of 600 delivered, {st:?}", got.len());
    }

    #[test]
    fn lost_frame_requests_keyframe_and_freezes_until_one_arrives() {
        let mut s = FrameSharder::new();
        let mut a = FrameAssembler::new(0, 25_000, 50_000);
        let mut ev = Vec::new();
        let key = frame_bytes(5_000, 1);
        for p in shard_all(&mut s, &key, FLAG_KEY_FRAME, 0) {
            a.push(&p, 0, &mut ev);
        }
        // Frame 1 vanishes entirely.
        let _ = shard_all(&mut s, &frame_bytes(5_000, 2), 0, 1);
        // Frames 2..=9 arrive; once frame 1 is 8 frames behind it's declared lost.
        for i in 2..=9u8 {
            for p in shard_all(&mut s, &frame_bytes(5_000, i + 1), 0, i as u64) {
                a.push(&p, 1_000, &mut ev);
            }
        }
        assert_eq!(frames(&ev).iter().map(|f| f.0).collect::<Vec<_>>(), vec![0]);
        assert!(ev.contains(&VideoEvent::NeedKeyFrame));
        assert_eq!(a.stats().lost, 1);

        // The request repeats while waiting.
        ev.clear();
        a.poll(60_000, &mut ev);
        assert_eq!(ev, vec![VideoEvent::NeedKeyFrame]);

        // A fresh keyframe resumes playback, followed by normal frames. The sender
        // has used ids 0..=9 already, so the keyframe is 10.
        ev.clear();
        let key2 = frame_bytes(5_000, 99);
        for p in shard_all(&mut s, &key2, FLAG_KEY_FRAME, 7) {
            a.push(&p, 70_000, &mut ev);
        }
        for p in shard_all(&mut s, &frame_bytes(5_000, 100), 0, 8) {
            a.push(&p, 70_000, &mut ev);
        }
        let got = frames(&ev);
        assert_eq!(got.iter().map(|f| f.0).collect::<Vec<_>>(), vec![10, 11]);
        assert_eq!(got[0].1, key2);
    }

    #[test]
    fn missing_frame_times_out() {
        let mut s = FrameSharder::new();
        let mut a = FrameAssembler::new(0, 25_000, 50_000);
        let mut ev = Vec::new();
        for p in shard_all(&mut s, &frame_bytes(100, 0), FLAG_KEY_FRAME, 0) {
            a.push(&p, 0, &mut ev);
        }
        let _lost = shard_all(&mut s, &frame_bytes(100, 1), 0, 1);
        for p in shard_all(&mut s, &frame_bytes(100, 2), 0, 2) {
            a.push(&p, 10_000, &mut ev);
        }
        a.poll(20_000, &mut ev);
        assert!(!ev.contains(&VideoEvent::NeedKeyFrame), "declared lost too early");
        a.poll(36_000, &mut ev);
        assert!(ev.contains(&VideoEvent::NeedKeyFrame));
    }

    #[test]
    fn waits_for_first_keyframe() {
        let mut s = FrameSharder::new();
        let mut a = FrameAssembler::new(0, 25_000, 50_000);
        let mut ev = Vec::new();
        for p in shard_all(&mut s, &frame_bytes(100, 0), 0, 0) {
            a.push(&p, 0, &mut ev);
        }
        assert!(frames(&ev).is_empty());
        for p in shard_all(&mut s, &frame_bytes(100, 1), FLAG_KEY_FRAME, 1) {
            a.push(&p, 0, &mut ev);
        }
        assert_eq!(frames(&ev).iter().map(|f| f.0).collect::<Vec<_>>(), vec![1]);
    }

    #[test]
    fn shards_of_two_frames_interleaved() {
        let mut s = FrameSharder::new();
        let mut a = FrameAssembler::new(0, 25_000, 50_000);
        let mut ev = Vec::new();
        let f0 = shard_all(&mut s, &frame_bytes(10_000, 0), FLAG_KEY_FRAME, 0);
        let f1 = shard_all(&mut s, &frame_bytes(10_000, 1), 0, 1);
        // Frame 1's shards all arrive before frame 0's.
        for p in f1.iter().chain(f0.iter()) {
            a.push(p, 0, &mut ev);
        }
        assert_eq!(frames(&ev).iter().map(|f| f.0).collect::<Vec<_>>(), vec![0, 1]);
    }

    #[test]
    fn late_frame_is_waited_for_not_declared_lost() {
        // A frame whose shards arrive 150 ms late, inside the loss deadline, is delivered
        // and counted as late, with no keyframe request.
        let mut s = FrameSharder::new();
        let mut a = FrameAssembler::new(0, 250_000, 50_000);
        let mut ev = Vec::new();
        for p in shard_all(&mut s, &frame_bytes(5_000, 0), FLAG_KEY_FRAME, 0) {
            a.push(&p, 0, &mut ev);
        }
        let late = shard_all(&mut s, &frame_bytes(5_000, 1), 0, 16_666);
        let next = shard_all(&mut s, &frame_bytes(5_000, 2), 0, 33_333);
        for p in next {
            a.push(&p, 40_000, &mut ev);
        }
        a.poll(100_000, &mut ev);
        assert!(!ev.contains(&VideoEvent::NeedKeyFrame));
        for p in late {
            a.push(&p, 150_000, &mut ev);
        }
        assert_eq!(frames(&ev).iter().map(|f| f.0).collect::<Vec<_>>(), vec![0, 1, 2]);
        assert_eq!(a.stats().late, 1);
        assert_eq!(a.stats().lost, 0);
    }

    #[test]
    fn nack_asks_for_exactly_the_missing_shards_and_recovers_the_frame() {
        // Lose more shards of frame 1 than parity can rebuild. The assembler must NACK the
        // missing indices, and retransmitting them completes the frame.
        let mut s = FrameSharder::new();
        s.set_loss_estimate(0.01);
        let mut sent = SentFrames::new();
        let mut a = FrameAssembler::new(0, 250_000, 50_000);
        a.set_nack_timing(5_000, 20_000);
        let mut ev = Vec::new();
        for p in shard_all(&mut s, &frame_bytes(5_000, 0), FLAG_KEY_FRAME, 0) {
            a.push(&p, 0, &mut ev);
        }
        // Frame 1 keeps only its first two shards.
        let shards = s.shard(&frame_bytes(20_000, 1), 0, times(16_666)).unwrap();
        sent.remember(shards.frame_id, 16_666, shards.payloads.clone());
        for (i, p) in shards.payloads.iter().enumerate() {
            if i < 2 {
                a.push(&p[1..], 16_666, &mut ev);
            }
        }
        // A later frame arrives, so frame 1 is blocking the stream.
        for p in shard_all(&mut s, &frame_bytes(5_000, 2), 0, 33_333) {
            a.push(&p, 33_333, &mut ev);
        }
        a.poll(40_000, &mut ev);
        let nack = ev.iter().find_map(|e| match e {
            VideoEvent::Nack { frame_id, indices } => Some((*frame_id, indices.clone())),
            _ => None,
        });
        let (frame_id, indices) = nack.expect("a NACK for the blocked frame");
        assert_eq!(frame_id, 1);
        assert!(!indices.is_empty() && indices.iter().all(|&i| i >= 2), "only missing shards: {indices:?}");

        // The sender answers from its buffer; the frame completes.
        ev.clear();
        for p in sent.fetch(frame_id, &indices) {
            a.push(&p[1..], 45_000, &mut ev);
        }
        let got = frames(&ev);
        assert_eq!(got.iter().map(|f| f.0).collect::<Vec<_>>(), vec![1, 2]);
        assert_eq!(got[0].1, frame_bytes(20_000, 1));
        assert_eq!(a.stats().lost, 0);
        assert!(a.stats().nacks >= 1);
    }

    #[test]
    fn sent_frames_answer_nacks_until_they_expire() {
        let mut sent = SentFrames::new();
        sent.remember(5, 0, vec![vec![1], vec![2], vec![3]]);
        assert_eq!(sent.fetch(5, &[2, 0]), vec![vec![3], vec![1]]);
        assert!(sent.fetch(5, &[9]).is_empty(), "out-of-range indices are ignored");
        assert!(sent.fetch(6, &[0]).is_empty(), "unknown frames are ignored");
        sent.prune(RETRANSMIT_WINDOW_US + 1);
        assert!(sent.fetch(5, &[0]).is_empty(), "frames older than the window are dropped");
    }

    #[test]
    fn garbage_never_panics() {
        let mut rng = Lcg(99);
        let mut a = FrameAssembler::new(0, 25_000, 50_000);
        let mut ev = Vec::new();
        for _ in 0..20_000 {
            let len = (rng.next() % (HEADER_LEN as u64 + SHARD_BYTES as u64 + 10)) as usize;
            let mut p: Vec<u8> = (0..len).map(|_| rng.next() as u8).collect();
            if len >= HEADER_LEN + 2 && rng.chance(0.5) {
                // Make headers plausible so validation paths get exercised.
                p[6] = 0;
                p[7] = (rng.next() % 5 + 1) as u8;
                p[8] = 0;
                p[9] = (rng.next() % 3) as u8;
                p[4] = 0;
                p[5] %= 8;
            }
            a.push(&p, 0, &mut ev);
            a.poll(1_000_000, &mut ev);
        }
    }

    #[test]
    fn rejects_inconsistent_headers() {
        let bad = |k: u16, m: u16, idx: u16, len: u32| {
            let mut v = Vec::new();
            ShardHeader {
                frame_id: 0,
                index: idx,
                data_shards: k,
                parity_shards: m,
                flags: 0,
                frame_len: len,
                capture_us: 0,
                encoded_delta_us: 0,
                enqueued_delta_us: 0,
            }
            .write(&mut v);
            ShardHeader::parse(&v).is_none()
        };
        assert!(bad(0, 1, 0, 0), "zero data shards");
        assert!(bad(2, 1, 3, 2000), "index out of range");
        assert!(bad(2, 1, 0, 100), "length too short for 2 shards");
        assert!(bad(1, 1, 0, SHARD_BYTES as u32 + 1), "length too long for 1 shard");
        assert!(bad(2000, 100, 0, 0), "too many shards");
        assert!(!bad(2, 1, 2, SHARD_BYTES as u32 + 5));
    }

    #[test]
    fn frame_ids_count_up_from_zero() {
        let mut s = FrameSharder::new();
        let ids: Vec<u32> = (0..5).map(|_| s.shard(&[7u8; 10], 0, times(0)).unwrap().frame_id).collect();
        assert_eq!(ids, vec![0, 1, 2, 3, 4]);
    }
}
