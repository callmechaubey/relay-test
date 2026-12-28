// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

//! Reliable and latest-wins messages over lossy UDP (touches and control messages).
//!
//! * **Reliable** messages (finger down/up, key presses, configuration) carry a
//!   sequence number, are retransmitted until cumulatively acknowledged, and are
//!   delivered strictly in order.
//! * **Latest-wins** messages (finger moves) are never retransmitted: each one carries
//!   the full pointer state, so the next move heals a lost one. Each move names the
//!   reliable message it followed (`after_seq`) and is only applied if that exact
//!   message is the latest one delivered. A move therefore can't be injected before
//!   its finger-down arrived, or after the finger-up.
//!
//! ```text
//! reliable:    u8 1 | u32 seq | body
//! latest-wins: u8 2 | u32 after_seq | u32 counter | body
//! ack:         u8 3 | u32 cumulative_seq
//! ```

use std::collections::{BTreeMap, VecDeque};

pub const KIND_RELIABLE: u8 = 1;
pub const KIND_LATEST: u8 = 2;
pub const KIND_ACK: u8 = 3;

/// Unacknowledged messages allowed in flight before `reliable()` refuses more.
pub const MAX_IN_FLIGHT: usize = 256;
const MIN_RTO_US: u64 = 15_000;
const MAX_RTO_US: u64 = 250_000;

pub fn is_reliable_kind(kind: u8) -> bool {
    matches!(kind, KIND_RELIABLE | KIND_LATEST | KIND_ACK)
}

struct Pending {
    seq: u32,
    wire: Vec<u8>,
    last_sent_us: u64,
}

pub struct ReliableSender {
    next_seq: u32,
    move_counter: u32,
    in_flight: VecDeque<Pending>,
    rto_us: u64,
}

impl Default for ReliableSender {
    fn default() -> Self {
        Self::new()
    }
}

impl ReliableSender {
    pub fn new() -> Self {
        Self { next_seq: 1, move_counter: 0, in_flight: VecDeque::new(), rto_us: 40_000 }
    }

    /// Updates the retransmit timeout from the smoothed round-trip time.
    pub fn set_rtt(&mut self, srtt_us: u64) {
        self.rto_us = (srtt_us * 2 + 5_000).clamp(MIN_RTO_US, MAX_RTO_US);
    }

    /// Wraps a message that must arrive. Returns the bytes to send now, or `None`
    /// if too much is already unacknowledged (the peer is likely gone).
    pub fn reliable(&mut self, body: &[u8], now_us: u64) -> Option<Vec<u8>> {
        if self.in_flight.len() >= MAX_IN_FLIGHT {
            return None;
        }
        let seq = self.next_seq;
        self.next_seq = self.next_seq.wrapping_add(1);
        let mut wire = Vec::with_capacity(5 + body.len());
        wire.push(KIND_RELIABLE);
        wire.extend_from_slice(&seq.to_be_bytes());
        wire.extend_from_slice(body);
        self.in_flight.push_back(Pending { seq, wire: wire.clone(), last_sent_us: now_us });
        Some(wire)
    }

    /// Wraps a latest-wins message.
    pub fn latest(&mut self, body: &[u8]) -> Vec<u8> {
        self.move_counter = self.move_counter.wrapping_add(1);
        let after = self.next_seq.wrapping_sub(1);
        let mut wire = Vec::with_capacity(9 + body.len());
        wire.push(KIND_LATEST);
        wire.extend_from_slice(&after.to_be_bytes());
        wire.extend_from_slice(&self.move_counter.to_be_bytes());
        wire.extend_from_slice(body);
        wire
    }

    /// Processes an ack message.
    pub fn on_ack(&mut self, msg: &[u8]) {
        if msg.len() != 5 || msg[0] != KIND_ACK {
            return;
        }
        let acked = u32::from_be_bytes(msg[1..5].try_into().unwrap());
        while self.in_flight.front().is_some_and(|p| p.seq <= acked) {
            self.in_flight.pop_front();
        }
    }

    /// Messages whose retransmit timer expired; call every few milliseconds.
    pub fn due(&mut self, now_us: u64, out: &mut Vec<Vec<u8>>) {
        for p in self.in_flight.iter_mut() {
            if now_us.saturating_sub(p.last_sent_us) >= self.rto_us {
                p.last_sent_us = now_us;
                out.push(p.wire.clone());
            }
        }
    }

    pub fn in_flight(&self) -> usize {
        self.in_flight.len()
    }
}

pub struct ReliableReceiver {
    delivered: u32,
    early: BTreeMap<u32, Vec<u8>>,
    last_move: u32,
}

impl Default for ReliableReceiver {
    fn default() -> Self {
        Self::new()
    }
}

impl ReliableReceiver {
    pub fn new() -> Self {
        Self { delivered: 0, early: BTreeMap::new(), last_move: 0 }
    }

    /// Processes one message. Deliverable bodies are appended to `out` in order.
    /// Returns an ack to send back for reliable messages (including duplicates, so
    /// a lost ack gets repaired).
    pub fn receive(&mut self, msg: &[u8], out: &mut Vec<Vec<u8>>) -> Option<[u8; 5]> {
        match msg.first() {
            Some(&KIND_RELIABLE) if msg.len() >= 5 => {
                let seq = u32::from_be_bytes(msg[1..5].try_into().unwrap());
                if seq > self.delivered && seq - self.delivered <= MAX_IN_FLIGHT as u32 {
                    self.early.entry(seq).or_insert_with(|| msg[5..].to_vec());
                    while let Some(body) = self.early.remove(&(self.delivered + 1)) {
                        self.delivered += 1;
                        out.push(body);
                    }
                }
                let mut ack = [KIND_ACK, 0, 0, 0, 0];
                ack[1..5].copy_from_slice(&self.delivered.to_be_bytes());
                Some(ack)
            }
            Some(&KIND_LATEST) if msg.len() >= 9 => {
                let after = u32::from_be_bytes(msg[1..5].try_into().unwrap());
                let counter = u32::from_be_bytes(msg[5..9].try_into().unwrap());
                if after == self.delivered && counter > self.last_move {
                    self.last_move = counter;
                    out.push(msg[9..].to_vec());
                }
                None
            }
            _ => None,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn in_order_delivery_and_ack() {
        let mut tx = ReliableSender::new();
        let mut rx = ReliableReceiver::new();
        let mut out = Vec::new();
        let a = tx.reliable(b"down", 0).unwrap();
        let b = tx.reliable(b"up", 0).unwrap();
        // b arrives first: held back until a arrives.
        let ack_b = rx.receive(&b, &mut out).unwrap();
        assert!(out.is_empty());
        tx.on_ack(&ack_b);
        assert_eq!(tx.in_flight(), 2, "cumulative ack of 0 acknowledges nothing");
        let ack_a = rx.receive(&a, &mut out).unwrap();
        assert_eq!(out, vec![b"down".to_vec(), b"up".to_vec()]);
        tx.on_ack(&ack_a);
        assert_eq!(tx.in_flight(), 0);
    }

    #[test]
    fn retransmits_until_acked_and_ignores_duplicates() {
        let mut tx = ReliableSender::new();
        tx.set_rtt(10_000); // RTO = 25 ms
        let mut rx = ReliableReceiver::new();
        let _lost = tx.reliable(b"key", 0).unwrap();
        let mut resend = Vec::new();
        tx.due(20_000, &mut resend);
        assert!(resend.is_empty());
        tx.due(25_000, &mut resend);
        assert_eq!(resend.len(), 1);

        let mut out = Vec::new();
        rx.receive(&resend[0], &mut out);
        let ack = rx.receive(&resend[0], &mut out).unwrap(); // duplicate
        assert_eq!(out, vec![b"key".to_vec()], "delivered exactly once");
        tx.on_ack(&ack);
        resend.clear();
        tx.due(1_000_000, &mut resend);
        assert!(resend.is_empty());
    }

    #[test]
    fn moves_never_overtake_their_finger_down() {
        let mut tx = ReliableSender::new();
        let mut rx = ReliableReceiver::new();
        let mut out = Vec::new();

        let down = tx.reliable(b"down", 0).unwrap();
        let m1 = tx.latest(b"move1");
        let m2 = tx.latest(b"move2");
        // The finger-down is delayed; moves arrive first and must be dropped.
        rx.receive(&m1, &mut out);
        assert!(out.is_empty());
        rx.receive(&down, &mut out);
        rx.receive(&m2, &mut out);
        assert_eq!(out, vec![b"down".to_vec(), b"move2".to_vec()]);

        // An older move arriving late is ignored.
        out.clear();
        rx.receive(&m1, &mut out);
        assert!(out.is_empty());

        // After the finger-up, stale moves are ignored.
        let m3 = tx.latest(b"move3");
        let up = tx.reliable(b"up", 0).unwrap();
        rx.receive(&up, &mut out);
        rx.receive(&m3, &mut out);
        assert_eq!(out, vec![b"up".to_vec()]);
    }

    #[test]
    fn backpressure_when_peer_is_silent() {
        let mut tx = ReliableSender::new();
        for _ in 0..MAX_IN_FLIGHT {
            assert!(tx.reliable(b"x", 0).is_some());
        }
        assert!(tx.reliable(b"x", 0).is_none());
    }

    #[test]
    fn malformed_input_is_ignored() {
        let mut rx = ReliableReceiver::new();
        let mut out = Vec::new();
        for msg in [&[][..], &[1, 0], &[2, 0, 0, 0], &[9, 9, 9, 9, 9, 9]] {
            assert!(rx.receive(msg, &mut out).is_none());
        }
        // A far-future sequence number is acked but not buffered.
        let mut far = vec![KIND_RELIABLE];
        far.extend_from_slice(&100_000u32.to_be_bytes());
        rx.receive(&far, &mut out);
        assert!(out.is_empty() && rx.early.is_empty());
    }
}
