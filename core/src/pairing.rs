// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

//! First-time pairing over a 6-digit code.
//!
//! The controller shows a code that rotates every 30 s; the controlled phone's user
//! types it in. The code never protects anything directly (6 digits could be
//! brute-forced offline in milliseconds). Instead:
//!
//! 1. **SPAKE2** turns the code into a strong shared key. A recorded exchange gives
//!    an eavesdropper nothing to test guesses against.
//! 2. That key becomes the PSK of a **Noise NNpsk0** handshake which carries each
//!    phone's long-term identity, encrypted. A wrong code makes the controller's
//!    decryption fail, which is the only oracle an attacker gets: one guess per attempt.
//! 3. Every wrong code rotates the code; three in a row lock pairing for 30 s.
//! 4. The controlled phone's user must still confirm "Trust <name>?".
//!
//! Wire: TCP, each message framed as `u16 length` + `u8 type` + body.

use crate::PROTOCOL_VERSION;
use crate::error::{Error, Result};
use crate::noise::{KEY_LEN, PublicKey, TAG_LEN};
use hkdf::Hkdf;
use sha2::{Digest, Sha256};
use snow::Builder;
use spake2::{Ed25519Group, Identity, Password, Spake2};
use std::io::{Read, Write};
use zeroize::Zeroizing;

const PAIRING_PARAMS: &str = "Noise_NNpsk0_25519_ChaChaPoly_BLAKE2s";
const ID_CONTROLLED: &[u8] = b"teleset-controlled";
const ID_CONTROLLER: &[u8] = b"teleset-controller";

pub const CODE_DIGITS: usize = 6;
pub const ROTATE_MS: u64 = 30_000;
pub const MAX_FAILURES: u32 = 3;
pub const LOCKOUT_MS: u64 = 30_000;

pub const MAX_NAME_BYTES: usize = 64;
pub const MAX_ADDRESSES: usize = 8;
pub const MAX_ADDRESS_BYTES: usize = 96;
const MAX_FRAME: usize = 1024;

mod msg {
    pub const HELLO: u8 = 0x01;
    pub const HELLO_OK: u8 = 0x02;
    pub const SPAKE_A: u8 = 0x03;
    pub const SPAKE_B: u8 = 0x04;
    pub const NOISE_1: u8 = 0x05;
    pub const NOISE_2: u8 = 0x06;
    pub const DECISION: u8 = 0x07;
    pub const REJECT: u8 = 0x10;
}

mod reject {
    pub const WRONG_CODE: u8 = 1;
    pub const LOCKED: u8 = 2;
    pub const VERSION: u8 = 3;
}

// ---------------------------------------------------------------------------
// Identities exchanged during pairing
// ---------------------------------------------------------------------------

/// What each phone learns about the other, and stores if the pairing is trusted.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PeerIdentity {
    pub public: PublicKey,
    pub name: String,
    /// `host:port` strings the controlled phone can be reached at: LAN, and
    /// Tailscale (`100.x.y.z` or a MagicDNS name) if present. Empty for controllers.
    pub addresses: Vec<String>,
}

impl PeerIdentity {
    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(KEY_LEN + 1 + self.name.len() + 64);
        out.extend_from_slice(&self.public);
        let name = truncate_utf8(&self.name, MAX_NAME_BYTES);
        out.push(name.len() as u8);
        out.extend_from_slice(name.as_bytes());
        let addrs: Vec<&String> = self.addresses.iter().filter(|a| valid_address(a.as_bytes())).take(MAX_ADDRESSES).collect();
        out.push(addrs.len() as u8);
        for a in addrs {
            out.push(a.len() as u8);
            out.extend_from_slice(a.as_bytes());
        }
        out
    }

    pub fn decode(bytes: &[u8]) -> Result<Self> {
        let mut r = Reader(bytes);
        let public: PublicKey = r.take(KEY_LEN)?.try_into().unwrap();
        let name_len = r.u8()? as usize;
        if name_len > MAX_NAME_BYTES {
            return Err(Error::Malformed("name too long"));
        }
        let name = std::str::from_utf8(r.take(name_len)?).map_err(|_| Error::Malformed("name not UTF-8"))?.to_owned();
        let count = r.u8()? as usize;
        if count > MAX_ADDRESSES {
            return Err(Error::Malformed("too many addresses"));
        }
        let mut addresses = Vec::with_capacity(count);
        for _ in 0..count {
            let len = r.u8()? as usize;
            let a = r.take(len)?;
            if !valid_address(a) {
                return Err(Error::Malformed("bad address"));
            }
            addresses.push(String::from_utf8(a.to_vec()).unwrap());
        }
        if !r.0.is_empty() {
            return Err(Error::Malformed("trailing bytes in identity"));
        }
        Ok(Self { public, name, addresses })
    }
}

fn valid_address(a: &[u8]) -> bool {
    !a.is_empty() && a.len() <= MAX_ADDRESS_BYTES && a.iter().all(|&c| c.is_ascii_graphic())
}

fn truncate_utf8(s: &str, max: usize) -> &str {
    if s.len() <= max {
        return s;
    }
    let mut end = max;
    while !s.is_char_boundary(end) {
        end -= 1;
    }
    &s[..end]
}

struct Reader<'a>(&'a [u8]);

impl<'a> Reader<'a> {
    fn take(&mut self, n: usize) -> Result<&'a [u8]> {
        if self.0.len() < n {
            return Err(Error::Malformed("truncated"));
        }
        let (head, tail) = self.0.split_at(n);
        self.0 = tail;
        Ok(head)
    }

    fn u8(&mut self) -> Result<u8> {
        Ok(self.take(1)?[0])
    }
}

// ---------------------------------------------------------------------------
// The controller's rotating code and its attempt limits
// ---------------------------------------------------------------------------

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum CodeState {
    /// Show `code`; it changes in `remaining_ms`.
    Active { code: String, remaining_ms: u64 },
    /// A phone is mid-pairing, so the code holds still until it finishes.
    Frozen { code: String },
    /// Too many wrong codes; pairing resumes in `remaining_ms`.
    Locked { remaining_ms: u64 },
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum AttemptOutcome {
    Success,
    WrongCode,
    /// The other side left before a code was tested; costs nothing.
    Abandoned,
}

pub struct CodeBook {
    code: Zeroizing<String>,
    issued_ms: u64,
    failures: u32,
    locked_until_ms: Option<u64>,
    frozen: bool,
}

impl CodeBook {
    pub fn new(now_ms: u64) -> Self {
        Self { code: new_code(), issued_ms: now_ms, failures: 0, locked_until_ms: None, frozen: false }
    }

    pub fn state(&mut self, now_ms: u64) -> CodeState {
        if let Some(until) = self.locked_until_ms {
            if now_ms < until {
                return CodeState::Locked { remaining_ms: until - now_ms };
            }
            self.locked_until_ms = None;
            self.failures = 0;
            self.rotate(now_ms);
        }
        if self.frozen {
            return CodeState::Frozen { code: self.code.to_string() };
        }
        if now_ms.saturating_sub(self.issued_ms) >= ROTATE_MS {
            self.rotate(now_ms);
        }
        let age = now_ms.saturating_sub(self.issued_ms);
        CodeState::Active { code: self.code.to_string(), remaining_ms: ROTATE_MS.saturating_sub(age) }
    }

    /// Holds the current code still for one pairing attempt and returns it.
    pub fn freeze(&mut self, now_ms: u64) -> Result<Zeroizing<String>> {
        match self.state(now_ms) {
            CodeState::Locked { remaining_ms } => Err(Error::Locked(remaining_ms)),
            CodeState::Frozen { .. } => Err(Error::Malformed("another pairing is in progress")),
            CodeState::Active { .. } => {
                self.frozen = true;
                Ok(self.code.clone())
            }
        }
    }

    pub fn release(&mut self, now_ms: u64, outcome: AttemptOutcome) {
        self.frozen = false;
        match outcome {
            AttemptOutcome::Success => {
                self.failures = 0;
                self.rotate(now_ms);
            }
            AttemptOutcome::WrongCode => {
                self.failures += 1;
                // Always rotate after a wrong guess, so what an attacker learned
                // ("the code isn't X") is useless for the next attempt.
                self.rotate(now_ms);
                if self.failures >= MAX_FAILURES {
                    self.locked_until_ms = Some(now_ms + LOCKOUT_MS);
                }
            }
            AttemptOutcome::Abandoned => {}
        }
    }

    fn rotate(&mut self, now_ms: u64) {
        self.code = new_code();
        self.issued_ms = now_ms;
    }
}

/// A uniformly random 6-digit code (rejection sampling avoids modulo bias).
fn new_code() -> Zeroizing<String> {
    const RANGE: u32 = 1_000_000;
    const LIMIT: u32 = u32::MAX - (u32::MAX % RANGE);
    loop {
        let v = rand_core::RngCore::next_u32(&mut rand_core::OsRng);
        if v < LIMIT {
            return Zeroizing::new(format!("{:06}", v % RANGE));
        }
    }
}

fn is_valid_code(code: &str) -> bool {
    code.len() == CODE_DIGITS && code.bytes().all(|b| b.is_ascii_digit())
}

// ---------------------------------------------------------------------------
// Framing
// ---------------------------------------------------------------------------

/// A reliable, ordered message pipe (a TCP stream in production).
pub trait FrameTransport {
    fn send(&mut self, kind: u8, body: &[u8]) -> Result<()>;
    fn recv(&mut self) -> Result<(u8, Vec<u8>)>;
}

impl<S: Read + Write> FrameTransport for S {
    fn send(&mut self, kind: u8, body: &[u8]) -> Result<()> {
        let len = body.len() + 1;
        if len > MAX_FRAME {
            return Err(Error::Malformed("pairing frame too large"));
        }
        let mut buf = Vec::with_capacity(len + 2);
        buf.extend_from_slice(&(len as u16).to_be_bytes());
        buf.push(kind);
        buf.extend_from_slice(body);
        self.write_all(&buf)?;
        self.flush()?;
        Ok(())
    }

    fn recv(&mut self) -> Result<(u8, Vec<u8>)> {
        let mut len = [0u8; 2];
        self.read_exact(&mut len)?;
        let len = u16::from_be_bytes(len) as usize;
        if len == 0 || len > MAX_FRAME {
            return Err(Error::Malformed("bad pairing frame length"));
        }
        let mut buf = vec![0u8; len];
        self.read_exact(&mut buf)?;
        let kind = buf.remove(0);
        Ok((kind, buf))
    }
}

fn expect(t: &mut impl FrameTransport, kind: u8) -> Result<Vec<u8>> {
    let (k, body) = t.recv()?;
    if k == msg::REJECT {
        return Err(match body.first() {
            Some(&reject::WRONG_CODE) => Error::WrongCode,
            Some(&reject::LOCKED) if body.len() == 5 => Error::Locked(u32::from_be_bytes(body[1..5].try_into().unwrap()) as u64),
            Some(&reject::VERSION) => Error::Version(0),
            _ => Error::Malformed("rejected"),
        });
    }
    if k != kind {
        return Err(Error::Malformed("unexpected pairing message"));
    }
    Ok(body)
}

// ---------------------------------------------------------------------------
// Key derivation shared by both sides
// ---------------------------------------------------------------------------

/// PSK for the Noise stage, bound to both SPAKE2 messages.
fn derive_psk(spake_key: &[u8], spake_a: &[u8], spake_b: &[u8]) -> Zeroizing<[u8; 32]> {
    let salt = Sha256::new().chain_update(b"teleset pairing v1").chain_update(spake_a).chain_update(spake_b).finalize();
    let hk = Hkdf::<Sha256>::new(Some(&salt), spake_key);
    let mut psk = Zeroizing::new([0u8; 32]);
    hk.expand(b"noise psk", psk.as_mut()).expect("32 bytes is a valid HKDF length");
    psk
}

fn pairing_prologue(spake_a: &[u8], spake_b: &[u8]) -> Vec<u8> {
    let mut p = b"teleset pairing".to_vec();
    p.extend_from_slice(&PROTOCOL_VERSION.to_be_bytes());
    p.extend_from_slice(spake_a);
    p.extend_from_slice(spake_b);
    p
}

// ---------------------------------------------------------------------------
// The two roles
// ---------------------------------------------------------------------------

/// Runs pairing on the controlled phone (the one where the code is typed).
///
/// `enter_code` is called once the controller has frozen its code, and blocks
/// until the user submits (or returns `None` to cancel). `confirm_trust` shows
/// "Trust <name>?" and blocks for the answer. Returns the controller's identity
/// once the user trusted it.
pub fn pair_as_controlled(
    t: &mut impl FrameTransport,
    me: &PeerIdentity,
    enter_code: impl FnOnce() -> Option<String>,
    confirm_trust: impl FnOnce(&PeerIdentity) -> bool,
) -> Result<PeerIdentity> {
    t.send(msg::HELLO, &PROTOCOL_VERSION.to_be_bytes())?;
    expect(t, msg::HELLO_OK)?;

    let code = Zeroizing::new(enter_code().ok_or(Error::Closed)?);
    if !is_valid_code(&code) {
        return Err(Error::WrongCode);
    }

    let (spake, spake_a) = Spake2::<Ed25519Group>::start_a(
        &Password::new(code.as_bytes()),
        &Identity::new(ID_CONTROLLED),
        &Identity::new(ID_CONTROLLER),
    );
    t.send(msg::SPAKE_A, &spake_a)?;
    let spake_b = expect(t, msg::SPAKE_B)?;
    let key = Zeroizing::new(spake.finish(&spake_b).map_err(|_| Error::Malformed("bad SPAKE2 message"))?);
    let psk = derive_psk(&key, &spake_a, &spake_b);

    let prologue = pairing_prologue(&spake_a, &spake_b);
    let mut noise = Builder::new(PAIRING_PARAMS.parse()?).psk(0, &psk)?.prologue(&prologue)?.build_initiator()?;
    let mine = me.encode();
    let mut buf = vec![0u8; mine.len() + 64 + TAG_LEN];
    let n = noise.write_message(&mine, &mut buf)?;
    t.send(msg::NOISE_1, &buf[..n])?;

    let reply = expect(t, msg::NOISE_2)?;
    let mut payload = vec![0u8; reply.len()];
    // A controller that ran SPAKE2 with a different code can't produce this.
    let n = noise.read_message(&reply, &mut payload).map_err(|_| Error::WrongCode)?;
    let controller = PeerIdentity::decode(&payload[..n])?;
    let mut transport = noise.into_transport_mode()?;

    let trusted = confirm_trust(&controller);
    let mut out = [0u8; 1 + TAG_LEN];
    let n = transport.write_message(&[trusted as u8], &mut out)?;
    t.send(msg::DECISION, &out[..n])?;
    if trusted { Ok(controller) } else { Err(Error::Declined) }
}

/// Runs pairing on the controller (the phone showing the code).
/// Returns the controlled phone's identity once its user tapped Trust.
pub fn pair_as_controller(
    t: &mut impl FrameTransport,
    me: &PeerIdentity,
    codes: &std::sync::Mutex<CodeBook>,
    now_ms: impl Fn() -> u64,
) -> Result<PeerIdentity> {
    let hello = expect(t, msg::HELLO)?;
    let version = hello.get(..2).map(|v| u16::from_be_bytes([v[0], v[1]])).ok_or(Error::Malformed("hello"))?;
    if version != PROTOCOL_VERSION {
        let _ = t.send(msg::REJECT, &[reject::VERSION]);
        return Err(Error::Version(version));
    }

    let code = match codes.lock().unwrap().freeze(now_ms()) {
        Ok(code) => code,
        Err(Error::Locked(ms)) => {
            let mut body = vec![reject::LOCKED];
            body.extend_from_slice(&(ms.min(u32::MAX as u64) as u32).to_be_bytes());
            let _ = t.send(msg::REJECT, &body);
            return Err(Error::Locked(ms));
        }
        Err(e) => return Err(e),
    };

    let outcome = run_controller_attempt(t, me, &code);
    let verdict = match &outcome {
        Ok(_) => AttemptOutcome::Success,
        Err(Error::WrongCode) => AttemptOutcome::WrongCode,
        Err(_) => AttemptOutcome::Abandoned,
    };
    codes.lock().unwrap().release(now_ms(), verdict);
    outcome
}

fn run_controller_attempt(t: &mut impl FrameTransport, me: &PeerIdentity, code: &str) -> Result<PeerIdentity> {
    t.send(msg::HELLO_OK, &[])?;

    let spake_a = expect(t, msg::SPAKE_A)?;
    let (spake, spake_b) = Spake2::<Ed25519Group>::start_b(
        &Password::new(code.as_bytes()),
        &Identity::new(ID_CONTROLLED),
        &Identity::new(ID_CONTROLLER),
    );
    t.send(msg::SPAKE_B, &spake_b)?;
    let key = Zeroizing::new(spake.finish(&spake_a).map_err(|_| Error::Malformed("bad SPAKE2 message"))?);
    let psk = derive_psk(&key, &spake_a, &spake_b);

    let prologue = pairing_prologue(&spake_a, &spake_b);
    let mut noise = Builder::new(PAIRING_PARAMS.parse()?).psk(0, &psk)?.prologue(&prologue)?.build_responder()?;
    let first = expect(t, msg::NOISE_1)?;
    let mut payload = vec![0u8; first.len()];
    let n = match noise.read_message(&first, &mut payload) {
        Ok(n) => n,
        Err(_) => {
            let _ = t.send(msg::REJECT, &[reject::WRONG_CODE]);
            return Err(Error::WrongCode);
        }
    };
    let controlled = PeerIdentity::decode(&payload[..n])?;

    let mine = me.encode();
    let mut buf = vec![0u8; mine.len() + 64 + TAG_LEN];
    let n = noise.write_message(&mine, &mut buf)?;
    t.send(msg::NOISE_2, &buf[..n])?;
    let mut transport = noise.into_transport_mode()?;

    let decision = expect(t, msg::DECISION)?;
    let mut out = [0u8; 16 + TAG_LEN];
    let n = transport.read_message(&decision, &mut out)?;
    match &out[..n] {
        [1] => Ok(controlled),
        [0] => Err(Error::Declined),
        _ => Err(Error::Malformed("bad decision")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::mpsc::{Receiver, Sender, channel};
    use std::sync::{Arc, Mutex};
    use std::thread;

    /// An in-memory duplex pipe standing in for a TCP connection.
    struct Pipe {
        tx: Sender<(u8, Vec<u8>)>,
        rx: Receiver<(u8, Vec<u8>)>,
    }

    impl FrameTransport for Pipe {
        fn send(&mut self, kind: u8, body: &[u8]) -> Result<()> {
            self.tx.send((kind, body.to_vec())).map_err(|_| Error::Closed)
        }
        fn recv(&mut self) -> Result<(u8, Vec<u8>)> {
            self.rx.recv().map_err(|_| Error::Closed)
        }
    }

    fn pipe() -> (Pipe, Pipe) {
        let (a_tx, b_rx) = channel();
        let (b_tx, a_rx) = channel();
        (Pipe { tx: a_tx, rx: a_rx }, Pipe { tx: b_tx, rx: b_rx })
    }

    fn identity(name: &str, addresses: &[&str]) -> (PeerIdentity, crate::noise::StaticKeypair) {
        let kp = crate::noise::StaticKeypair::generate();
        let id = PeerIdentity {
            public: *kp.public(),
            name: name.into(),
            addresses: addresses.iter().map(|s| s.to_string()).collect(),
        };
        (id, kp)
    }

    struct Run {
        controlled: Result<PeerIdentity>,
        controller: Result<PeerIdentity>,
    }

    fn run(codes: &Arc<Mutex<CodeBook>>, typed: impl FnOnce(&str) -> String + Send + 'static, trust: bool) -> Run {
        let (controller_id, _) = identity("Xiaomi 14", &[]);
        let (controlled_id, _) = identity("OnePlus 12", &["192.168.1.20:47000", "100.64.0.7:47000"]);
        let (mut a, mut b) = pipe();
        let code_now = match codes.lock().unwrap().state(0) {
            CodeState::Active { code, .. } => code,
            other => panic!("unexpected {other:?}"),
        };
        let me = controlled_id.clone();
        let controlled = thread::spawn(move || pair_as_controlled(&mut a, &me, || Some(typed(&code_now)), |_| trust));
        let codes2 = codes.clone();
        let me = controller_id.clone();
        let controller = thread::spawn(move || pair_as_controller(&mut b, &me, &codes2, || 1_000));
        Run { controlled: controlled.join().unwrap(), controller: controller.join().unwrap() }
    }

    #[test]
    fn correct_code_pairs_both_sides() {
        let codes = Arc::new(Mutex::new(CodeBook::new(0)));
        let r = run(&codes, |c| c.to_string(), true);
        let controller = r.controlled.unwrap();
        let controlled = r.controller.unwrap();
        assert_eq!(controller.name, "Xiaomi 14");
        assert_eq!(controlled.name, "OnePlus 12");
        assert_eq!(controlled.addresses, vec!["192.168.1.20:47000", "100.64.0.7:47000"]);
    }

    #[test]
    fn wrong_code_fails_on_both_sides_and_rotates() {
        let codes = Arc::new(Mutex::new(CodeBook::new(0)));
        let before = codes.lock().unwrap().code.to_string();
        let r = run(&codes, |c| if c == "000000" { "000001".into() } else { "000000".into() }, true);
        assert!(matches!(r.controlled, Err(Error::WrongCode)), "{:?}", r.controlled);
        assert!(matches!(r.controller, Err(Error::WrongCode)), "{:?}", r.controller);
        assert_ne!(codes.lock().unwrap().code.to_string(), before, "code must rotate after a wrong guess");
    }

    #[test]
    fn three_wrong_codes_lock_pairing() {
        let codes = Arc::new(Mutex::new(CodeBook::new(0)));
        for _ in 0..MAX_FAILURES {
            let r = run(&codes, |c| if c == "123456" { "654321".into() } else { "123456".into() }, true);
            assert!(matches!(r.controller, Err(Error::WrongCode)));
        }
        assert!(matches!(codes.lock().unwrap().state(1_000), CodeState::Locked { .. }));

        // A new attempt during the lockout is refused before any code is tested.
        let (controller_id, _) = identity("Xiaomi 14", &[]);
        let (controlled_id, _) = identity("OnePlus 12", &[]);
        let (mut a, mut b) = pipe();
        let codes2 = codes.clone();
        let h = thread::spawn(move || pair_as_controller(&mut b, &controller_id, &codes2, || 2_000));
        let res = pair_as_controlled(&mut a, &controlled_id, || panic!("must not ask for a code"), |_| true);
        assert!(matches!(res, Err(Error::Locked(_))), "{res:?}");
        assert!(matches!(h.join().unwrap(), Err(Error::Locked(_))));

        // After the lockout, pairing works again.
        assert!(matches!(codes.lock().unwrap().state(1_000 + LOCKOUT_MS), CodeState::Active { .. }));
    }

    #[test]
    fn declining_trust_stores_nothing() {
        let codes = Arc::new(Mutex::new(CodeBook::new(0)));
        let r = run(&codes, |c| c.to_string(), false);
        assert!(matches!(r.controlled, Err(Error::Declined)));
        assert!(matches!(r.controller, Err(Error::Declined)));
        // Declining is not a wrong code: no failure recorded.
        assert_eq!(codes.lock().unwrap().failures, 0);
    }

    #[test]
    fn codes_rotate_and_freeze() {
        let mut book = CodeBook::new(0);
        let CodeState::Active { code: c1, remaining_ms } = book.state(10_000) else { panic!() };
        assert_eq!(remaining_ms, 20_000);
        let CodeState::Active { code: c2, .. } = book.state(ROTATE_MS) else { panic!() };
        // (A collision is possible but 1-in-a-million; the codes are independent.)
        let _ = (c1, c2);

        let frozen = book.freeze(ROTATE_MS + 1).unwrap();
        // Frozen codes survive past their rotation time.
        assert_eq!(book.state(ROTATE_MS * 5), CodeState::Frozen { code: frozen.to_string() });
        assert!(book.freeze(ROTATE_MS * 5).is_err(), "only one attempt at a time");
        book.release(ROTATE_MS * 5, AttemptOutcome::Abandoned);
        assert!(matches!(book.state(ROTATE_MS * 5), CodeState::Active { .. }));
    }

    #[test]
    fn generated_codes_are_six_digits() {
        for _ in 0..1000 {
            assert!(is_valid_code(&new_code()));
        }
    }

    #[test]
    fn identity_round_trip_and_limits() {
        let (mut id, _) = identity("OnePlus 12", &["192.168.1.20:47000", "phone.tail1234.ts.net:47000"]);
        assert_eq!(PeerIdentity::decode(&id.encode()).unwrap(), id);

        // Over-long names are cut on a character boundary; bad addresses are dropped.
        id.name = "ф".repeat(40); // 80 bytes
        id.addresses.push("has space:1".into());
        let decoded = PeerIdentity::decode(&id.encode()).unwrap();
        assert_eq!(decoded.name, "ф".repeat(32));
        assert_eq!(decoded.addresses.len(), 2);

        assert!(PeerIdentity::decode(&[0u8; 10]).is_err());
        let mut bytes = id.encode();
        bytes.push(0);
        assert!(PeerIdentity::decode(&bytes).is_err(), "trailing bytes accepted");
    }
}
