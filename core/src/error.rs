// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

use thiserror::Error;

#[derive(Debug, Error)]
pub enum Error {
    #[error("malformed message: {0}")]
    Malformed(&'static str),
    #[error("protocol version mismatch (peer speaks v{0})")]
    Version(u16),
    #[error("cryptographic failure")]
    Crypto,
    #[error("wrong pairing code")]
    WrongCode,
    #[error("pairing is locked for {0} ms after too many wrong codes")]
    Locked(u64),
    #[error("pairing was declined on the other phone")]
    Declined,
    #[error("peer is not trusted")]
    Untrusted,
    #[error("timed out")]
    Timeout,
    #[error("session closed")]
    Closed,
    #[error("i/o: {0}")]
    Io(#[from] std::io::Error),
}

impl From<snow::Error> for Error {
    fn from(_: snow::Error) -> Self {
        // Never surface which Noise step failed: it only helps an attacker.
        Error::Crypto
    }
}

pub type Result<T> = std::result::Result<T, Error>;
