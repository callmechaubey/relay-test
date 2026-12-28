// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

//! Time source shared with the Android side.
//!
//! Video presentation timestamps come from MediaCodec surfaces, which use
//! `CLOCK_MONOTONIC` (the clock behind `System.nanoTime()`). Using the same clock
//! here lets the controller compare a frame's capture time with its arrival time
//! once the clock offset between the phones is known.

/// Microseconds on `CLOCK_MONOTONIC`.
pub fn monotonic_us() -> u64 {
    let mut ts = libc::timespec { tv_sec: 0, tv_nsec: 0 };
    // SAFETY: `ts` is a valid, writable timespec; CLOCK_MONOTONIC always exists on Linux/Android.
    let rc = unsafe { libc::clock_gettime(libc::CLOCK_MONOTONIC, &mut ts) };
    debug_assert_eq!(rc, 0);
    ts.tv_sec as u64 * 1_000_000 + ts.tv_nsec as u64 / 1_000
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn is_monotonic() {
        let a = monotonic_us();
        let b = monotonic_us();
        assert!(b >= a);
    }
}
