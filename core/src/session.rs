// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

//! Live sessions: the encrypted UDP link between a controller and a controlled phone.
//!
//! * [`connect`] (controller) runs the Noise IK handshake against every known
//!   address of the controlled phone at once and keeps whichever answers first.
//! * [`Listener`] (controlled) answers handshakes from trusted controllers only;
//!   anyone else gets no reply at all. A new session from a trusted controller
//!   replaces the old one, so reconnecting after a network change just works.
//! * [`Session`] multiplexes video, audio, touch input and control messages over
//!   one socket and runs the timers: keyframe requests, NACKs and retransmits, paced
//!   video, RTT/clock pings, bandwidth feedback and dead-peer detection.
//!
//! Handler callbacks run on the network thread and must return quickly (hand work
//! to another thread); a slow callback delays every packet behind it.

use crate::bwe::{BitrateController, DelayEstimator, Feedback, RateMeter};
use crate::clock::monotonic_us;
use crate::error::{Error, Result};
use crate::noise::{InitiatorHandshake, PublicKey, ResponderHandshake, StaticKeypair, TransportKeys};
use crate::pacer::{Next, Pacer, Packet};
use crate::reliable::{self, KIND_ACK, ReliableReceiver, ReliableSender};
use crate::replay::ReplayWindow;
use crate::video::{
    AssemblerStats, FLAG_KEY_FRAME, FrameAssembler, FrameSharder, FrameTimes, MAX_NACK_SHARDS, SentFrames, VideoEvent,
};
use crate::wire::{self, DATA_HEADER_LEN, MAX_DATAGRAM, MAX_PLAINTEXT, channel, kind};
use std::net::{Ipv6Addr, SocketAddr, SocketAddrV6, UdpSocket};
use std::os::fd::AsRawFd;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread::JoinHandle;
use std::time::Duration;

/// Control-channel message kinds. Values below 0x10 belong to reliable framing.
mod ctl {
    pub const PING: u8 = 0x10;
    pub const PONG: u8 = 0x11;
    pub const FEEDBACK: u8 = 0x12;
    pub const KEYFRAME: u8 = 0x13;
    pub const BYE: u8 = 0x14;
    /// Asks for retransmission of shards: frame id, count, then the shard indices.
    pub const NACK: u8 = 0x15;
}

/// Pings double as keepalives: a steady stream keeps the controlled phone's Wi-Fi out of
/// power-save, which otherwise holds every incoming packet (touches, acks) for 50-100 ms.
const PING_INTERVAL_US: u64 = 25_000;
const FEEDBACK_INTERVAL_US: u64 = 50_000;
/// The round trip without queuing is the lowest one seen in this window. A route that became longer
/// (another access point, a relay) then becomes the new baseline instead of counting as queuing.
const RTT_BASE_WINDOW_US: u64 = 10_000_000;
/// A missing video frame is declared lost only after this long: one NACK round trip plus a margin.
/// Waiting longer stalls the picture for everything behind it, which is worse than a lost frame.
const LOSS_TIMEOUT_MIN_US: u64 = 120_000;
/// The encoder produces at most one forced keyframe per this interval. A keyframe is ~150 KB, so
/// asking for one on every loss floods the link.
const MIN_KEYFRAME_INTERVAL_US: u64 = 300_000;
/// Video is paced at this percentage of the bitrate target, so queues drain quickly. Measured on
/// hardware: 200% starved video (frames lost to delay, and NACKs for shards still queued), while
/// 400% and above lost none.
const PACING_PERCENT: u64 = 400;
/// Pacing never drops below this. At a low encoder target, 12 Mbit/s left a typical 150 KB keyframe
/// queued for about 100 ms, past the queue limit.
const MIN_PACING_BPS: u64 = 40_000_000;
/// Below this bitrate target the pacing floor no longer applies (see [`pacing_rate`]).
const FLOOR_MIN_TARGET_BPS: u64 = 8_000_000;
/// Repairs queued at once before further NACKs are ignored: a repair flood delays the video it fixes.
const MAX_RETRANSMIT_BACKLOG: usize = 64;
/// Video that would take longer than this to send is stale: drop it, and ask for a keyframe
/// unless one is already on its way.
const MAX_VIDEO_QUEUE_US: u64 = 80_000;
/// At most one keyframe requested locally (after dropping stale video) per this interval.
const LOCAL_KEYFRAME_INTERVAL_US: u64 = 250_000;
const RECV_TIMEOUT: Duration = Duration::from_millis(4);
const HANDSHAKE_RESEND: Duration = Duration::from_millis(250);
const SOCKET_BUFFER_BYTES: libc::c_int = 2 * 1024 * 1024;
/// DSCP AF41 ("interactive video"): Wi-Fi access points map it to the WMM video
/// queue, which gets the airtime ahead of bulk traffic.
const TOS_AF41: libc::c_int = 0x88;
const MAX_HANDSHAKES_PER_SEC: u32 = 20;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Role {
    Controller,
    Controlled,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CloseReason {
    /// This side called [`Session::close`].
    Local,
    /// The other side said goodbye.
    PeerClosed,
    /// Nothing heard from the other side for [`SessionConfig::dead_timeout_us`].
    Timeout,
    /// A newer session from the same or another trusted controller took over.
    Replaced,
}

#[derive(Clone, Copy, Debug)]
pub struct SessionConfig {
    pub start_bitrate: u32,
    pub min_bitrate: u32,
    pub max_bitrate: u32,
    pub dead_timeout_us: u64,
    /// Video queued for longer than this is stale and is dropped (a keyframe still waiting is kept).
    pub video_queue_limit_us: u64,
    /// The lowest pacing rate, in bits per second.
    pub pacing_floor_bps: u64,
}

impl Default for SessionConfig {
    fn default() -> Self {
        Self {
            start_bitrate: 12_000_000,
            min_bitrate: 2_000_000,
            max_bitrate: 40_000_000,
            // Pings run every 25 ms, so 3 s of silence is a dead path, not a hiccup. The
            // controller then reconnects on another road; sooner is better.
            dead_timeout_us: 3_000_000,
            video_queue_limit_us: MAX_VIDEO_QUEUE_US,
            pacing_floor_bps: MIN_PACING_BPS,
        }
    }
}

/// When a video frame went through each stage, on the controller's monotonic clock.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct FrameTiming {
    /// The frame's pixels were captured.
    pub capture_us: u64,
    /// The encoder produced the frame.
    pub encoded_us: u64,
    /// The frame entered the controlled phone's send queue.
    pub enqueued_us: u64,
    /// The last piece of the frame arrived and the frame was rebuilt.
    pub complete_us: u64,
}

/// Session events. Every method has a no-op default; implement what your role needs.
pub trait SessionHandler: Send + Sync + 'static {
    /// Controller: a complete encoded video frame, in order.
    fn on_video_frame(&self, _key_frame: bool, _timing: &FrameTiming, _data: &[u8]) {}
    /// Controller: one encoded audio packet.
    fn on_audio_frame(&self, _pts_us: u64, _data: &[u8]) {}
    /// Controlled: a touch or key message from the controller.
    fn on_input(&self, _body: &[u8]) {}
    /// Both: an application message sent with [`Session::send_message`].
    fn on_message(&self, _body: &[u8]) {}
    /// Controlled: the controller lost a frame, or the sender dropped stale video, and a
    /// keyframe is needed.
    fn on_keyframe_request(&self) {}
    /// Controlled: the link can now carry this many bits per second.
    fn on_bitrate(&self, _bits_per_second: u32) {}
    fn on_closed(&self, _reason: CloseReason) {}
}

#[derive(Clone, Copy, Debug, Default)]
pub struct SessionStats {
    pub rtt_us: u32,
    /// Remote monotonic clock minus local monotonic clock.
    pub clock_offset_us: i64,
    pub bitrate: u32,
    pub loss: f32,
    pub queue_delay_us: u32,
    pub video: AssemblerStats,
    /// Datagrams sent again because the other side asked for them.
    pub retransmits: u64,
}

struct Tx {
    sharder: FrameSharder,
    sent: SentFrames,
    input: ReliableSender,
    control: ReliableSender,
    retransmits: u64,
}

struct Rx {
    replay: ReplayWindow,
    highest_nonce: Option<u64>,
    assembler: FrameAssembler,
    input: ReliableReceiver,
    control: ReliableReceiver,
    bwe: BitrateController,
    /// Bitrate actually arriving, for the stats readout (the controller's own BWE isn't fed).
    rate: RateMeter,
    delay: DelayEstimator,
    loss_base: Option<u64>,
    loss_received: u32,
    frames_lost_reported: u64,
    last_tick_us: u64,
    last_ping_us: u64,
    last_feedback_us: u64,
    last_keyframe_request_us: u64,
    last_keyframe_granted_us: u64,
    srtt_us: Option<f64>,
    min_rtt_us: Option<u64>,
    /// The lowest recent round trip and when it was measured: the route's own delay.
    rtt_base: Option<(u64, u64)>,
    clock_offset_us: i64,
    events: Vec<VideoEvent>,
    deliveries: Vec<Vec<u8>>,
    resend: Vec<Vec<u8>>,
}

pub struct Session {
    socket: Arc<UdpSocket>,
    peer: Mutex<SocketAddr>,
    keys: TransportKeys,
    local_index: u32,
    remote_index: u32,
    role: Role,
    config: SessionConfig,
    nonce: AtomicU64,
    handler: Arc<dyn SessionHandler>,
    tx: Mutex<Tx>,
    rx: Mutex<Rx>,
    /// Paced video and retransmits. Its condition variable wakes the pacer thread.
    pacer: Mutex<Pacer>,
    pacer_wake: Condvar,
    last_local_keyframe_us: AtomicU64,
    closed: AtomicBool,
    last_rx_us: AtomicU64,
}

/// The pacing rate for an encoder target of `bits_per_second`, never below `floor_bps`.
fn pacing_rate(bits_per_second: u64, floor_bps: u64) -> u64 {
    let paced = bits_per_second * PACING_PERCENT / 100;
    // The floor only holds while the target is healthy. A low target means the bitrate controller
    // found a slow link (mobile data, weak Wi-Fi); pacing at the floor there pushed each frame into
    // the link faster than it could carry, and the network buffered seconds of video.
    if bits_per_second >= FLOOR_MIN_TARGET_BPS { paced.max(floor_bps) } else { paced }
}

/// Queuing on the network: how far the smoothed round trip sits above the route's own delay. Pings
/// skip the pacer, so unlike frame delay this leaves out the sender's burst queue, which must not
/// cut the bitrate.
fn network_queue_us(srtt_us: Option<f64>, base_us: Option<u64>) -> u32 {
    match (srtt_us, base_us) {
        (Some(srtt), Some(base)) => (srtt as u64).saturating_sub(base).min(u32::MAX as u64) as u32,
        _ => 0,
    }
}

/// The route's baseline after a round trip of `rtt_us` at `now_us`: the lowest sample in the window,
/// or the current sample once the previous baseline has expired.
fn rtt_base_after(base: Option<(u64, u64)>, rtt_us: u64, now_us: u64) -> (u64, u64) {
    match base {
        Some((lowest, at)) if rtt_us > lowest && now_us.saturating_sub(at) < RTT_BASE_WINDOW_US => (lowest, at),
        _ => (rtt_us, now_us),
    }
}

/// Converts a time on the other phone's clock to ours (`offset` is theirs minus ours).
fn to_local(remote_us: u64, offset_us: i64) -> u64 {
    (remote_us as i64 - offset_us).max(0) as u64
}

impl Session {
    #[allow(clippy::too_many_arguments)]
    fn new(
        socket: Arc<UdpSocket>,
        peer: SocketAddr,
        keys: TransportKeys,
        local_index: u32,
        remote_index: u32,
        role: Role,
        config: SessionConfig,
        handler: Arc<dyn SessionHandler>,
    ) -> Self {
        let now = monotonic_us();
        Self {
            socket,
            peer: Mutex::new(peer),
            keys,
            local_index,
            remote_index,
            role,
            config,
            nonce: AtomicU64::new(0),
            handler,
            tx: Mutex::new(Tx {
                sharder: FrameSharder::new(),
                sent: SentFrames::new(),
                input: ReliableSender::new(),
                control: ReliableSender::new(),
                retransmits: 0,
            }),
            rx: Mutex::new(Rx {
                replay: ReplayWindow::new(),
                highest_nonce: None,
                assembler: FrameAssembler::new(now, LOSS_TIMEOUT_MIN_US, 60_000),
                input: ReliableReceiver::new(),
                control: ReliableReceiver::new(),
                bwe: BitrateController::new(config.start_bitrate, config.min_bitrate, config.max_bitrate),
                rate: RateMeter::new(),
                delay: DelayEstimator::new(),
                loss_base: None,
                loss_received: 0,
                frames_lost_reported: 0,
                last_tick_us: 0,
                last_ping_us: 0,
                last_feedback_us: now,
                last_keyframe_request_us: 0,
                last_keyframe_granted_us: 0,
                srtt_us: None,
                min_rtt_us: None,
                rtt_base: None,
                clock_offset_us: 0,
                events: Vec::new(),
                deliveries: Vec::new(),
                resend: Vec::new(),
            }),
            pacer: Mutex::new(Pacer::new(pacing_rate(config.start_bitrate as u64, config.pacing_floor_bps), now)),
            pacer_wake: Condvar::new(),
            last_local_keyframe_us: AtomicU64::new(0),
            closed: AtomicBool::new(false),
            last_rx_us: AtomicU64::new(now),
        }
    }

    pub fn role(&self) -> Role {
        self.role
    }

    pub fn is_closed(&self) -> bool {
        self.closed.load(Ordering::Acquire)
    }

    pub fn peer_addr(&self) -> SocketAddr {
        *self.peer.lock().unwrap()
    }

    // ---- sending -------------------------------------------------------------

    fn send_plain(&self, plaintext: &[u8]) -> Result<()> {
        if plaintext.len() > MAX_PLAINTEXT {
            return Err(Error::Malformed("packet too large"));
        }
        let nonce = self.nonce.fetch_add(1, Ordering::Relaxed);
        let mut buf = [0u8; MAX_DATAGRAM];
        wire::write_data_header(&mut buf, self.remote_index, nonce);
        let n = self.keys.seal(nonce, plaintext, &mut buf[DATA_HEADER_LEN..])?;
        let peer = *self.peer.lock().unwrap();
        self.socket.send_to(&buf[..DATA_HEADER_LEN + n], peer)?;
        Ok(())
    }

    fn send_on(&self, chan: u8, body: &[u8]) -> Result<()> {
        let mut p = Vec::with_capacity(1 + body.len());
        p.push(chan);
        p.extend_from_slice(body);
        self.send_plain(&p)
    }

    /// Controlled: queues one encoded video frame (a keyframe must carry its SPS/PPS).
    /// The pacer releases it onto the link; this returns at once.
    pub fn send_video(&self, frame: &[u8], key_frame: bool, times: FrameTimes) -> Result<()> {
        if self.is_closed() {
            return Err(Error::Closed);
        }
        let now = monotonic_us();
        let flags = if key_frame { FLAG_KEY_FRAME } else { 0 };
        let (frame_id, payloads) = {
            let mut tx = self.tx.lock().unwrap();
            let shards = tx
                .sharder
                .shard(frame, flags, FrameTimes { enqueued_us: now, ..times })
                .ok_or(Error::Malformed("frame too large"))?;
            tx.sent.remember(shards.frame_id, now, shards.payloads.clone());
            (shards.frame_id, shards.payloads)
        };

        let mut dropped = false;
        let mut keyframe_waiting = false;
        {
            let mut pacer = self.pacer.lock().unwrap();
            for plaintext in payloads {
                pacer.push_video(Packet { plaintext, frame_id, key_frame });
            }
            // Stale video: if the queue is longer than the link can drain in time, the older
            // frames are useless now. Drop them. A keyframe still waiting is kept whole: cutting it
            // short leaves every frame after it undecodable, and each new keyframe would be cut the same way.
            if pacer.queued_video_us() > self.config.video_queue_limit_us {
                let keep_from = pacer.newest_queued_keyframe().unwrap_or(frame_id);
                dropped = pacer.drop_frames_before(keep_from) > 0;
                keyframe_waiting = pacer.newest_queued_keyframe().is_some();
            }
        }
        self.pacer_wake.notify_one();
        // The frame after a drop refers to frames that never leave: ask for a keyframe, unless one is queued.
        if dropped && !keyframe_waiting {
            self.request_keyframe_locally(now);
        }
        Ok(())
    }

    /// Asks the encoder for a keyframe, at most once per [`LOCAL_KEYFRAME_INTERVAL_US`].
    fn request_keyframe_locally(&self, now: u64) {
        let last = self.last_local_keyframe_us.load(Ordering::Relaxed);
        if now.saturating_sub(last) >= LOCAL_KEYFRAME_INTERVAL_US {
            self.last_local_keyframe_us.store(now, Ordering::Relaxed);
            log::info!("keyframe requested: a queued frame was dropped");
            self.handler.on_keyframe_request();
        }
    }

    /// Controlled: answers a NACK from the sent-frame buffer, ahead of new video.
    fn retransmit(&self, frame_id: u32, indices: &[u16]) {
        // A backlog of repairs already delays the video they were meant to fix: skip this one.
        if self.pacer.lock().unwrap().retransmits_waiting() >= MAX_RETRANSMIT_BACKLOG {
            return;
        }
        let payloads = self.tx.lock().unwrap().sent.fetch(frame_id, indices);
        if payloads.is_empty() {
            return;
        }
        let count = payloads.len() as u64;
        {
            let mut pacer = self.pacer.lock().unwrap();
            for plaintext in payloads {
                pacer.push_retransmit(Packet { plaintext, frame_id, key_frame: false });
            }
        }
        self.pacer_wake.notify_one();
        self.tx.lock().unwrap().retransmits += count;
    }

    /// Controller: asks for the given shards of a frame that holds up the stream.
    fn send_nack(&self, frame_id: u32, indices: &[u16]) {
        let mut body = Vec::with_capacity(6 + 2 * indices.len());
        body.push(ctl::NACK);
        body.extend_from_slice(&frame_id.to_be_bytes());
        body.push(indices.len().min(MAX_NACK_SHARDS) as u8);
        for index in indices.iter().take(MAX_NACK_SHARDS) {
            body.extend_from_slice(&index.to_be_bytes());
        }
        let _ = self.send_on(channel::CONTROL, &body);
    }

    /// Controlled: sends one encoded audio packet (dropped if lost; audio can't wait).
    pub fn send_audio(&self, pts_us: u64, data: &[u8]) -> Result<()> {
        if data.len() + 9 > MAX_PLAINTEXT {
            return Err(Error::Malformed("audio packet too large"));
        }
        let mut p = Vec::with_capacity(9 + data.len());
        p.push(channel::AUDIO);
        p.extend_from_slice(&pts_us.to_be_bytes());
        p.extend_from_slice(data);
        self.send_plain(&p)
    }

    /// Controller: sends a touch/key message. `reliable` for downs, ups and keys;
    /// `false` for moves (latest-wins).
    pub fn send_input(&self, body: &[u8], reliable: bool) -> Result<()> {
        let wire = {
            let mut tx = self.tx.lock().unwrap();
            if reliable { tx.input.reliable(body, monotonic_us()).ok_or(Error::Timeout)? } else { tx.input.latest(body) }
        };
        self.send_on(channel::INPUT, &wire)
    }

    /// Both: sends an application message that is guaranteed to arrive, in order.
    pub fn send_message(&self, body: &[u8]) -> Result<()> {
        let wire = self.tx.lock().unwrap().control.reliable(body, monotonic_us()).ok_or(Error::Timeout)?;
        self.send_on(channel::CONTROL, &wire)
    }

    /// Controller: asks for a keyframe now (e.g. the decoder was just restarted).
    /// The controlled side rate-limits these, so calling it often is harmless.
    pub fn request_keyframe(&self) -> Result<()> {
        self.send_on(channel::CONTROL, &[ctl::KEYFRAME])
    }

    /// Ends the session and tells the peer.
    pub fn close(&self) {
        if self.closed.swap(true, Ordering::AcqRel) {
            return;
        }
        for _ in 0..3 {
            let _ = self.send_on(channel::CONTROL, &[ctl::BYE]);
        }
        self.pacer_wake.notify_all();
        self.handler.on_closed(CloseReason::Local);
    }

    fn close_with(&self, reason: CloseReason) {
        if !self.closed.swap(true, Ordering::AcqRel) {
            self.pacer_wake.notify_all();
            self.handler.on_closed(reason);
        }
    }

    pub fn stats(&self) -> SessionStats {
        let rx = self.rx.lock().unwrap();
        let tx = self.tx.lock().unwrap();
        SessionStats {
            rtt_us: rx.srtt_us.unwrap_or(0.0) as u32,
            clock_offset_us: rx.clock_offset_us,
            bitrate: rx.rate.bps(),
            loss: rx.bwe.loss_estimate() as f32,
            queue_delay_us: rx.delay.queue_delay_us(),
            video: rx.assembler.stats(),
            retransmits: tx.retransmits,
        }
    }

    // ---- receiving -----------------------------------------------------------

    fn handle_datagram(&self, datagram: &[u8], from: SocketAddr, now: u64) {
        if self.is_closed() || datagram.len() > MAX_DATAGRAM {
            return;
        }
        let Some((index, nonce, ciphertext)) = wire::parse_data(datagram) else { return };
        if index != self.local_index {
            return;
        }
        let mut rx = self.rx.lock().unwrap();
        if !rx.replay.check(nonce) {
            return;
        }
        let mut plain = [0u8; MAX_DATAGRAM];
        let Ok(n) = self.keys.open(nonce, ciphertext, &mut plain) else { return };
        rx.replay.commit(nonce);
        self.last_rx_us.store(now, Ordering::Release);

        if rx.highest_nonce.is_none_or(|h| nonce > h) {
            rx.highest_nonce = Some(nonce);
            // Roaming: follow the peer to its new address (only on authenticated,
            // newer packets, so a replay can't redirect us).
            let mut peer = self.peer.lock().unwrap();
            if *peer != from {
                *peer = from;
            }
        }
        if rx.loss_base.is_none() {
            rx.loss_base = Some(nonce.saturating_sub(1));
        }
        rx.loss_received += 1;

        let plain = &plain[..n];
        let Some((&chan, body)) = plain.split_first() else { return };
        match (chan, self.role) {
            (channel::VIDEO, Role::Controller) => self.on_video(&mut rx, body, now),
            (channel::AUDIO, Role::Controller) if body.len() >= 8 => {
                let pts = u64::from_be_bytes(body[..8].try_into().unwrap());
                self.handler.on_audio_frame(pts, &body[8..]);
            }
            (channel::INPUT, _) => self.on_reliable(&mut rx, channel::INPUT, body),
            (channel::CONTROL, _) => self.on_control(&mut rx, body, now),
            _ => {}
        }
    }

    fn on_video(&self, rx: &mut Rx, body: &[u8], now: u64) {
        let mut events = std::mem::take(&mut rx.events);
        rx.assembler.push(body, now, &mut events);
        self.dispatch_video(rx, &mut events, now);
        rx.events = events;
    }

    fn dispatch_video(&self, rx: &mut Rx, events: &mut Vec<VideoEvent>, now: u64) {
        for ev in events.drain(..) {
            match ev {
                VideoEvent::Frame { flags, times, data, .. } => {
                    let offset = rx.clock_offset_us;
                    let timing = FrameTiming {
                        capture_us: to_local(times.capture_us, offset),
                        encoded_us: to_local(times.encoded_us, offset),
                        enqueued_us: to_local(times.enqueued_us, offset),
                        complete_us: now,
                    };
                    // Congestion is measured from when the frame entered the sender's queue, not from
                    // capture: encoder latency varies by tens of milliseconds and would look like a queue,
                    // which made the bitrate controller cut the bitrate and blur the picture.
                    rx.rate.add(data.len(), now);
                    rx.delay.on_frame(timing.enqueued_us, now);
                    self.handler.on_video_frame(flags & FLAG_KEY_FRAME != 0, &timing, &data);
                }
                VideoEvent::Nack { frame_id, indices } => self.send_nack(frame_id, &indices),
                VideoEvent::NeedKeyFrame => {
                    let min_gap = rx.srtt_us.map_or(200_000, |r| (r as u64).max(200_000));
                    if now.saturating_sub(rx.last_keyframe_request_us) >= min_gap {
                        rx.last_keyframe_request_us = now;
                        log::info!("keyframe asked for: this phone lost a frame");
                        let _ = self.send_on(channel::CONTROL, &[ctl::KEYFRAME]);
                    }
                }
            }
        }
    }

    /// Reliable framing shared by the INPUT channel and the control channel's app messages.
    fn on_reliable(&self, rx: &mut Rx, chan: u8, body: &[u8]) {
        if body.first() == Some(&KIND_ACK) {
            let mut tx = self.tx.lock().unwrap();
            let sender = if chan == channel::INPUT { &mut tx.input } else { &mut tx.control };
            sender.on_ack(body);
            return;
        }
        // Only the controlled phone accepts input.
        if chan == channel::INPUT && self.role != Role::Controlled {
            return;
        }
        let mut deliveries = std::mem::take(&mut rx.deliveries);
        let receiver = if chan == channel::INPUT { &mut rx.input } else { &mut rx.control };
        if let Some(ack) = receiver.receive(body, &mut deliveries) {
            let _ = self.send_on(chan, &ack);
        }
        for d in deliveries.drain(..) {
            if chan == channel::INPUT {
                self.handler.on_input(&d);
            } else {
                self.handler.on_message(&d);
            }
        }
        rx.deliveries = deliveries;
    }

    fn on_control(&self, rx: &mut Rx, body: &[u8], now: u64) {
        let Some(&k) = body.first() else { return };
        if reliable::is_reliable_kind(k) {
            return self.on_reliable(rx, channel::CONTROL, body);
        }
        match k {
            ctl::PING if body.len() == 9 => {
                let mut pong = [0u8; 17];
                pong[0] = ctl::PONG;
                pong[1..9].copy_from_slice(&body[1..9]);
                pong[9..17].copy_from_slice(&now.to_be_bytes());
                let _ = self.send_on(channel::CONTROL, &pong);
            }
            ctl::PONG if body.len() == 17 => {
                let t1 = u64::from_be_bytes(body[1..9].try_into().unwrap());
                let t2 = u64::from_be_bytes(body[9..17].try_into().unwrap());
                if t1 > now {
                    return;
                }
                let rtt = now - t1;
                let srtt = rx.srtt_us.map_or(rtt as f64, |s| 0.875 * s + 0.125 * rtt as f64);
                rx.srtt_us = Some(srtt);
                // The clock offset is most accurate on the fastest round trips.
                if rx.min_rtt_us.is_none_or(|m| rtt <= m + m / 5) {
                    rx.min_rtt_us = Some(rx.min_rtt_us.map_or(rtt, |m| m.min(rtt)));
                    rx.clock_offset_us = t2 as i64 - t1 as i64 - (rtt / 2) as i64;
                }
                rx.rtt_base = Some(rtt_base_after(rx.rtt_base, rtt, now));
                let srtt = srtt as u64;
                rx.assembler.set_timing((srtt * 2).max(LOSS_TIMEOUT_MIN_US), (srtt * 3 / 2).max(40_000));
                // A missing shard is asked for after half a round trip, at most once per RTT.
                rx.assembler.set_nack_timing((srtt / 2).max(5_000), srtt.max(20_000));
                let mut tx = self.tx.lock().unwrap();
                tx.input.set_rtt(srtt);
                tx.control.set_rtt(srtt);
            }
            ctl::FEEDBACK if self.role == Role::Controlled => {
                let Some(fb) = Feedback::decode(&body[1..]) else { return };
                let changed = rx.bwe.on_feedback(&fb, now);
                self.tx.lock().unwrap().sharder.set_loss_estimate(rx.bwe.loss_estimate());
                if let Some(bps) = changed {
                    self.pacer.lock().unwrap().set_rate(pacing_rate(bps as u64, self.config.pacing_floor_bps), now);
                    self.handler.on_bitrate(bps);
                }
            }
            ctl::KEYFRAME if self.role == Role::Controlled => {
                // A keyframe already queued answers the request; another would only double the burst.
                let waiting = self.pacer.lock().unwrap().newest_queued_keyframe().is_some();
                if !waiting && now.saturating_sub(rx.last_keyframe_granted_us) >= MIN_KEYFRAME_INTERVAL_US {
                    rx.last_keyframe_granted_us = now;
                    log::info!("keyframe requested: the receiver lost a frame");
                    self.handler.on_keyframe_request();
                }
            }
            ctl::NACK if self.role == Role::Controlled => {
                if body.len() < 6 {
                    return;
                }
                let frame_id = u32::from_be_bytes(body[1..5].try_into().unwrap());
                let count = body[5] as usize;
                if count > MAX_NACK_SHARDS || body.len() != 6 + 2 * count {
                    return;
                }
                let indices: Vec<u16> = body[6..].chunks_exact(2).map(|c| u16::from_be_bytes([c[0], c[1]])).collect();
                self.retransmit(frame_id, &indices);
            }
            ctl::BYE => self.close_with(CloseReason::PeerClosed),
            _ => {}
        }
    }

    /// Timers. Called from the network loop every few milliseconds.
    fn tick(&self, now: u64) {
        if self.is_closed() {
            return;
        }
        if now.saturating_sub(self.last_rx_us.load(Ordering::Acquire)) >= self.config.dead_timeout_us {
            self.close_with(CloseReason::Timeout);
            return;
        }
        let mut rx = self.rx.lock().unwrap();
        if now.saturating_sub(rx.last_tick_us) < 2_000 {
            return;
        }
        rx.last_tick_us = now;

        if self.role == Role::Controller {
            let mut events = std::mem::take(&mut rx.events);
            rx.assembler.poll(now, &mut events);
            self.dispatch_video(&mut rx, &mut events, now);
            rx.events = events;
        }

        let mut resend = std::mem::take(&mut rx.resend);
        {
            let mut tx = self.tx.lock().unwrap();
            let start = resend.len();
            tx.input.due(now, &mut resend);
            for r in &mut resend[start..] {
                r.insert(0, channel::INPUT);
            }
            let start = resend.len();
            tx.control.due(now, &mut resend);
            for r in &mut resend[start..] {
                r.insert(0, channel::CONTROL);
            }
        }
        for p in resend.drain(..) {
            let _ = self.send_plain(&p);
        }
        rx.resend = resend;

        if now.saturating_sub(rx.last_ping_us) >= PING_INTERVAL_US {
            rx.last_ping_us = now;
            let mut ping = [0u8; 9];
            ping[0] = ctl::PING;
            ping[1..9].copy_from_slice(&now.to_be_bytes());
            let _ = self.send_on(channel::CONTROL, &ping);
        }

        if self.role == Role::Controller && now.saturating_sub(rx.last_feedback_us) >= FEEDBACK_INTERVAL_US {
            rx.last_feedback_us = now;
            let (expected, received) = match (rx.loss_base, rx.highest_nonce) {
                (Some(base), Some(high)) => ((high - base).min(u32::MAX as u64) as u32, rx.loss_received),
                _ => (0, 0),
            };
            rx.loss_base = rx.highest_nonce;
            rx.loss_received = 0;
            let lost_total = rx.assembler.stats().lost;
            let fb = Feedback {
                packets_expected: expected,
                packets_received: received,
                frames_lost: (lost_total - rx.frames_lost_reported) as u32,
                queue_delay_us: network_queue_us(rx.srtt_us, rx.rtt_base.map(|(base, _)| base)),
            };
            rx.frames_lost_reported = lost_total;
            let mut msg = [0u8; 1 + Feedback::LEN];
            msg[0] = ctl::FEEDBACK;
            msg[1..].copy_from_slice(&fb.encode());
            let _ = self.send_on(channel::CONTROL, &msg);
        }
    }
}

// ---- sockets ---------------------------------------------------------------

fn tune_socket(socket: &UdpSocket, ipv6: bool) {
    let fd = socket.as_raw_fd();
    let set = |level, name, value: libc::c_int| {
        // SAFETY: fd is a valid socket and value points to a c_int of the given size.
        unsafe {
            libc::setsockopt(fd, level, name, (&value as *const libc::c_int).cast(), size_of::<libc::c_int>() as libc::socklen_t);
        }
    };
    set(libc::SOL_SOCKET, libc::SO_SNDBUF, SOCKET_BUFFER_BYTES);
    set(libc::SOL_SOCKET, libc::SO_RCVBUF, SOCKET_BUFFER_BYTES);
    set(libc::IPPROTO_IP, libc::IP_TOS, TOS_AF41);
    if ipv6 {
        set(libc::IPPROTO_IPV6, libc::IPV6_TCLASS, TOS_AF41);
    }
}

/// Lowers the network thread's niceness so video isn't starved by UI work (best effort).
fn raise_thread_priority() {
    // SAFETY: gettid/setpriority have no memory-safety preconditions.
    unsafe {
        let tid = libc::syscall(libc::SYS_gettid) as libc::id_t;
        libc::setpriority(libc::PRIO_PROCESS, tid, -8);
    }
}

fn random_index() -> u32 {
    loop {
        let i = rand_core::RngCore::next_u32(&mut rand_core::OsRng);
        if i != 0 {
            return i;
        }
    }
}

/// On a dual-stack IPv6 socket, IPv4 peers must be addressed as `::ffff:a.b.c.d`.
fn for_socket(addr: SocketAddr, ipv6_socket: bool) -> SocketAddr {
    match addr {
        SocketAddr::V4(v4) if ipv6_socket => SocketAddr::V6(SocketAddrV6::new(v4.ip().to_ipv6_mapped(), v4.port(), 0, 0)),
        other => other,
    }
}

fn run_session_loop(session: Arc<Session>) {
    raise_thread_priority();
    let _ = session.socket.set_read_timeout(Some(RECV_TIMEOUT));
    let mut buf = [0u8; 2048];
    while !session.is_closed() {
        if let Ok((n, from)) = session.socket.recv_from(&mut buf) {
            session.handle_datagram(&buf[..n], from, monotonic_us());
        }
        session.tick(monotonic_us());
    }
}

/// Sends the paced queue. Only the controlled side sends video, so only it runs this.
fn run_pacer(session: Arc<Session>) {
    raise_thread_priority();
    let mut queue = session.pacer.lock().unwrap();
    while !session.is_closed() {
        match queue.next(monotonic_us()) {
            Next::Send(packet) => {
                drop(queue);
                let _ = session.send_plain(&packet.plaintext);
                queue = session.pacer.lock().unwrap();
            }
            Next::Wait(us) => {
                queue = session.pacer_wake.wait_timeout(queue, Duration::from_micros(us.max(50))).unwrap().0;
            }
            Next::Idle => {
                queue = session.pacer_wake.wait_timeout(queue, Duration::from_millis(20)).unwrap().0;
            }
        }
    }
}

fn start_pacer(session: &Arc<Session>) -> Result<()> {
    let s = session.clone();
    std::thread::Builder::new().name("teleset-pacer".into()).spawn(move || run_pacer(s))?;
    Ok(())
}

// ---- controller: connect ---------------------------------------------------

/// Connects to a controlled phone at any of `candidates` (LAN and Tailscale
/// addresses; tried simultaneously). Returns the running session and the
/// controlled phone's handshake reply payload.
pub fn connect(
    candidates: &[SocketAddr],
    local: &StaticKeypair,
    remote: &PublicKey,
    hello: &[u8],
    config: SessionConfig,
    handler: Arc<dyn SessionHandler>,
    timeout: Duration,
) -> Result<(Arc<Session>, Vec<u8>)> {
    if candidates.is_empty() {
        return Err(Error::Timeout);
    }
    let ipv6 = candidates.iter().any(SocketAddr::is_ipv6);
    let socket = if ipv6 {
        UdpSocket::bind(SocketAddr::from((Ipv6Addr::UNSPECIFIED, 0)))?
    } else {
        UdpSocket::bind(SocketAddr::from(([0, 0, 0, 0], 0)))?
    };
    tune_socket(&socket, ipv6);
    socket.set_read_timeout(Some(Duration::from_millis(20)))?;

    struct Attempt {
        index: u32,
        target: SocketAddr,
        packet: Vec<u8>,
        state: Option<InitiatorHandshake>,
    }
    let mut attempts = Vec::new();
    for &c in candidates {
        let index = random_index();
        let (state, msg) = InitiatorHandshake::start(local, remote, hello)?;
        let mut packet = vec![kind::HANDSHAKE_INIT, 0, 0, 0];
        packet.extend_from_slice(&index.to_be_bytes());
        packet.extend_from_slice(&msg);
        attempts.push(Attempt { index, target: for_socket(c, ipv6), packet, state: Some(state) });
    }

    let deadline = std::time::Instant::now() + timeout;
    let mut next_send = std::time::Instant::now();
    let mut buf = [0u8; 2048];
    while std::time::Instant::now() < deadline {
        if std::time::Instant::now() >= next_send {
            for a in &attempts {
                // Unreachable candidates fail here (e.g. no IPv6 route); others may still work.
                let _ = socket.send_to(&a.packet, a.target);
            }
            next_send += HANDSHAKE_RESEND;
        }
        let Ok((n, from)) = socket.recv_from(&mut buf) else { continue };
        let reply = &buf[..n];
        if n < wire::HANDSHAKE_REPLY_HEADER_LEN || reply[0] != kind::HANDSHAKE_REPLY || reply[1..4] != [0, 0, 0] {
            continue;
        }
        let their_index = u32::from_be_bytes(reply[4..8].try_into().unwrap());
        let our_index = u32::from_be_bytes(reply[8..12].try_into().unwrap());
        let Some(a) = attempts.iter_mut().find(|a| a.index == our_index && a.state.is_some()) else { continue };
        let state = a.state.take().unwrap();
        let Ok((keys, payload)) = state.finish(&reply[wire::HANDSHAKE_REPLY_HEADER_LEN..]) else {
            continue; // Forged or corrupted reply; keep waiting for the real one.
        };
        let socket = Arc::new(socket);
        let session = Arc::new(Session::new(socket, from, keys, our_index, their_index, Role::Controller, config, handler));
        let s = session.clone();
        std::thread::Builder::new().name("teleset-session".into()).spawn(move || run_session_loop(s))?;
        return Ok((session, payload));
    }
    Err(Error::Timeout)
}

// ---- controlled: listener --------------------------------------------------

/// Decides who may connect to the controlled phone.
pub trait ListenerDelegate: Send + Sync + 'static {
    /// Whether this static key belongs to a paired, trusted controller.
    fn is_trusted(&self, peer: &PublicKey) -> bool;
    /// A trusted controller is connecting. Return the handshake reply payload and
    /// the handler for the new session, or `None` to refuse.
    fn on_session(&self, peer: &PublicKey, hello: &[u8]) -> Option<(Vec<u8>, Arc<dyn SessionHandler>)>;
}

struct ReplyCache {
    init: Vec<u8>,
    from: SocketAddr,
    reply: Vec<u8>,
}

struct ListenerState {
    session: Option<Arc<Session>>,
    cache: Option<ReplyCache>,
    window_start_us: u64,
    handshakes_in_window: u32,
}

struct ListenerShared {
    socket: Arc<UdpSocket>,
    local: StaticKeypair,
    delegate: Arc<dyn ListenerDelegate>,
    config: SessionConfig,
    state: Mutex<ListenerState>,
    stop: AtomicBool,
}

pub struct Listener {
    shared: Arc<ListenerShared>,
    thread: Option<JoinHandle<()>>,
}

impl Listener {
    /// Binds `port` on all interfaces (IPv6 dual-stack when available) and starts answering.
    pub fn start(port: u16, local: StaticKeypair, delegate: Arc<dyn ListenerDelegate>, config: SessionConfig) -> Result<Self> {
        let (socket, ipv6) = match UdpSocket::bind(SocketAddr::from((Ipv6Addr::UNSPECIFIED, port))) {
            Ok(s) => (s, true),
            Err(_) => (UdpSocket::bind(SocketAddr::from(([0, 0, 0, 0], port)))?, false),
        };
        tune_socket(&socket, ipv6);
        socket.set_read_timeout(Some(RECV_TIMEOUT))?;
        let shared = Arc::new(ListenerShared {
            socket: Arc::new(socket),
            local,
            delegate,
            config,
            state: Mutex::new(ListenerState { session: None, cache: None, window_start_us: 0, handshakes_in_window: 0 }),
            stop: AtomicBool::new(false),
        });
        let s = shared.clone();
        let thread = std::thread::Builder::new().name("teleset-listener".into()).spawn(move || s.run())?;
        Ok(Self { shared, thread: Some(thread) })
    }

    pub fn local_port(&self) -> u16 {
        self.shared.socket.local_addr().map(|a| a.port()).unwrap_or(0)
    }

    pub fn session(&self) -> Option<Arc<Session>> {
        self.shared.state.lock().unwrap().session.clone().filter(|s| !s.is_closed())
    }

    pub fn stop(mut self) {
        self.shutdown();
    }

    fn shutdown(&mut self) {
        self.shared.stop.store(true, Ordering::Release);
        if let Some(s) = self.shared.state.lock().unwrap().session.take() {
            s.close();
        }
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
    }
}

impl Drop for Listener {
    fn drop(&mut self) {
        self.shutdown();
    }
}

impl ListenerShared {
    fn run(&self) {
        raise_thread_priority();
        let mut buf = [0u8; 2048];
        while !self.stop.load(Ordering::Acquire) {
            if let Ok((n, from)) = self.socket.recv_from(&mut buf) {
                let now = monotonic_us();
                let datagram = &buf[..n];
                match datagram.first() {
                    Some(&kind::HANDSHAKE_INIT) => self.on_handshake(datagram, from, now),
                    Some(&kind::DATA) => {
                        let session = self.state.lock().unwrap().session.clone();
                        if let Some(s) = session {
                            s.handle_datagram(datagram, from, now);
                        }
                    }
                    _ => {}
                }
            }
            let session = self.state.lock().unwrap().session.clone();
            if let Some(s) = session {
                s.tick(monotonic_us());
            }
        }
    }

    fn on_handshake(&self, datagram: &[u8], from: SocketAddr, now: u64) {
        if datagram.len() < wire::HANDSHAKE_INIT_HEADER_LEN + 32 || datagram.len() > MAX_DATAGRAM || datagram[1..4] != [0, 0, 0] {
            return;
        }
        let mut st = self.state.lock().unwrap();

        // The controller resends its first message until it hears back; answer a
        // duplicate with the same reply instead of starting a second session.
        if let Some(c) = &st.cache
            && c.init == datagram
            && c.from == from
        {
            let _ = self.socket.send_to(&c.reply, from);
            return;
        }

        // Each handshake costs a few public-key operations: cap the rate so a flood
        // of junk can't pin the CPU.
        if now.saturating_sub(st.window_start_us) >= 1_000_000 {
            st.window_start_us = now;
            st.handshakes_in_window = 0;
        }
        if st.handshakes_in_window >= MAX_HANDSHAKES_PER_SEC {
            return;
        }
        st.handshakes_in_window += 1;

        let their_index = u32::from_be_bytes(datagram[4..8].try_into().unwrap());
        let Ok((responder, hello)) = ResponderHandshake::read(&self.local, &datagram[wire::HANDSHAKE_INIT_HEADER_LEN..]) else {
            return;
        };
        if !self.delegate.is_trusted(responder.remote()) {
            return; // Silence: a stranger learns nothing, not even that we exist.
        }
        let peer_key = *responder.remote();
        let Some((reply_payload, handler)) = self.delegate.on_session(&peer_key, &hello) else { return };
        let Ok((keys, msg)) = responder.reply(&reply_payload) else { return };

        let our_index = random_index();
        let mut reply = vec![kind::HANDSHAKE_REPLY, 0, 0, 0];
        reply.extend_from_slice(&our_index.to_be_bytes());
        reply.extend_from_slice(&their_index.to_be_bytes());
        reply.extend_from_slice(&msg);
        let _ = self.socket.send_to(&reply, from);

        if let Some(old) = st.session.take() {
            old.close_with(CloseReason::Replaced);
        }
        let session = Arc::new(Session::new(
            self.socket.clone(),
            from,
            keys,
            our_index,
            their_index,
            Role::Controlled,
            self.config,
            handler,
        ));
        if start_pacer(&session).is_err() {
            return; // Without the pacer no video can leave; refuse the session.
        }
        st.session = Some(session);
        st.cache = Some(ReplyCache { init: datagram.to_vec(), from, reply });
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Condvar;
    use std::time::Instant;

    #[derive(Default)]
    struct Recorder {
        log: Mutex<Vec<String>>,
        frames: Mutex<Vec<Vec<u8>>>,
        timings: Mutex<Vec<FrameTiming>>,
        cv: Condvar,
    }

    impl Recorder {
        fn push(&self, s: String) {
            self.log.lock().unwrap().push(s);
            self.cv.notify_all();
        }
        fn wait_for(&self, pred: impl Fn(&[String]) -> bool, timeout: Duration) -> bool {
            let deadline = Instant::now() + timeout;
            let mut log = self.log.lock().unwrap();
            while !pred(&log) {
                let left = deadline.saturating_duration_since(Instant::now());
                if left.is_zero() {
                    return false;
                }
                log = self.cv.wait_timeout(log, left).unwrap().0;
            }
            true
        }
        fn count(&self, prefix: &str) -> usize {
            self.log.lock().unwrap().iter().filter(|l| l.starts_with(prefix)).count()
        }
    }

    impl SessionHandler for Recorder {
        fn on_video_frame(&self, key: bool, timing: &FrameTiming, data: &[u8]) {
            self.frames.lock().unwrap().push(data.to_vec());
            self.timings.lock().unwrap().push(*timing);
            self.push(format!("video key={key} len={}", data.len()));
        }
        fn on_audio_frame(&self, pts: u64, data: &[u8]) {
            self.push(format!("audio {pts} {data:?}"));
        }
        fn on_input(&self, body: &[u8]) {
            self.push(format!("input {}", String::from_utf8_lossy(body)));
        }
        fn on_message(&self, body: &[u8]) {
            self.push(format!("message {}", String::from_utf8_lossy(body)));
        }
        fn on_keyframe_request(&self) {
            self.push("keyframe".into());
        }
        fn on_bitrate(&self, bps: u32) {
            self.push(format!("bitrate {bps}"));
        }
        fn on_closed(&self, reason: CloseReason) {
            self.push(format!("closed {reason:?}"));
        }
    }

    struct Delegate {
        trusted: PublicKey,
        handler: Arc<Recorder>,
    }

    impl ListenerDelegate for Delegate {
        fn is_trusted(&self, peer: &PublicKey) -> bool {
            *peer == self.trusted
        }
        fn on_session(&self, _peer: &PublicKey, hello: &[u8]) -> Option<(Vec<u8>, Arc<dyn SessionHandler>)> {
            self.handler.push(format!("session hello={}", String::from_utf8_lossy(hello)));
            Some((b"device info".to_vec(), self.handler.clone()))
        }
    }

    struct Pair {
        listener: Listener,
        controlled: Arc<Recorder>,
        controller: Arc<Recorder>,
        session: Arc<Session>,
    }

    fn pair(config: SessionConfig, via: Option<SocketAddr>) -> Pair {
        let controller_key = StaticKeypair::generate();
        let controlled_key = StaticKeypair::generate();
        let controlled_public = *controlled_key.public();
        let controlled = Arc::new(Recorder::default());
        let listener = Listener::start(
            0,
            controlled_key,
            Arc::new(Delegate { trusted: *controller_key.public(), handler: controlled.clone() }),
            config,
        )
        .unwrap();
        let target = via.unwrap_or_else(|| SocketAddr::from(([127, 0, 0, 1], listener.local_port())));
        let controller = Arc::new(Recorder::default());
        let (session, reply) = connect(
            &[target],
            &controller_key,
            &controlled_public,
            b"1080p60",
            config,
            controller.clone(),
            Duration::from_secs(3),
        )
        .unwrap();
        assert_eq!(reply, b"device info");
        Pair { listener, controlled, controller, session }
    }

    fn controlled_session(p: &Pair) -> Arc<Session> {
        let deadline = Instant::now() + Duration::from_secs(2);
        loop {
            if let Some(s) = p.listener.session() {
                return s;
            }
            assert!(Instant::now() < deadline, "listener never created a session");
            std::thread::sleep(Duration::from_millis(5));
        }
    }

    fn frame(n: usize, seed: u8) -> Vec<u8> {
        (0..n).map(|i| (i as u8) ^ seed).collect()
    }

    /// Times for a frame captured just now, on the same clock the sender uses.
    fn now_times() -> FrameTimes {
        let now = monotonic_us();
        FrameTimes { capture_us: now.saturating_sub(2_000), encoded_us: now.saturating_sub(500), enqueued_us: 0 }
    }

    #[test]
    fn end_to_end_on_loopback() {
        let p = pair(SessionConfig::default(), None);
        assert!(p.controlled.wait_for(|l| l.iter().any(|s| s == "session hello=1080p60"), Duration::from_secs(1)));
        let c = controlled_session(&p);

        // Video: controlled -> controller, byte-exact and in order, with stage timings.
        // Frames arrive at the encoder's pace (60 fps); a burst would look like congestion.
        let frames: Vec<Vec<u8>> = (0..30).map(|i| frame(1000 + i * 700, i as u8)).collect();
        for (i, f) in frames.iter().enumerate() {
            c.send_video(f, i == 0, now_times()).unwrap();
            std::thread::sleep(Duration::from_millis(16));
        }
        let arrived = || p.controller.count("video");
        assert!(
            p.controller.wait_for(|l| l.iter().filter(|s| s.starts_with("video")).count() == 30, Duration::from_secs(2)),
            "{} of 30 frames arrived; controller {:?}, controlled {:?}",
            arrived(),
            p.session.stats(),
            c.stats(),
        );
        assert_eq!(*p.controller.frames.lock().unwrap(), frames);
        let timings = p.controller.timings.lock().unwrap().clone();
        assert!(timings.iter().all(|t| t.encoded_us >= t.capture_us && t.complete_us >= t.enqueued_us.saturating_sub(1_000_000)));

        // Audio.
        c.send_audio(42, &[1, 2, 3]).unwrap();
        assert!(p.controller.wait_for(|l| l.iter().any(|s| s == "audio 42 [1, 2, 3]"), Duration::from_secs(1)));

        // Input: controller -> controlled, reliable ones in order.
        p.session.send_input(b"down", true).unwrap();
        p.session.send_input(b"move", false).unwrap();
        p.session.send_input(b"up", true).unwrap();
        assert!(p.controlled.wait_for(|l| l.iter().any(|s| s == "input up"), Duration::from_secs(1)));
        let inputs: Vec<String> = p.controlled.log.lock().unwrap().iter().filter(|s| s.starts_with("input")).cloned().collect();
        assert_eq!(inputs, ["input down", "input move", "input up"]);

        // App messages both ways.
        p.session.send_message(b"screen off").unwrap();
        c.send_message(b"rotated").unwrap();
        assert!(p.controlled.wait_for(|l| l.iter().any(|s| s == "message screen off"), Duration::from_secs(1)));
        assert!(p.controller.wait_for(|l| l.iter().any(|s| s == "message rotated"), Duration::from_secs(1)));

        // Pings establish an RTT.
        std::thread::sleep(Duration::from_millis(450));
        assert!(p.session.stats().rtt_us > 0);

        // Closing tells the other side.
        p.session.close();
        assert!(p.controlled.wait_for(|l| l.iter().any(|s| s == "closed PeerClosed"), Duration::from_secs(1)));
        assert!(p.controller.wait_for(|l| l.iter().any(|s| s == "closed Local"), Duration::from_secs(1)));
    }

    #[test]
    fn untrusted_controller_gets_silence() {
        let controlled = Arc::new(Recorder::default());
        let controlled_key = StaticKeypair::generate();
        let controlled_public = *controlled_key.public();
        let listener = Listener::start(
            0,
            controlled_key,
            Arc::new(Delegate { trusted: *StaticKeypair::generate().public(), handler: controlled.clone() }),
            SessionConfig::default(),
        )
        .unwrap();
        let stranger = StaticKeypair::generate();
        let res = connect(
            &[SocketAddr::from(([127, 0, 0, 1], listener.local_port()))],
            &stranger,
            &controlled_public,
            b"",
            SessionConfig::default(),
            Arc::new(Recorder::default()),
            Duration::from_millis(600),
        );
        assert!(matches!(res, Err(Error::Timeout)));
        assert!(controlled.log.lock().unwrap().is_empty());
    }

    #[test]
    fn races_candidates_and_uses_the_one_that_answers() {
        let controller_key = StaticKeypair::generate();
        let controlled_key = StaticKeypair::generate();
        let controlled_public = *controlled_key.public();
        let controlled = Arc::new(Recorder::default());
        let listener = Listener::start(
            0,
            controlled_key,
            Arc::new(Delegate { trusted: *controller_key.public(), handler: controlled.clone() }),
            SessionConfig::default(),
        )
        .unwrap();
        // A dead address (nothing listens there) alongside the real one.
        let dead = UdpSocket::bind("127.0.0.1:0").unwrap();
        let candidates = [dead.local_addr().unwrap(), SocketAddr::from(([127, 0, 0, 1], listener.local_port()))];
        let (session, _) = connect(
            &candidates,
            &controller_key,
            &controlled_public,
            b"",
            SessionConfig::default(),
            Arc::new(Recorder::default()),
            Duration::from_secs(2),
        )
        .unwrap();
        assert_eq!(session.peer_addr(), candidates[1]);
    }

    #[test]
    fn peer_silence_times_out() {
        let config = SessionConfig { dead_timeout_us: 400_000, ..Default::default() };
        let p = pair(config, None);
        controlled_session(&p);
        drop(p.listener); // closes and sends BYE...
        // ...but even without a BYE, silence ends the session.
        assert!(p.controller.wait_for(|l| l.iter().any(|s| s.starts_with("closed")), Duration::from_secs(2)));
    }

    /// Forwards datagrams between two endpoints, dropping `loss` of the data packets.
    fn lossy_proxy(upstream: SocketAddr, loss: f64) -> SocketAddr {
        let sock = UdpSocket::bind("127.0.0.1:0").unwrap();
        let addr = sock.local_addr().unwrap();
        std::thread::spawn(move || {
            let mut client: Option<SocketAddr> = None;
            let mut buf = [0u8; 2048];
            let mut seed = 0x9E3779B97F4A7C15u64;
            sock.set_read_timeout(Some(Duration::from_secs(10))).unwrap();
            while let Ok((n, from)) = sock.recv_from(&mut buf) {
                seed ^= seed << 13;
                seed ^= seed >> 7;
                seed ^= seed << 17;
                let drop_it = (seed % 10_000) as f64 / 10_000.0 < loss;
                let to = if from == upstream {
                    match client {
                        Some(c) => c,
                        None => continue,
                    }
                } else {
                    client = Some(from);
                    upstream
                };
                // Never drop handshakes, so the test measures the data path.
                if !drop_it || buf[0] != kind::DATA {
                    let _ = sock.send_to(&buf[..n], to);
                }
            }
        });
        addr
    }

    /// Starts a listener behind a lossy proxy and returns the controller session, the
    /// controlled session, and the two recorders.
    fn lossy_pair(loss: f64) -> (Arc<Session>, Arc<Session>, Arc<Recorder>, Arc<Recorder>, Listener) {
        let controller_key = StaticKeypair::generate();
        let controlled_key = StaticKeypair::generate();
        let controlled_public = *controlled_key.public();
        let controlled = Arc::new(Recorder::default());
        let listener = Listener::start(
            0,
            controlled_key,
            Arc::new(Delegate { trusted: *controller_key.public(), handler: controlled.clone() }),
            SessionConfig::default(),
        )
        .unwrap();
        let proxy = lossy_proxy(SocketAddr::from(([127, 0, 0, 1], listener.local_port())), loss);
        let controller = Arc::new(Recorder::default());
        let (session, _) = connect(
            &[proxy],
            &controller_key,
            &controlled_public,
            b"",
            SessionConfig::default(),
            controller.clone(),
            Duration::from_secs(3),
        )
        .unwrap();
        let c = {
            let deadline = Instant::now() + Duration::from_secs(2);
            loop {
                if let Some(s) = listener.session() {
                    break s;
                }
                assert!(Instant::now() < deadline);
                std::thread::sleep(Duration::from_millis(5));
            }
        };
        (session, c, controller, controlled, listener)
    }

    /// Sends frames at 60 fps, the way the encoder does: it honours keyframe requests and
    /// shrinks its frames when the link reports a lower bitrate.
    fn stream_frames(c: &Session, controlled: &Recorder, count: u64, max_size: usize) {
        let want_key = Arc::new(AtomicBool::new(true));
        for i in 0..count {
            if controlled.count("keyframe") > 0 {
                controlled.log.lock().unwrap().retain(|l| l != "keyframe");
                want_key.store(true, Ordering::Relaxed);
            }
            let key = want_key.swap(false, Ordering::Relaxed);
            let bps = controlled
                .log
                .lock()
                .unwrap()
                .iter()
                .rev()
                .find_map(|l| l.strip_prefix("bitrate ")?.parse::<u64>().ok())
                .unwrap_or(12_000_000);
            let size = ((bps / 8 / 60) as usize).clamp(200, max_size);
            c.send_video(&frame(size + (i as usize % 7) * 50, i as u8), key, now_times()).unwrap();
            std::thread::sleep(Duration::from_millis(16));
        }
    }

    #[test]
    fn survives_ten_percent_loss() {
        let (session, c, controller, controlled, _listener) = lossy_pair(0.10);
        stream_frames(&c, &controlled, 240, 9_000);
        // Reliable input still arrives, all of it, in order.
        for i in 0..50 {
            session.send_input(format!("tap{i:02}").as_bytes(), true).unwrap();
        }
        assert!(controlled.wait_for(|l| l.iter().any(|s| s == "input tap49"), Duration::from_secs(3)));
        let taps: Vec<String> = controlled.log.lock().unwrap().iter().filter(|s| s.starts_with("input")).cloned().collect();
        assert_eq!(taps, (0..50).map(|i| format!("input tap{i:02}")).collect::<Vec<_>>());

        // Recovery takes a loss deadline or a keyframe at worst; give it time.
        let arrived = controller.wait_for(|l| l.iter().filter(|s| s.starts_with("video")).count() >= 225, Duration::from_secs(3));
        let delivered = controller.count("video");
        assert!(
            arrived,
            "only {delivered}/240 frames survived 10% loss; controller {:?}, controlled {:?}",
            session.stats(),
            c.stats()
        );
    }

    #[test]
    fn recovers_frames_beyond_parity_with_nacks() {
        // 20% loss on the data path exceeds what parity alone rebuilds for many frames,
        // so retransmissions have to cover the rest.
        let (session, c, controller, controlled, _listener) = lossy_pair(0.20);
        stream_frames(&c, &controlled, 120, 9_000);
        controller.wait_for(|l| l.iter().filter(|s| s.starts_with("video")).count() >= 90, Duration::from_secs(4));
        let stats = session.stats();
        let delivered = controller.count("video");
        // Frames are given up after about 70 ms, not 130 ms or more, so a few more are lost at this
        // extreme loss. Most arrive; the rest are not worth a stall.
        assert!(delivered >= 90, "only {delivered}/120 frames arrived at 20% loss; {stats:?} / {:?}", c.stats());
        assert!(stats.video.nacks > 0 || stats.video.recovered > 0, "recovery never ran: {stats:?}");
        assert!(c.stats().retransmits > 0 || stats.video.recovered > 0, "nothing was retransmitted: {:?}", c.stats());
    }

    #[test]
    fn closed_session_refuses_video() {
        let p = pair(SessionConfig::default(), None);
        let c = controlled_session(&p);
        c.close();
        assert!(matches!(c.send_video(&[1, 2, 3], true, now_times()), Err(Error::Closed)));
    }

    #[test]
    fn a_typical_keyframe_leaves_inside_the_queue_limit_on_a_healthy_link() {
        // Keyframes of 138-150 KB were common on hardware. One that takes longer than the queue limit
        // to leave gets the frames behind it dropped, and another keyframe is then asked for.
        const KEYFRAME_BYTES: u64 = 150_000;
        let lowest_healthy = pacing_rate(FLOOR_MIN_TARGET_BPS, SessionConfig::default().pacing_floor_bps);
        let drain_us = KEYFRAME_BYTES * 8 * 1_000_000 / lowest_healthy;
        assert!(drain_us < MAX_VIDEO_QUEUE_US, "a keyframe takes {drain_us} us to leave at {lowest_healthy} bit/s");
    }

    #[test]
    fn on_a_slow_link_the_pacer_follows_the_target_not_the_floor() {
        let floor = SessionConfig::default().pacing_floor_bps;
        assert_eq!(pacing_rate(2_000_000, floor), 8_000_000, "4x a low target, not the 40 Mbit/s floor");
        assert!(pacing_rate(FLOOR_MIN_TARGET_BPS - 1, floor) < floor);
    }

    #[test]
    fn network_queue_is_the_round_trip_above_its_baseline() {
        assert_eq!(network_queue_us(Some(12_000.0), Some(4_000)), 8_000);
        assert_eq!(network_queue_us(Some(3_000.0), Some(4_000)), 0, "never negative");
        assert_eq!(network_queue_us(None, Some(4_000)), 0, "no round trip yet");
        assert_eq!(network_queue_us(Some(3_000.0), None), 0, "no baseline yet");
    }

    #[test]
    fn the_round_trip_baseline_expires_so_a_longer_route_is_learned() {
        let first = rtt_base_after(None, 5_000, 0);
        assert_eq!(first, (5_000, 0));
        // A higher sample keeps the lowest one while it is fresh...
        assert_eq!(rtt_base_after(Some(first), 9_000, 1_000_000), first);
        // ...a lower one replaces it...
        let lower = rtt_base_after(Some(first), 4_000, 2_000_000);
        assert_eq!(lower, (4_000, 2_000_000));
        // ...and once the window has passed, the route's new delay is the baseline, so it no longer
        // reads as queuing.
        let expired = 2_000_000 + RTT_BASE_WINDOW_US;
        assert_eq!(rtt_base_after(Some(lower), 60_000, expired), (60_000, expired));
    }

    #[test]
    fn the_tuned_defaults_are_the_values_we_measured_with() {
        let c = SessionConfig::default();
        assert_eq!(c.video_queue_limit_us, 80_000);
        assert_eq!(c.pacing_floor_bps, 40_000_000);
    }

    #[test]
    fn the_pacing_floor_is_a_setting_and_the_target_still_wins_above_it() {
        assert_eq!(pacing_rate(10_000_000, 12_000_000), 40_000_000, "four times the target, when that is higher");
        assert_eq!(pacing_rate(10_000_000, 80_000_000), 80_000_000, "the floor, on a healthy link");
        assert_eq!(pacing_rate(20_000_000, 12_000_000), 80_000_000, "four times the target, when that is higher");
    }
}
