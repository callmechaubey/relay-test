// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

//! Sliding-window replay protection, in the style of WireGuard (RFC 6479).
//!
//! UDP may drop and reorder packets, so the receiver can't insist on strictly
//! increasing nonces. Instead it accepts any nonce newer than the newest seen, or
//! one within the last `WINDOW` that hasn't been seen yet.

const WINDOW: u64 = 2048;
const WORDS: usize = (WINDOW / 64) as usize;

pub struct ReplayWindow {
    highest: u64,
    bitmap: [u64; WORDS],
    empty: bool,
}

impl Default for ReplayWindow {
    fn default() -> Self {
        Self::new()
    }
}

impl ReplayWindow {
    pub fn new() -> Self {
        Self { highest: 0, bitmap: [0; WORDS], empty: true }
    }

    /// Whether `nonce` is acceptable. Does not record it: call [`commit`](Self::commit)
    /// only after the packet authenticated, or forged packets could poison the window.
    pub fn check(&self, nonce: u64) -> bool {
        if self.empty || nonce > self.highest {
            return true;
        }
        if self.highest - nonce >= WINDOW {
            return false;
        }
        !self.bit(nonce)
    }

    pub fn commit(&mut self, nonce: u64) {
        if self.empty {
            self.empty = false;
            self.highest = nonce;
        } else if nonce > self.highest {
            let advance = nonce - self.highest;
            if advance >= WINDOW {
                self.bitmap = [0; WORDS];
            } else {
                for n in self.highest + 1..nonce {
                    self.clear(n);
                }
            }
            self.highest = nonce;
        }
        self.set(nonce);
    }

    fn slot(nonce: u64) -> (usize, u64) {
        let idx = nonce % WINDOW;
        ((idx / 64) as usize, 1u64 << (idx % 64))
    }

    fn bit(&self, nonce: u64) -> bool {
        let (w, m) = Self::slot(nonce);
        self.bitmap[w] & m != 0
    }

    fn set(&mut self, nonce: u64) {
        let (w, m) = Self::slot(nonce);
        self.bitmap[w] |= m;
    }

    fn clear(&mut self, nonce: u64) {
        let (w, m) = Self::slot(nonce);
        self.bitmap[w] &= !m;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn accept(w: &mut ReplayWindow, n: u64) -> bool {
        if w.check(n) {
            w.commit(n);
            true
        } else {
            false
        }
    }

    #[test]
    fn in_order_and_duplicates() {
        let mut w = ReplayWindow::new();
        for n in 0..5000 {
            assert!(accept(&mut w, n));
            assert!(!accept(&mut w, n), "duplicate {n} accepted");
        }
    }

    #[test]
    fn reordering_within_window() {
        let mut w = ReplayWindow::new();
        assert!(accept(&mut w, 100));
        assert!(accept(&mut w, 98));
        assert!(accept(&mut w, 99));
        assert!(!accept(&mut w, 98));
        assert!(accept(&mut w, 101));
    }

    #[test]
    fn too_old_is_rejected() {
        let mut w = ReplayWindow::new();
        assert!(accept(&mut w, 10_000));
        assert!(!accept(&mut w, 10_000 - WINDOW));
        assert!(accept(&mut w, 10_000 - WINDOW + 1));
    }

    #[test]
    fn big_jump_clears_old_bits() {
        let mut w = ReplayWindow::new();
        assert!(accept(&mut w, 5));
        assert!(accept(&mut w, 5 + 3 * WINDOW));
        // Same slot as 5, but a different nonce in the new window: must be accepted.
        assert!(accept(&mut w, 5 + 2 * WINDOW + 1));
        assert!(accept(&mut w, 5 + 3 * WINDOW - 1));
    }

    #[test]
    fn check_does_not_record() {
        let mut w = ReplayWindow::new();
        assert!(w.check(7));
        assert!(w.check(7));
        w.commit(7);
        assert!(!w.check(7));
    }
}
