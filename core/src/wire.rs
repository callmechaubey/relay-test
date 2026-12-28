// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

//! Datagram layout of the session protocol.
//!
//! ```text
//! handshake init  (controller -> controlled): u8 kind=1 | u8[3] 0 | u32 sender_index | noise msg 1
//! handshake reply (controlled -> controller): u8 kind=2 | u8[3] 0 | u32 sender_index | u32 receiver_index | noise msg 2
//! data            (both ways):                u8 kind=3 | u8[3] 0 | u32 receiver_index | u64 nonce | AEAD(channel byte + body)
//! ```
//!
//! The index lets a receiver find the session a packet belongs to without trying
//! keys (as in WireGuard); the nonce is authenticated because the AEAD fails with any
//! other nonce. The channel byte sits inside the ciphertext, so an observer can't
//! tell video from touches.

use crate::noise::TAG_LEN;

/// Largest datagram we send. Fits the 1280-byte IPv6 minimum MTU (Tailscale's
/// default) after IP and UDP headers, so nothing is ever fragmented.
pub const MAX_DATAGRAM: usize = 1200;

pub const DATA_HEADER_LEN: usize = 16;
pub const HANDSHAKE_INIT_HEADER_LEN: usize = 8;
pub const HANDSHAKE_REPLY_HEADER_LEN: usize = 12;

/// Plaintext bytes available in one data packet, channel byte included.
pub const MAX_PLAINTEXT: usize = MAX_DATAGRAM - DATA_HEADER_LEN - TAG_LEN;

pub mod kind {
    pub const HANDSHAKE_INIT: u8 = 1;
    pub const HANDSHAKE_REPLY: u8 = 2;
    pub const DATA: u8 = 3;
}

pub mod channel {
    pub const VIDEO: u8 = 1;
    pub const AUDIO: u8 = 2;
    pub const INPUT: u8 = 3;
    pub const CONTROL: u8 = 4;
}

pub fn write_data_header(out: &mut [u8], receiver_index: u32, nonce: u64) {
    out[0] = kind::DATA;
    out[1..4].fill(0);
    out[4..8].copy_from_slice(&receiver_index.to_be_bytes());
    out[8..16].copy_from_slice(&nonce.to_be_bytes());
}

/// Parses a data header, returning `(receiver_index, nonce, ciphertext)`.
pub fn parse_data(datagram: &[u8]) -> Option<(u32, u64, &[u8])> {
    if datagram.len() < DATA_HEADER_LEN + TAG_LEN || datagram[0] != kind::DATA || datagram[1..4] != [0, 0, 0] {
        return None;
    }
    let index = u32::from_be_bytes(datagram[4..8].try_into().unwrap());
    let nonce = u64::from_be_bytes(datagram[8..16].try_into().unwrap());
    Some((index, nonce, &datagram[DATA_HEADER_LEN..]))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn data_header_round_trip() {
        let mut buf = [0u8; DATA_HEADER_LEN + TAG_LEN + 3];
        write_data_header(&mut buf, 0xDEADBEEF, 42);
        let (index, nonce, ct) = parse_data(&buf).unwrap();
        assert_eq!((index, nonce, ct.len()), (0xDEADBEEF, 42, TAG_LEN + 3));
    }

    #[test]
    fn rejects_short_or_foreign_packets() {
        assert!(parse_data(&[kind::DATA; 10]).is_none());
        let mut buf = [0u8; 40];
        write_data_header(&mut buf, 1, 1);
        buf[2] = 7;
        assert!(parse_data(&buf).is_none());
        buf[2] = 0;
        buf[0] = kind::HANDSHAKE_INIT;
        assert!(parse_data(&buf).is_none());
    }
}
