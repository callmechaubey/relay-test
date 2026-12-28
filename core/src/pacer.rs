// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

//! Send pacing: a token bucket in front of the socket.
//!
//! A keyframe is 100-200 datagrams sent back to back. Sent that way they queue in the
//! Wi-Fi driver, and everything behind them waits. The pacer releases datagrams at a rate
//! just above the encoder's target, so the queue stays short. Retransmissions go first.
//! A typical frame fits in the burst allowance and leaves at once; only the part beyond it is
//! paced. Input and control messages skip the pacer altogether, so they never wait behind video.

use crate::wire::{DATA_HEADER_LEN, MAX_DATAGRAM};
use std::collections::{BTreeSet, VecDeque};

/// Bytes a datagram occupies beyond its plaintext: the data header and the AEAD tag.
pub const WIRE_OVERHEAD: usize = DATA_HEADER_LEN + crate::noise::TAG_LEN;

const MIN_RATE_BPS: u64 = 500_000;
/// The bucket holds at least this much, so a typical frame (up to about 40 datagrams, roughly
/// 48 KB) leaves in one burst. Larger frames, keyframes included, are paced after the burst.
const MIN_BUCKET_BYTES: f64 = 40.0 * MAX_DATAGRAM as f64;

/// One datagram waiting to be sent.
#[derive(Debug, PartialEq, Eq)]
pub struct Packet {
    /// Channel byte and body. It is encrypted when it is sent.
    pub plaintext: Vec<u8>,
    /// The frame a video packet belongs to; lets stale frames be dropped.
    pub frame_id: u32,
    /// Whether that frame is a keyframe. A keyframe still waiting is never dropped part-way.
    pub key_frame: bool,
}

/// What the sender should do next.
#[derive(Debug, PartialEq, Eq)]
pub enum Next {
    /// Send this packet now.
    Send(Box<Packet>),
    /// Nothing may be sent for this many microseconds.
    Wait(u64),
    /// The queue is empty.
    Idle,
}

pub struct Pacer {
    retransmits: VecDeque<Packet>,
    video: VecDeque<Packet>,
    queued_bytes: usize,
    rate_bytes_per_us: f64,
    bucket_bytes: f64,
    tokens: f64,
    last_us: u64,
    /// The frame whose packets were sent most recently, if it may have more still queued.
    sending_frame: Option<u32>,
}

impl Pacer {
    pub fn new(rate_bps: u64, now_us: u64) -> Self {
        let mut pacer = Self {
            retransmits: VecDeque::new(),
            video: VecDeque::new(),
            queued_bytes: 0,
            rate_bytes_per_us: 0.0,
            bucket_bytes: MIN_BUCKET_BYTES,
            tokens: MIN_BUCKET_BYTES,
            last_us: now_us,
            sending_frame: None,
        };
        pacer.set_rate(rate_bps, now_us);
        pacer.tokens = pacer.bucket_bytes;
        pacer
    }

    /// Changes the sending rate. Tokens accrued so far are counted at the old rate.
    pub fn set_rate(&mut self, rate_bps: u64, now_us: u64) {
        self.refill(now_us);
        let bps = rate_bps.max(MIN_RATE_BPS) as f64;
        self.rate_bytes_per_us = bps / 8.0 / 1_000_000.0;
        // A millisecond's worth of tokens may build up, on top of the minimum bucket.
        self.bucket_bytes = MIN_BUCKET_BYTES + self.rate_bytes_per_us * 1_000.0;
        self.tokens = self.tokens.min(self.bucket_bytes);
    }

    #[cfg(test)]
    pub fn rate_bps(&self) -> u64 {
        (self.rate_bytes_per_us * 8.0 * 1_000_000.0) as u64
    }

    pub fn push_video(&mut self, packet: Packet) {
        self.queued_bytes += packet.plaintext.len() + WIRE_OVERHEAD;
        self.video.push_back(packet);
    }

    pub fn push_retransmit(&mut self, packet: Packet) {
        self.queued_bytes += packet.plaintext.len() + WIRE_OVERHEAD;
        self.retransmits.push_back(packet);
    }

    /// Repairs waiting to be sent.
    pub fn retransmits_waiting(&self) -> usize {
        self.retransmits.len()
    }

    /// How long the queued video takes to send at the current rate.
    pub fn queued_video_us(&self) -> u64 {
        let queued: usize = self.video.iter().map(|p| p.plaintext.len() + WIRE_OVERHEAD).sum();
        (queued as f64 / self.rate_bytes_per_us) as u64
    }

    /// Drops queued video older than `frame_id`: those frames are too late to use once a
    /// newer frame is ready. A frame already partly sent is finished instead, since the part
    /// on the wire would be wasted. Returns how many frames lost packets.
    pub fn drop_frames_before(&mut self, frame_id: u32) -> usize {
        let mut dropped = BTreeSet::new();
        let mut kept = VecDeque::with_capacity(self.video.len());
        while let Some(packet) = self.video.pop_front() {
            if packet.frame_id < frame_id && Some(packet.frame_id) != self.sending_frame {
                self.queued_bytes -= packet.plaintext.len() + WIRE_OVERHEAD;
                dropped.insert(packet.frame_id);
            } else {
                kept.push_back(packet);
            }
        }
        self.video = kept;
        dropped.len()
    }

    /// The newest keyframe still waiting in the video queue, by frame id.
    pub fn newest_queued_keyframe(&self) -> Option<u32> {
        self.video.iter().rev().find(|p| p.key_frame).map(|p| p.frame_id)
    }

    /// The next action at time `now_us`.
    pub fn next(&mut self, now_us: u64) -> Next {
        self.refill(now_us);
        let size = match self.retransmits.front().or(self.video.front()) {
            Some(head) => (head.plaintext.len() + WIRE_OVERHEAD) as f64,
            None => return Next::Idle,
        };
        if self.tokens < size {
            let wait = ((size - self.tokens) / self.rate_bytes_per_us).ceil() as u64;
            return Next::Wait(wait.max(1));
        }
        self.tokens -= size;
        let packet = if self.retransmits.is_empty() {
            let packet = self.video.pop_front().expect("the queue had a head a moment ago");
            self.sending_frame = Some(packet.frame_id);
            packet
        } else {
            self.retransmits.pop_front().expect("the queue had a head a moment ago")
        };
        self.queued_bytes -= packet.plaintext.len() + WIRE_OVERHEAD;
        Next::Send(Box::new(packet))
    }

    fn refill(&mut self, now_us: u64) {
        let elapsed = now_us.saturating_sub(self.last_us) as f64;
        self.tokens = (self.tokens + elapsed * self.rate_bytes_per_us).min(self.bucket_bytes);
        self.last_us = now_us;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn packet(frame_id: u32, len: usize) -> Packet {
        Packet { plaintext: vec![3; len], frame_id, key_frame: false }
    }

    fn keyframe_packet(frame_id: u32, len: usize) -> Packet {
        Packet { plaintext: vec![3; len], frame_id, key_frame: true }
    }

    /// Steps a fake clock through `span_us` and returns the wire bytes released meanwhile.
    fn bytes_sent_in(pacer: &mut Pacer, start_us: u64, span_us: u64) -> usize {
        let end = start_us + span_us;
        let mut now = start_us;
        let mut sent = 0;
        loop {
            match pacer.next(now) {
                Next::Send(p) => sent += p.plaintext.len() + WIRE_OVERHEAD,
                Next::Wait(us) => now += us.max(1),
                Next::Idle => break,
            }
            if now >= end {
                break;
            }
        }
        sent
    }

    #[test]
    fn sends_at_the_configured_rate() {
        // 8 Mbps is 1 MB/s, so one second should release about 1 MB of video.
        let mut pacer = Pacer::new(8_000_000, 0);
        for _ in 0..2_000 {
            pacer.push_video(packet(0, 1_100));
        }
        let sent = bytes_sent_in(&mut pacer, 0, 1_000_000);
        // The first bucketful leaves at once, so it counts toward the second as well.
        let target = 1_000_000usize + MIN_BUCKET_BYTES as usize;
        assert!((sent as f64 - target as f64).abs() < target as f64 * 0.05, "sent {sent} bytes, wanted about {target}");
    }

    #[test]
    fn a_typical_frame_leaves_in_one_burst() {
        // A 30 KB frame is 25 datagrams. One at a time at the 12 Mbit/s floor it would take about
        // 20 ms to leave; the burst allowance lets all of it go at once.
        let mut pacer = Pacer::new(12_000_000, 0);
        for _ in 0..25 {
            pacer.push_video(packet(1, MAX_DATAGRAM - WIRE_OVERHEAD));
        }
        for _ in 0..25 {
            assert!(matches!(pacer.next(0), Next::Send(_)), "a datagram of a typical frame waited");
        }
    }

    #[test]
    fn a_large_frame_is_paced_after_the_burst() {
        // A keyframe is 100 datagrams or more. About 41 leave at once, then the pacer waits.
        let mut pacer = Pacer::new(12_000_000, 0);
        for _ in 0..100 {
            pacer.push_video(packet(1, MAX_DATAGRAM - WIRE_OVERHEAD));
        }
        let mut burst = 0;
        while let Next::Send(_) = pacer.next(0) {
            burst += 1;
        }
        assert!((35..=45).contains(&burst), "{burst} datagrams left before the pacer waited");
    }

    #[test]
    fn retransmits_go_before_queued_video() {
        let mut pacer = Pacer::new(100_000_000, 0);
        pacer.push_video(packet(9, 100));
        pacer.push_retransmit(packet(4, 100));
        match pacer.next(10_000) {
            Next::Send(p) => assert_eq!(p.frame_id, 4),
            other => panic!("expected the retransmit first, got {other:?}"),
        }
        match pacer.next(10_000) {
            Next::Send(p) => assert_eq!(p.frame_id, 9),
            other => panic!("expected the video next, got {other:?}"),
        }
        assert_eq!(pacer.next(10_000), Next::Idle);
    }

    #[test]
    fn waits_when_the_bucket_is_empty() {
        let mut pacer = Pacer::new(1_000_000, 0);
        for _ in 0..50 {
            pacer.push_video(packet(0, 1_100));
        }
        let mut waited = false;
        for _ in 0..50 {
            if let Next::Wait(us) = pacer.next(0) {
                assert!(us > 0);
                waited = true;
                break;
            }
            // Spend the bucket without advancing time.
        }
        assert!(waited, "a 1 Mbps pacer must hold back a burst of 50 datagrams");
    }

    #[test]
    fn drops_only_frames_older_than_the_given_one() {
        let mut pacer = Pacer::new(10_000_000, 0);
        pacer.push_video(packet(1, 100));
        pacer.push_video(packet(1, 100));
        pacer.push_video(packet(2, 100));
        pacer.push_video(packet(3, 100));
        assert_eq!(pacer.drop_frames_before(3), 2, "frames 1 and 2 are stale");
        assert_eq!(pacer.video.len(), 1);
        assert_eq!(pacer.video.front().unwrap().frame_id, 3);
    }

    #[test]
    fn a_frame_already_partly_sent_is_finished_not_dropped() {
        let mut pacer = Pacer::new(10_000_000, 0);
        for _ in 0..3 {
            pacer.push_video(packet(1, 100));
        }
        pacer.push_video(packet(2, 100));
        // One packet of frame 1 goes out, so frame 1 is in progress.
        assert!(matches!(pacer.next(0), Next::Send(_)));
        assert_eq!(pacer.drop_frames_before(3), 1, "only frame 2 had not started");
        assert_eq!(pacer.video.len(), 2, "frame 1's remaining packets stay queued");
    }

    #[test]
    fn a_waiting_keyframe_is_kept_whole() {
        // A keyframe that is cut short leaves every frame after it undecodable, so the
        // stale-frame rule must stop at the keyframe.
        let mut pacer = Pacer::new(10_000_000, 0);
        pacer.push_video(keyframe_packet(1, 100));
        pacer.push_video(keyframe_packet(1, 100));
        pacer.push_video(packet(2, 100));
        assert_eq!(pacer.newest_queued_keyframe(), Some(1));
        assert_eq!(pacer.drop_frames_before(1), 0, "nothing is older than the waiting keyframe");
        assert_eq!(pacer.video.len(), 3);
    }

    #[test]
    fn the_newest_waiting_keyframe_is_reported() {
        let mut pacer = Pacer::new(10_000_000, 0);
        assert_eq!(pacer.newest_queued_keyframe(), None);
        pacer.push_video(keyframe_packet(4, 100));
        pacer.push_video(packet(5, 100));
        pacer.push_video(keyframe_packet(6, 100));
        assert_eq!(pacer.newest_queued_keyframe(), Some(6));
    }

    #[test]
    fn queued_time_tracks_the_queue() {
        let mut pacer = Pacer::new(8_000_000, 0);
        assert_eq!(pacer.queued_video_us(), 0);
        pacer.push_video(packet(0, 1_000 - WIRE_OVERHEAD));
        // 1000 bytes at 1 MB/s is 1000 microseconds.
        assert_eq!(pacer.queued_video_us(), 1_000);
    }

    #[test]
    fn rate_changes_apply_going_forward() {
        let mut pacer = Pacer::new(1_000_000, 0);
        pacer.set_rate(16_000_000, 0);
        assert_eq!(pacer.rate_bps(), 16_000_000);
        pacer.set_rate(1, 0);
        assert_eq!(pacer.rate_bps(), MIN_RATE_BPS, "rates never fall below the floor");
    }
}
