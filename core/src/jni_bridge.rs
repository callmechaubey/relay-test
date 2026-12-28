// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

//! JNI entry points for `org.teleset.core.NativeCore`.
//!
//! Rules every entry point follows:
//! * Runs inside `catch_unwind`: a panic unwinding into the JVM is undefined behaviour.
//! * Errors become `org.teleset.core.CoreException("<code>|<message>")`.
//! * Native objects cross as `jlong` handles (boxed). The Kotlin wrappers guarantee
//!   each handle is released exactly once.
//! * Callbacks into Kotlin run on Rust network threads, which are attached to the JVM
//!   once and stay attached; every callback runs in its own local-reference frame so
//!   references can't pile up on those long-lived threads.

use crate::clock::monotonic_us;
use crate::error::Error;
use crate::noise::{KEY_LEN, PublicKey, StaticKeypair};
use crate::pairing::{self, CodeBook, CodeState, PeerIdentity};
use crate::session::{self, CloseReason, Listener, ListenerDelegate, Session, SessionConfig, SessionHandler};
use jni::objects::{GlobalRef, JByteArray, JByteBuffer, JClass, JMethodID, JObject, JObjectArray, JString, JValue};
use jni::signature::{Primitive, ReturnType};
use jni::sys::{JNI_FALSE, JNI_VERSION_1_6, jboolean, jint, jlong, jlongArray, jobject, jstring, jvalue};
use jni::{JNIEnv, JavaVM};
use std::cell::RefCell;
use std::net::{SocketAddr, TcpStream, ToSocketAddrs};
use std::os::fd::FromRawFd;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;
use zeroize::Zeroizing;

static JVM: OnceLock<JavaVM> = OnceLock::new();

const EXCEPTION_CLASS: &str = "org/teleset/core/CoreException";
const IDENTITY_CLASS: &str = "org/teleset/core/PeerIdentity";
const PAIRING_READ_TIMEOUT: Duration = Duration::from_secs(120);

#[unsafe(no_mangle)]
pub extern "system" fn JNI_OnLoad(vm: *mut jni::sys::JavaVM, _reserved: *mut std::ffi::c_void) -> jint {
    // SAFETY: the JVM passes a valid JavaVM pointer that outlives the library.
    if let Ok(vm) = unsafe { JavaVM::from_raw(vm) } {
        let _ = JVM.set(vm);
    }
    JNI_VERSION_1_6
}

// ---------------------------------------------------------------------------
// Plumbing
// ---------------------------------------------------------------------------

fn error_code(e: &Error) -> i32 {
    match e {
        Error::Malformed(_) => 1,
        Error::Version(_) => 2,
        Error::Crypto => 3,
        Error::WrongCode => 4,
        Error::Locked(_) => 5,
        Error::Declined => 6,
        Error::Untrusted => 7,
        Error::Timeout => 8,
        Error::Closed => 9,
        Error::Io(_) => 10,
    }
}

fn throw(env: &mut JNIEnv, e: &Error) {
    let detail = match e {
        Error::Locked(ms) => ms.to_string(),
        other => other.to_string(),
    };
    let _ = env.throw_new(EXCEPTION_CLASS, format!("{}|{}", error_code(e), detail));
}

/// Runs `body`, turning errors and panics into Java exceptions and returning `default`.
fn guard<'a, T>(env: &mut JNIEnv<'a>, default: T, body: impl FnOnce(&mut JNIEnv<'a>) -> Result<T, Error>) -> T {
    match catch_unwind(AssertUnwindSafe(|| body(env))) {
        Ok(Ok(v)) => v,
        Ok(Err(e)) => {
            if !env.exception_check().unwrap_or(false) {
                throw(env, &e);
            }
            default
        }
        Err(_) => {
            let _ = env.throw_new(EXCEPTION_CLASS, "1|internal error in teleset-core");
            default
        }
    }
}

fn jni_err(_: jni::errors::Error) -> Error {
    Error::Malformed("JNI call failed")
}

fn bytes(env: &mut JNIEnv, array: &JByteArray) -> Result<Vec<u8>, Error> {
    env.convert_byte_array(array).map_err(jni_err)
}

fn key32(env: &mut JNIEnv, array: &JByteArray) -> Result<[u8; KEY_LEN], Error> {
    let v = Zeroizing::new(bytes(env, array)?);
    v.as_slice().try_into().map_err(|_| Error::Malformed("key must be 32 bytes"))
}

fn new_bytes<'a>(env: &mut JNIEnv<'a>, data: &[u8]) -> Result<JByteArray<'a>, Error> {
    env.byte_array_from_slice(data).map_err(jni_err)
}

fn strings(env: &mut JNIEnv, array: &JObjectArray) -> Result<Vec<String>, Error> {
    let n = env.get_array_length(array).map_err(jni_err)?;
    let mut out = Vec::with_capacity(n as usize);
    for i in 0..n {
        let item: JString = env.get_object_array_element(array, i).map_err(jni_err)?.into();
        out.push(env.get_string(&item).map_err(jni_err)?.into());
    }
    Ok(out)
}

fn to_handle<T>(value: T) -> jlong {
    Box::into_raw(Box::new(value)) as jlong
}

/// # Safety
/// `handle` must come from `to_handle::<T>` and not have been released.
unsafe fn handle_ref<'a, T>(handle: jlong) -> Result<&'a T, Error> {
    if handle == 0 {
        return Err(Error::Closed);
    }
    // SAFETY: guaranteed by the caller.
    Ok(unsafe { &*(handle as *const T) })
}

/// # Safety
/// As for `handle_ref`; the handle is invalid afterwards.
unsafe fn release<T>(handle: jlong) {
    if handle != 0 {
        // SAFETY: guaranteed by the caller.
        drop(unsafe { Box::from_raw(handle as *mut T) });
    }
}

// ---------------------------------------------------------------------------
// Version and keys
// ---------------------------------------------------------------------------

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_teleset_core_NativeCore_nativeInit(_env: JNIEnv, _class: JClass) {
    let _ = catch_unwind(|| {
        #[cfg(target_os = "android")]
        android_logger::init_once(
            android_logger::Config::default().with_tag("teleset-core").with_max_level(log::LevelFilter::Info),
        );
        log::info!("{}", crate::version_string());
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_teleset_core_NativeCore_nativeVersion(mut env: JNIEnv, _class: JClass) -> jstring {
    guard(&mut env, std::ptr::null_mut(), |env| Ok(env.new_string(crate::version_string()).map_err(jni_err)?.into_raw()))
}

/// Returns a fresh 32-byte private key. Kotlin encrypts it with the Keystore.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_teleset_core_NativeCore_nativeGenerateKey(mut env: JNIEnv, _class: JClass) -> jobject {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let kp = StaticKeypair::generate();
        Ok(new_bytes(env, kp.private_bytes().as_ref())?.into_raw())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_teleset_core_NativeCore_nativePublicKey(
    mut env: JNIEnv,
    _class: JClass,
    private: JByteArray,
) -> jobject {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let kp = StaticKeypair::from_private(&Zeroizing::new(key32(env, &private)?));
        Ok(new_bytes(env, kp.public())?.into_raw())
    })
}

// ---------------------------------------------------------------------------
// Pairing
// ---------------------------------------------------------------------------

fn identity_from_java(
    env: &mut JNIEnv,
    public: &JByteArray,
    name: &JString,
    addresses: &JObjectArray,
) -> Result<PeerIdentity, Error> {
    Ok(PeerIdentity {
        public: key32(env, public)?,
        name: env.get_string(name).map_err(jni_err)?.into(),
        addresses: strings(env, addresses)?,
    })
}

fn identity_to_java<'a>(env: &mut JNIEnv<'a>, id: &PeerIdentity) -> Result<JObject<'a>, Error> {
    let public = new_bytes(env, &id.public)?;
    let name = env.new_string(&id.name).map_err(jni_err)?;
    let string_class = env.find_class("java/lang/String").map_err(jni_err)?;
    let addresses = env.new_object_array(id.addresses.len() as i32, &string_class, JObject::null()).map_err(jni_err)?;
    for (i, a) in id.addresses.iter().enumerate() {
        let s = env.new_string(a).map_err(jni_err)?;
        env.set_object_array_element(&addresses, i as i32, s).map_err(jni_err)?;
    }
    env.new_object(
        IDENTITY_CLASS,
        "([BLjava/lang/String;[Ljava/lang/String;)V",
        &[JValue::Object(&public), JValue::Object(&name), JValue::Object(&addresses)],
    )
    .map_err(jni_err)
}

/// Takes ownership of a connected TCP socket's descriptor (from `ParcelFileDescriptor.detachFd()`).
fn stream_from_fd(fd: jint) -> Result<TcpStream, Error> {
    if fd < 0 {
        return Err(Error::Malformed("bad socket descriptor"));
    }
    // SAFETY: Kotlin detached this descriptor and hands us sole ownership.
    let stream = unsafe { TcpStream::from_raw_fd(fd) };
    stream.set_read_timeout(Some(PAIRING_READ_TIMEOUT))?;
    stream.set_nodelay(true)?;
    Ok(stream)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_teleset_core_NativeCore_nativeCodeBookNew(_env: JNIEnv, _class: JClass) -> jlong {
    to_handle(Mutex::new(CodeBook::new(monotonic_us() / 1000)))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_teleset_core_NativeCore_nativeCodeBookFree(_env: JNIEnv, _class: JClass, handle: jlong) {
    // SAFETY: Kotlin releases each handle exactly once.
    unsafe { release::<Mutex<CodeBook>>(handle) };
}

/// Returns `[kind, code, remainingMs]`: kind 0 = active, 1 = frozen, 2 = locked.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_teleset_core_NativeCore_nativeCodeBookState(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jlongArray {
    guard(&mut env, std::ptr::null_mut(), |env| {
        // SAFETY: a live CodeBook handle.
        let book = unsafe { handle_ref::<Mutex<CodeBook>>(handle)? };
        let values = match book.lock().unwrap().state(monotonic_us() / 1000) {
            CodeState::Active { code, remaining_ms } => [0, code.parse().unwrap_or(0), remaining_ms as i64],
            CodeState::Frozen { code } => [1, code.parse().unwrap_or(0), 0],
            CodeState::Locked { remaining_ms } => [2, 0, remaining_ms as i64],
        };
        let out = env.new_long_array(3).map_err(jni_err)?;
        env.set_long_array_region(&out, 0, &values).map_err(jni_err)?;
        Ok(out.into_raw())
    })
}

/// Controller side of pairing, on an accepted connection. Blocks until done.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_teleset_core_NativeCore_nativePairAsController<'a>(
    mut env: JNIEnv<'a>,
    _class: JClass<'a>,
    fd: jint,
    code_book: jlong,
    public: JByteArray<'a>,
    name: JString<'a>,
    addresses: JObjectArray<'a>,
) -> jobject {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let mut stream = stream_from_fd(fd)?;
        let me = identity_from_java(env, &public, &name, &addresses)?;
        // SAFETY: a live CodeBook handle.
        let book = unsafe { handle_ref::<Mutex<CodeBook>>(code_book)? };
        let peer = pairing::pair_as_controller(&mut stream, &me, book, || monotonic_us() / 1000)?;
        Ok(identity_to_java(env, &peer)?.into_raw())
    })
}

/// Controlled side of pairing, on a connection to the controller. Blocks until done.
/// `ui` implements `PairingUi`: `enterCode(): String?` and `confirmTrust(PeerIdentity): Boolean`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_teleset_core_NativeCore_nativePairAsControlled<'a>(
    mut env: JNIEnv<'a>,
    _class: JClass<'a>,
    fd: jint,
    public: JByteArray<'a>,
    name: JString<'a>,
    addresses: JObjectArray<'a>,
    ui: JObject<'a>,
) -> jobject {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let mut stream = stream_from_fd(fd)?;
        let me = identity_from_java(env, &public, &name, &addresses)?;
        let cell = RefCell::new(&mut *env);
        let enter_code = || -> Option<String> {
            let mut env = cell.borrow_mut();
            let v = env.call_method(&ui, "enterCode", "()Ljava/lang/String;", &[]).ok()?.l().ok()?;
            if v.is_null() {
                return None;
            }
            env.get_string(&JString::from(v)).ok().map(Into::into)
        };
        let confirm = |peer: &PeerIdentity| -> bool {
            let mut env = cell.borrow_mut();
            let Ok(obj) = identity_to_java(&mut env, peer) else { return false };
            env.call_method(&ui, "confirmTrust", "(Lorg/teleset/core/PeerIdentity;)Z", &[JValue::Object(&obj)])
                .and_then(|v| v.z())
                .unwrap_or(false)
        };
        let result = pairing::pair_as_controlled(&mut stream, &me, enter_code, confirm);
        let env = cell.into_inner();
        if env.exception_check().unwrap_or(false) {
            return Err(Error::Closed);
        }
        Ok(identity_to_java(env, &result?)?.into_raw())
    })
}

// ---------------------------------------------------------------------------
// Sessions: callbacks into Kotlin
// ---------------------------------------------------------------------------

/// Method IDs of `SessionCallbacks`, looked up once per callback object.
struct Methods {
    on_video: JMethodID,
    on_audio: JMethodID,
    on_input: JMethodID,
    on_message: JMethodID,
    on_keyframe: JMethodID,
    on_bitrate: JMethodID,
    on_closed: JMethodID,
    is_trusted: Option<JMethodID>,
    on_session: Option<JMethodID>,
}

struct JavaHandler {
    callbacks: GlobalRef,
    methods: Methods,
}

impl JavaHandler {
    fn new(env: &mut JNIEnv, callbacks: &JObject, delegate: bool) -> Result<Self, Error> {
        let class = env.get_object_class(callbacks).map_err(jni_err)?;
        let mut id = |name: &str, sig: &str| env.get_method_id(&class, name, sig).map_err(jni_err);
        let methods = Methods {
            on_video: id("onVideoFrame", "(ZJJJJLjava/nio/ByteBuffer;)V")?,
            on_audio: id("onAudioFrame", "(JLjava/nio/ByteBuffer;)V")?,
            on_input: id("onInput", "([B)V")?,
            on_message: id("onMessage", "([B)V")?,
            on_keyframe: id("onKeyframeRequest", "()V")?,
            on_bitrate: id("onBitrate", "(I)V")?,
            on_closed: id("onClosed", "(I)V")?,
            is_trusted: if delegate { Some(id("isTrusted", "([B)Z")?) } else { None },
            on_session: if delegate { Some(id("onSession", "([B[B)[B")?) } else { None },
        };
        Ok(Self { callbacks: env.new_global_ref(callbacks).map_err(jni_err)?, methods })
    }

    /// Runs `f` with an attached env inside a fresh local frame; swallows (and logs)
    /// any Java exception so the network thread survives a buggy callback.
    fn call<R: Default>(&self, f: impl FnOnce(&mut JNIEnv) -> Result<R, jni::errors::Error>) -> R {
        let Some(vm) = JVM.get() else { return R::default() };
        let Ok(mut env) = vm.attach_current_thread_permanently() else { return R::default() };
        let out = env.with_local_frame(16, |env| f(env));
        if env.exception_check().unwrap_or(false) {
            let _ = env.exception_describe();
            let _ = env.exception_clear();
        }
        out.unwrap_or_default()
    }

    fn void(&self, env: &mut JNIEnv, method: JMethodID, args: &[jvalue]) -> Result<(), jni::errors::Error> {
        // SAFETY: method IDs were resolved on this object's class with matching signatures.
        unsafe { env.call_method_unchecked(&self.callbacks, method, ReturnType::Primitive(Primitive::Void), args) }?;
        Ok(())
    }

    fn direct_buffer<'a>(env: &mut JNIEnv<'a>, data: &[u8]) -> Result<JByteBuffer<'a>, jni::errors::Error> {
        // SAFETY: the buffer aliases `data`, which outlives the callback; Kotlin must
        // consume it synchronously and never write to it.
        unsafe { env.new_direct_byte_buffer(data.as_ptr() as *mut u8, data.len()) }
    }
}

impl SessionHandler for JavaHandler {
    fn on_video_frame(&self, key_frame: bool, timing: &crate::session::FrameTiming, data: &[u8]) {
        self.call(|env| {
            let buf = Self::direct_buffer(env, data)?;
            self.void(
                env,
                self.methods.on_video,
                &[
                    JValue::Bool(key_frame as jboolean).as_jni(),
                    JValue::Long(timing.capture_us as jlong).as_jni(),
                    JValue::Long(timing.encoded_us as jlong).as_jni(),
                    JValue::Long(timing.enqueued_us as jlong).as_jni(),
                    JValue::Long(timing.complete_us as jlong).as_jni(),
                    JValue::Object(&buf).as_jni(),
                ],
            )
        })
    }

    fn on_audio_frame(&self, pts_us: u64, data: &[u8]) {
        self.call(|env| {
            let buf = Self::direct_buffer(env, data)?;
            self.void(env, self.methods.on_audio, &[JValue::Long(pts_us as jlong).as_jni(), JValue::Object(&buf).as_jni()])
        })
    }

    fn on_input(&self, body: &[u8]) {
        self.call(|env| {
            let arr = env.byte_array_from_slice(body)?;
            self.void(env, self.methods.on_input, &[JValue::Object(&arr).as_jni()])
        })
    }

    fn on_message(&self, body: &[u8]) {
        self.call(|env| {
            let arr = env.byte_array_from_slice(body)?;
            self.void(env, self.methods.on_message, &[JValue::Object(&arr).as_jni()])
        })
    }

    fn on_keyframe_request(&self) {
        self.call(|env| self.void(env, self.methods.on_keyframe, &[]))
    }

    fn on_bitrate(&self, bits_per_second: u32) {
        self.call(|env| {
            self.void(env, self.methods.on_bitrate, &[JValue::Int(bits_per_second.min(i32::MAX as u32) as jint).as_jni()])
        })
    }

    fn on_closed(&self, reason: CloseReason) {
        let code = match reason {
            CloseReason::Local => 0,
            CloseReason::PeerClosed => 1,
            CloseReason::Timeout => 2,
            CloseReason::Replaced => 3,
        };
        self.call(|env| self.void(env, self.methods.on_closed, &[JValue::Int(code).as_jni()]))
    }
}

/// The controlled phone's listener delegate: trust checks plus session callbacks.
struct JavaDelegate {
    handler: Arc<JavaHandler>,
}

impl ListenerDelegate for JavaDelegate {
    fn is_trusted(&self, peer: &PublicKey) -> bool {
        let h = &self.handler;
        h.call(|env| {
            let arr = env.byte_array_from_slice(peer)?;
            // SAFETY: resolved with signature ([B)Z on this object's class.
            let v = unsafe {
                env.call_method_unchecked(
                    &h.callbacks,
                    h.methods.is_trusted.unwrap(),
                    ReturnType::Primitive(Primitive::Boolean),
                    &[JValue::Object(&arr).as_jni()],
                )
            }?;
            Ok(v.z().unwrap_or(false))
        })
    }

    fn on_session(&self, peer: &PublicKey, hello: &[u8]) -> Option<(Vec<u8>, Arc<dyn SessionHandler>)> {
        let h = &self.handler;
        let reply: Option<Vec<u8>> = h.call(|env| {
            let p = env.byte_array_from_slice(peer)?;
            let m = env.byte_array_from_slice(hello)?;
            // SAFETY: resolved with signature ([B[B)[B on this object's class.
            let v = unsafe {
                env.call_method_unchecked(
                    &h.callbacks,
                    h.methods.on_session.unwrap(),
                    ReturnType::Array,
                    &[JValue::Object(&p).as_jni(), JValue::Object(&m).as_jni()],
                )
            }?
            .l()?;
            if v.is_null() {
                return Ok(None);
            }
            Ok(Some(env.convert_byte_array(JByteArray::from(v))?))
        });
        reply.map(|r| (r, self.handler.clone() as Arc<dyn SessionHandler>))
    }
}

// ---------------------------------------------------------------------------
// Sessions: entry points
// ---------------------------------------------------------------------------

struct SessionHandle {
    session: Arc<Session>,
    reply: Vec<u8>,
}

/// Tuning set by the app (see `nativeSetTuning`). Starts at the values the defaults use.
static TUNING_QUEUE_LIMIT_US: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(80_000);
static TUNING_PACING_FLOOR_BPS: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(40_000_000);

fn config(start: jint, min: jint, max: jint) -> SessionConfig {
    SessionConfig {
        start_bitrate: start.max(1) as u32,
        min_bitrate: min.max(1) as u32,
        max_bitrate: max.max(min).max(1) as u32,
        video_queue_limit_us: TUNING_QUEUE_LIMIT_US.load(std::sync::atomic::Ordering::Relaxed),
        pacing_floor_bps: TUNING_PACING_FLOOR_BPS.load(std::sync::atomic::Ordering::Relaxed),
        ..SessionConfig::default()
    }
}

/// Sets the tuning the next listener uses. Values are clamped to sane ranges. Only the debug build
/// calls this, with values from a file on the phone (see the app's `DebugTuning`).
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_teleset_core_NativeCore_nativeSetTuning(
    _env: JNIEnv,
    _class: JClass,
    queue_limit_us: jlong,
    pacing_floor_bps: jlong,
) {
    let queue = queue_limit_us.clamp(20_000, 10_000_000) as u64;
    let floor = pacing_floor_bps.clamp(2_000_000, 400_000_000) as u64;
    TUNING_QUEUE_LIMIT_US.store(queue, std::sync::atomic::Ordering::Relaxed);
    TUNING_PACING_FLOOR_BPS.store(floor, std::sync::atomic::Ordering::Relaxed);
}

/// Controlled: starts listening. `delegate` implements `ListenerDelegate`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_teleset_core_NativeCore_nativeListenerStart<'a>(
    mut env: JNIEnv<'a>,
    _class: JClass<'a>,
    port: jint,
    private: JByteArray<'a>,
    delegate: JObject<'a>,
    start_bitrate: jint,
    min_bitrate: jint,
    max_bitrate: jint,
) -> jlong {
    guard(&mut env, 0, |env| {
        let key = StaticKeypair::from_private(&Zeroizing::new(key32(env, &private)?));
        let handler = Arc::new(JavaHandler::new(env, &delegate, true)?);
        let listener = Listener::start(
            port.clamp(0, u16::MAX as i32) as u16,
            key,
            Arc::new(JavaDelegate { handler }),
            config(start_bitrate, min_bitrate, max_bitrate),
        )?;
        Ok(to_handle(listener))
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_teleset_core_NativeCore_nativeListenerPort(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jint {
    guard(&mut env, 0, |_| {
        // SAFETY: a live Listener handle.
        Ok(unsafe { handle_ref::<Listener>(handle)? }.local_port() as jint)
    })
}

/// Returns a handle to the current session (release it with `nativeSessionRelease`), or 0.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_teleset_core_NativeCore_nativeListenerSession(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jlong {
    guard(&mut env, 0, |_| {
        // SAFETY: a live Listener handle.
        let listener = unsafe { handle_ref::<Listener>(handle)? };
        Ok(listener.session().map_or(0, |s| to_handle(SessionHandle { session: s, reply: Vec::new() })))
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_teleset_core_NativeCore_nativeListenerStop(_env: JNIEnv, _class: JClass, handle: jlong) {
    let _ = catch_unwind(|| {
        // SAFETY: Kotlin releases each handle exactly once. Dropping stops the thread.
        unsafe { release::<Listener>(handle) };
    });
}

/// Controller: connects to any of `addresses` ("host:port"). Blocks up to `timeoutMs`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_teleset_core_NativeCore_nativeConnect<'a>(
    mut env: JNIEnv<'a>,
    _class: JClass<'a>,
    addresses: JObjectArray<'a>,
    private: JByteArray<'a>,
    remote: JByteArray<'a>,
    hello: JByteArray<'a>,
    callbacks: JObject<'a>,
    start_bitrate: jint,
    min_bitrate: jint,
    max_bitrate: jint,
    timeout_ms: jint,
) -> jlong {
    guard(&mut env, 0, |env| {
        let mut candidates: Vec<SocketAddr> = Vec::new();
        for a in strings(env, &addresses)? {
            // Names (e.g. MagicDNS) resolve here; unresolvable ones are skipped.
            if let Ok(resolved) = a.to_socket_addrs() {
                candidates.extend(resolved);
            }
        }
        let key = StaticKeypair::from_private(&Zeroizing::new(key32(env, &private)?));
        let remote = key32(env, &remote)?;
        let hello = bytes(env, &hello)?;
        let handler = Arc::new(JavaHandler::new(env, &callbacks, false)?);
        let (session, reply) = session::connect(
            &candidates,
            &key,
            &remote,
            &hello,
            config(start_bitrate, min_bitrate, max_bitrate),
            handler,
            Duration::from_millis(timeout_ms.max(100) as u64),
        )?;
        Ok(to_handle(SessionHandle { session, reply }))
    })
}

/// The controlled phone's handshake reply payload (controller side).
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_teleset_core_NativeCore_nativeSessionReply(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jobject {
    guard(&mut env, std::ptr::null_mut(), |env| {
        // SAFETY: a live SessionHandle.
        let h = unsafe { handle_ref::<SessionHandle>(handle)? };
        Ok(new_bytes(env, &h.reply)?.into_raw())
    })
}

fn direct_slice<'a>(env: &mut JNIEnv, buf: &JByteBuffer, offset: jint, length: jint) -> Result<&'a [u8], Error> {
    let ptr = env.get_direct_buffer_address(buf).map_err(|_| Error::Malformed("buffer must be direct"))?;
    let cap = env.get_direct_buffer_capacity(buf).map_err(jni_err)?;
    let (offset, length) = (offset as usize, length as usize);
    if offset.checked_add(length).is_none_or(|end| end > cap) {
        return Err(Error::Malformed("buffer range out of bounds"));
    }
    // SAFETY: bounds checked against the buffer's capacity; the caller keeps the
    // buffer alive and unmodified for the duration of this JNI call.
    Ok(unsafe { std::slice::from_raw_parts(ptr.add(offset), length) })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_teleset_core_NativeCore_nativeSessionSendVideo(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    buffer: JByteBuffer,
    offset: jint,
    length: jint,
    key_frame: jboolean,
    capture_us: jlong,
    encoded_us: jlong,
) {
    guard(&mut env, (), |env| {
        // SAFETY: a live SessionHandle.
        let h = unsafe { handle_ref::<SessionHandle>(handle)? };
        let data = direct_slice(env, &buffer, offset, length)?;
        let times = crate::video::FrameTimes {
            capture_us: capture_us as u64,
            encoded_us: encoded_us as u64,
            enqueued_us: 0, // stamped by the session when the frame is queued
        };
        h.session.send_video(data, key_frame != JNI_FALSE, times)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_teleset_core_NativeCore_nativeSessionSendAudio(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    buffer: JByteBuffer,
    offset: jint,
    length: jint,
    pts_us: jlong,
) {
    guard(&mut env, (), |env| {
        // SAFETY: a live SessionHandle.
        let h = unsafe { handle_ref::<SessionHandle>(handle)? };
        let data = direct_slice(env, &buffer, offset, length)?;
        h.session.send_audio(pts_us as u64, data)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_teleset_core_NativeCore_nativeSessionSendInput(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    body: JByteArray,
    reliable: jboolean,
) {
    guard(&mut env, (), |env| {
        // SAFETY: a live SessionHandle.
        let h = unsafe { handle_ref::<SessionHandle>(handle)? };
        let body = bytes(env, &body)?;
        h.session.send_input(&body, reliable != JNI_FALSE)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_teleset_core_NativeCore_nativeSessionSendMessage(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    body: JByteArray,
) {
    guard(&mut env, (), |env| {
        // SAFETY: a live SessionHandle.
        let h = unsafe { handle_ref::<SessionHandle>(handle)? };
        let body = bytes(env, &body)?;
        h.session.send_message(&body)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_teleset_core_NativeCore_nativeSessionRequestKeyFrame(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    guard(&mut env, (), |_| {
        // SAFETY: a live SessionHandle.
        unsafe { handle_ref::<SessionHandle>(handle)? }.session.request_keyframe()
    })
}

/// `[rttUs, clockOffsetUs, bitrate, lossPpm, queueDelayUs, framesDelivered, framesRecovered,
/// framesLost, framesLate, nacksSent, retransmits]`
#[unsafe(no_mangle)]
pub extern "system" fn Java_org_teleset_core_NativeCore_nativeSessionStats(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jlongArray {
    guard(&mut env, std::ptr::null_mut(), |env| {
        // SAFETY: a live SessionHandle.
        let s = unsafe { handle_ref::<SessionHandle>(handle)? }.session.stats();
        let values = [
            s.rtt_us as i64,
            s.clock_offset_us,
            s.bitrate as i64,
            (s.loss as f64 * 1e6) as i64,
            s.queue_delay_us as i64,
            s.video.delivered as i64,
            s.video.recovered as i64,
            s.video.lost as i64,
            s.video.late as i64,
            s.video.nacks as i64,
            s.retransmits as i64,
        ];
        let out = env.new_long_array(values.len() as i32).map_err(jni_err)?;
        env.set_long_array_region(&out, 0, &values).map_err(jni_err)?;
        Ok(out.into_raw())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_teleset_core_NativeCore_nativeSessionClose(mut env: JNIEnv, _class: JClass, handle: jlong) {
    guard(&mut env, (), |_| {
        // SAFETY: a live SessionHandle.
        unsafe { handle_ref::<SessionHandle>(handle)? }.session.close();
        Ok(())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_org_teleset_core_NativeCore_nativeSessionRelease(_env: JNIEnv, _class: JClass, handle: jlong) {
    let _ = catch_unwind(|| {
        // SAFETY: Kotlin releases each handle exactly once.
        unsafe { release::<SessionHandle>(handle) };
    });
}
