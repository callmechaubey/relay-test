// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

//! teleset-core: the security- and latency-critical core of Teleset.
//!
//! Everything that parses bytes from the network lives here, in memory-safe Rust:
//! pairing (SPAKE2), session encryption (Noise IK), the UDP transport, forward
//! error correction and bitrate control. The Android app talks to it over JNI.

pub mod bwe;
pub mod clock;
pub mod error;
pub mod noise;
mod pacer;
pub mod pairing;
pub mod reliable;
pub mod replay;
pub mod session;
pub mod video;
pub mod wire;

mod jni_bridge;

/// Wire protocol version. Bumped on any incompatible change; it is bound into
/// both the pairing transcript and the Noise prologue so mismatched builds fail
/// cleanly instead of misinterpreting each other.
pub const PROTOCOL_VERSION: u16 = 2;

/// Human-readable build identifier shown in the app's About screen.
pub fn version_string() -> String {
    format!("teleset-core {} (protocol v{})", env!("CARGO_PKG_VERSION"), PROTOCOL_VERSION)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn version_string_mentions_protocol() {
        assert!(version_string().contains("protocol v2"));
    }
}
