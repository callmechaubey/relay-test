// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.core

import java.nio.ByteBuffer

/**
 * Raw JNI surface of the Rust core (`core/` crate, loaded as libteleset_core.so).
 *
 * Handles returned here are owned pointers: wrap them ([Session], [Listener],
 * [CodeBook]) so each is released exactly once. Errors arrive as [CoreException].
 */
object NativeCore {
    init {
        System.loadLibrary("teleset_core")
        nativeInit()
    }

    fun version(): String = nativeVersion() ?: "unavailable"

    @JvmStatic private external fun nativeInit()
    @JvmStatic private external fun nativeVersion(): String?

    // Keys
    @JvmStatic external fun nativeGenerateKey(): ByteArray
    @JvmStatic external fun nativePublicKey(privateKey: ByteArray): ByteArray

    // Pairing
    @JvmStatic external fun nativeCodeBookNew(): Long
    @JvmStatic external fun nativeCodeBookFree(handle: Long)
    @JvmStatic external fun nativeCodeBookState(handle: Long): LongArray
    @JvmStatic external fun nativePairAsController(
        fd: Int, codeBook: Long, publicKey: ByteArray, name: String, addresses: Array<String>,
    ): PeerIdentity
    @JvmStatic external fun nativePairAsControlled(
        fd: Int, publicKey: ByteArray, name: String, addresses: Array<String>, ui: PairingUi,
    ): PeerIdentity

    // Sessions
    @JvmStatic external fun nativeListenerStart(
        port: Int, privateKey: ByteArray, delegate: ListenerDelegate, startBitrate: Int, minBitrate: Int, maxBitrate: Int,
    ): Long
    @JvmStatic external fun nativeListenerPort(handle: Long): Int
    @JvmStatic external fun nativeListenerSession(handle: Long): Long
    @JvmStatic external fun nativeListenerStop(handle: Long)
    /** Sets the video queue limit (microseconds) and the pacing floor (bits per second) for the next listener. */
    @JvmStatic external fun nativeSetTuning(queueLimitUs: Long, pacingFloorBps: Long)
    @JvmStatic external fun nativeConnect(
        addresses: Array<String>, privateKey: ByteArray, remotePublicKey: ByteArray, hello: ByteArray,
        callbacks: SessionCallbacks, startBitrate: Int, minBitrate: Int, maxBitrate: Int, timeoutMs: Int,
    ): Long
    @JvmStatic external fun nativeSessionReply(handle: Long): ByteArray
    /** [captureUs] and [encodedUs] are on this phone's monotonic clock; the core stamps the queue time. */
    @JvmStatic external fun nativeSessionSendVideo(
        handle: Long, buffer: ByteBuffer, offset: Int, length: Int, keyFrame: Boolean, captureUs: Long, encodedUs: Long,
    )
    @JvmStatic external fun nativeSessionSendAudio(handle: Long, buffer: ByteBuffer, offset: Int, length: Int, ptsUs: Long)
    @JvmStatic external fun nativeSessionSendInput(handle: Long, body: ByteArray, reliable: Boolean)
    @JvmStatic external fun nativeSessionSendMessage(handle: Long, body: ByteArray)
    @JvmStatic external fun nativeSessionRequestKeyFrame(handle: Long)
    @JvmStatic external fun nativeSessionStats(handle: Long): LongArray
    @JvmStatic external fun nativeSessionClose(handle: Long)
    @JvmStatic external fun nativeSessionRelease(handle: Long)
}

/** What each phone learns about the other during pairing. */
class PeerIdentity(val publicKey: ByteArray, val name: String, val addresses: Array<String>)

/** Blocking UI hooks for the controlled phone's side of pairing (called on the pairing thread). */
interface PairingUi {
    /** Waits for the user to type the 6-digit code; `null` cancels. */
    fun enterCode(): String?

    /** Asks "Trust <name> to control this phone?" and waits for the answer. */
    fun confirmTrust(controller: PeerIdentity): Boolean
}

/**
 * Session events, called on the core's network thread. Return quickly: hand work to
 * another thread. Buffers passed in are only valid during the call and must not be written.
 */
interface SessionCallbacks {
    /**
     * A complete frame, in order. The four times are on this phone's monotonic clock: capture,
     * encoder output, the sender's queue entry (on the other phone), and the moment the last
     * piece arrived here.
     */
    fun onVideoFrame(keyFrame: Boolean, captureUs: Long, encodedUs: Long, enqueuedUs: Long, completeUs: Long, data: ByteBuffer) {}
    fun onAudioFrame(ptsUs: Long, data: ByteBuffer) {}
    fun onInput(body: ByteArray) {}
    fun onMessage(body: ByteArray) {}
    fun onKeyframeRequest() {}
    fun onBitrate(bitsPerSecond: Int) {}

    /** [reason]: 0 closed here, 1 closed by the peer, 2 timed out, 3 replaced by a newer session. */
    fun onClosed(reason: Int) {}
}

/** The controlled phone's gatekeeper: decides who may connect. */
interface ListenerDelegate : SessionCallbacks {
    fun isTrusted(publicKey: ByteArray): Boolean

    /** A trusted controller connected with [hello]; return the reply payload, or `null` to refuse. */
    fun onSession(publicKey: ByteArray, hello: ByteArray): ByteArray?
}

class CoreException(message: String) : Exception(message) {
    /** Error kind from the core; see [Code]. */
    val code: Int = message.substringBefore('|').toIntOrNull() ?: Code.MALFORMED
    val detail: String = message.substringAfter('|')

    /** For [Code.LOCKED]: how long until pairing is allowed again. */
    val lockedForMs: Long get() = if (code == Code.LOCKED) detail.toLongOrNull() ?: 0 else 0

    object Code {
        const val MALFORMED = 1
        const val VERSION = 2
        const val CRYPTO = 3
        const val WRONG_CODE = 4
        const val LOCKED = 5
        const val DECLINED = 6
        const val UNTRUSTED = 7
        const val TIMEOUT = 8
        const val CLOSED = 9
        const val IO = 10
    }
}
