// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

//! Session handshake: `Noise_IK_25519_ChaChaPoly_BLAKE2s`.
//!
//! The controller (initiator) already knows the controlled phone's static key from
//! pairing, so IK completes in one round trip and gives mutual authentication plus
//! forward secrecy from fresh ephemeral keys. The controlled phone (responder)
//! learns the initiator's static key from the first message and must check it
//! against its trust list *before* replying.

use crate::PROTOCOL_VERSION;
use crate::error::{Error, Result};
use curve25519_dalek::montgomery::MontgomeryPoint;
use snow::{Builder, HandshakeState, StatelessTransportState};
use zeroize::Zeroizing;

const SESSION_PARAMS: &str = "Noise_IK_25519_ChaChaPoly_BLAKE2s";
pub const KEY_LEN: usize = 32;
pub const TAG_LEN: usize = 16;
/// Upper bound on handshake payloads, keeping handshake datagrams well under the MTU.
pub const MAX_HANDSHAKE_PAYLOAD: usize = 512;

pub type PublicKey = [u8; KEY_LEN];

/// A long-term X25519 identity. The private half is wiped from memory on drop.
pub struct StaticKeypair {
    private: Zeroizing<[u8; KEY_LEN]>,
    public: PublicKey,
}

impl StaticKeypair {
    pub fn generate() -> Self {
        let mut private = Zeroizing::new([0u8; KEY_LEN]);
        rand_core::RngCore::fill_bytes(&mut rand_core::OsRng, private.as_mut());
        Self::from_private(&private)
    }

    /// Rebuilds a keypair from a stored private key (the public half is derived).
    pub fn from_private(private: &[u8; KEY_LEN]) -> Self {
        let public = MontgomeryPoint::mul_base_clamped(*private).to_bytes();
        Self { private: Zeroizing::new(*private), public }
    }

    pub fn public(&self) -> &PublicKey {
        &self.public
    }

    /// The private key, for the app to encrypt with the Keystore and store.
    pub fn private_bytes(&self) -> Zeroizing<[u8; KEY_LEN]> {
        self.private.clone()
    }
}

fn prologue() -> Vec<u8> {
    let mut p = b"teleset session".to_vec();
    p.extend_from_slice(&PROTOCOL_VERSION.to_be_bytes());
    p
}

/// Established session keys. `seal`/`open` take `&self` and an explicit nonce, so
/// several threads can encrypt concurrently without locking.
pub struct TransportKeys {
    state: StatelessTransportState,
}

impl TransportKeys {
    /// Encrypts `plaintext` into `out`, returning the ciphertext length (plaintext + tag).
    pub fn seal(&self, nonce: u64, plaintext: &[u8], out: &mut [u8]) -> Result<usize> {
        Ok(self.state.write_message(nonce, plaintext, out)?)
    }

    /// Authenticates and decrypts `ciphertext` into `out`, returning the plaintext length.
    pub fn open(&self, nonce: u64, ciphertext: &[u8], out: &mut [u8]) -> Result<usize> {
        Ok(self.state.read_message(nonce, ciphertext, out)?)
    }
}

pub struct InitiatorHandshake {
    state: HandshakeState,
}

impl InitiatorHandshake {
    /// Starts a handshake towards `remote`. Returns the state and the first message.
    pub fn start(local: &StaticKeypair, remote: &PublicKey, payload: &[u8]) -> Result<(Self, Vec<u8>)> {
        if payload.len() > MAX_HANDSHAKE_PAYLOAD {
            return Err(Error::Malformed("handshake payload too large"));
        }
        let prologue = prologue();
        let mut state = Builder::new(SESSION_PARAMS.parse()?)
            .local_private_key(local.private.as_ref())?
            .remote_public_key(remote)?
            .prologue(&prologue)?
            .build_initiator()?;
        let mut msg = vec![0u8; 96 + payload.len() + 2 * TAG_LEN];
        let n = state.write_message(payload, &mut msg)?;
        msg.truncate(n);
        Ok((Self { state }, msg))
    }

    /// Processes the responder's reply. Returns the session keys and its payload.
    pub fn finish(mut self, msg: &[u8]) -> Result<(TransportKeys, Vec<u8>)> {
        let mut payload = vec![0u8; msg.len()];
        let n = self.state.read_message(msg, &mut payload)?;
        payload.truncate(n);
        let state = self.state.into_stateless_transport_mode()?;
        Ok((TransportKeys { state }, payload))
    }
}

pub struct ResponderHandshake {
    state: HandshakeState,
    remote: PublicKey,
}

impl ResponderHandshake {
    /// Reads the initiator's first message. The caller must check [`remote`](Self::remote)
    /// against its trust list before calling [`reply`](Self::reply).
    pub fn read(local: &StaticKeypair, msg: &[u8]) -> Result<(Self, Vec<u8>)> {
        let prologue = prologue();
        let mut state = Builder::new(SESSION_PARAMS.parse()?)
            .local_private_key(local.private.as_ref())?
            .prologue(&prologue)?
            .build_responder()?;
        let mut payload = vec![0u8; msg.len()];
        let n = state.read_message(msg, &mut payload)?;
        payload.truncate(n);
        let remote: PublicKey = state.get_remote_static().and_then(|k| k.try_into().ok()).ok_or(Error::Crypto)?;
        Ok((Self { state, remote }, payload))
    }

    pub fn remote(&self) -> &PublicKey {
        &self.remote
    }

    pub fn reply(mut self, payload: &[u8]) -> Result<(TransportKeys, Vec<u8>)> {
        if payload.len() > MAX_HANDSHAKE_PAYLOAD {
            return Err(Error::Malformed("handshake payload too large"));
        }
        let mut msg = vec![0u8; 64 + payload.len() + 2 * TAG_LEN];
        let n = self.state.write_message(payload, &mut msg)?;
        msg.truncate(n);
        let state = self.state.into_stateless_transport_mode()?;
        Ok((TransportKeys { state }, msg))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn handshake(
        controller: &StaticKeypair,
        controlled: &StaticKeypair,
        expected_remote: &PublicKey,
    ) -> Result<(TransportKeys, TransportKeys)> {
        let (init, m1) = InitiatorHandshake::start(controller, expected_remote, b"hello")?;
        let (resp, p1) = ResponderHandshake::read(controlled, &m1)?;
        assert_eq!(p1, b"hello");
        assert_eq!(resp.remote(), controller.public());
        let (resp_keys, m2) = resp.reply(b"welcome")?;
        let (init_keys, p2) = init.finish(&m2)?;
        assert_eq!(p2, b"welcome");
        Ok((init_keys, resp_keys))
    }

    #[test]
    fn derived_public_key_matches_snow() {
        let kp = Builder::new(SESSION_PARAMS.parse().unwrap()).generate_keypair().unwrap();
        let ours = StaticKeypair::from_private(kp.private.as_slice().try_into().unwrap());
        assert_eq!(ours.public().as_slice(), kp.public.as_slice());
    }

    #[test]
    fn full_handshake_and_transport() {
        let a = StaticKeypair::generate();
        let b = StaticKeypair::generate();
        let (ka, kb) = handshake(&a, &b, b.public()).unwrap();

        let mut ct = [0u8; 64];
        let mut pt = [0u8; 64];
        // Both directions, out-of-order nonces.
        for nonce in [3u64, 0, 7, 1] {
            let n = ka.seal(nonce, b"touch", &mut ct).unwrap();
            let m = kb.open(nonce, &ct[..n], &mut pt).unwrap();
            assert_eq!(&pt[..m], b"touch");
            let n = kb.seal(nonce, b"frame", &mut ct).unwrap();
            let m = ka.open(nonce, &ct[..n], &mut pt).unwrap();
            assert_eq!(&pt[..m], b"frame");
        }
    }

    #[test]
    fn tampering_and_wrong_nonce_fail() {
        let a = StaticKeypair::generate();
        let b = StaticKeypair::generate();
        let (ka, kb) = handshake(&a, &b, b.public()).unwrap();
        let mut ct = [0u8; 64];
        let mut pt = [0u8; 64];
        let n = ka.seal(5, b"secret", &mut ct).unwrap();
        assert!(kb.open(6, &ct[..n], &mut pt).is_err(), "wrong nonce accepted");
        ct[2] ^= 1;
        assert!(kb.open(5, &ct[..n], &mut pt).is_err(), "tampered ciphertext accepted");
    }

    #[test]
    fn wrong_responder_key_fails() {
        let a = StaticKeypair::generate();
        let b = StaticKeypair::generate();
        let impostor = StaticKeypair::generate();
        // The controller thinks it's talking to `b`, but `impostor` answers.
        let (_, m1) = InitiatorHandshake::start(&a, b.public(), b"hi").unwrap();
        assert!(ResponderHandshake::read(&impostor, &m1).is_err());
    }

    #[test]
    fn replayed_first_message_yields_unusable_session() {
        let a = StaticKeypair::generate();
        let b = StaticKeypair::generate();
        let (_, m1) = InitiatorHandshake::start(&a, b.public(), b"hi").unwrap();
        // An eavesdropper replays m1: the responder accepts it, but the attacker
        // can't finish the handshake, so nothing it sends will ever authenticate.
        let (resp, _) = ResponderHandshake::read(&b, &m1).unwrap();
        let (resp_keys, _) = resp.reply(b"").unwrap();
        let mut pt = [0u8; 64];
        assert!(resp_keys.open(0, &[0u8; 32], &mut pt).is_err());
    }
}
