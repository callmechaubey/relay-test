// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.protocol

/**
 * Wire format between the app and the privileged helper, over a local (abstract
 * namespace) stream socket.
 *
 * Every message is a fixed 24-byte header followed by `length` payload bytes:
 *
 * ```
 * u8  type
 * u8  flags      (media: FLAG_KEY_FRAME / FLAG_CODEC_CONFIG)
 * u16 reserved   (must be 0)
 * u32 length     (payload bytes, <= MAX_PAYLOAD)
 * i64 ptsUs      (media capture time on this phone's monotonic clock; 0 for control)
 * i64 encodedUs  (when the encoder produced the frame, same clock; 0 for control)
 * ```
 *
 * All integers are big-endian. The helper only accepts connections whose peer
 * UID is the app's, so this format never faces the network directly; the network
 * protocol lives in the Rust core.
 */
object HelperProtocol {
    /** Bumped with the header layout: 2 added the encoder timestamp. */
    const val VERSION = 2

    /** Abstract-namespace socket the helper listens on. */
    const val SOCKET_NAME = "org.teleset.helper"

    const val HEADER_SIZE = 24

    /** Guards against a corrupt length prefix; a 1080p keyframe is well under this. */
    const val MAX_PAYLOAD = 8 * 1024 * 1024

    const val FLAG_KEY_FRAME = 0x01
    const val FLAG_CODEC_CONFIG = 0x02
}

/** Message type identifiers. Values are part of the wire format; never reuse one. */
object MessageType {
    // app -> helper
    const val HELLO = 0x01
    const val START_SESSION = 0x02
    const val STOP_SESSION = 0x03
    const val SET_BITRATE = 0x04
    const val REQUEST_KEY_FRAME = 0x05
    const val TOUCH = 0x06
    const val KEY = 0x07
    const val SET_SCREEN_POWER = 0x08
    const val HEARTBEAT = 0x09

    // helper -> app
    const val HELLO_ACK = 0x81
    const val VIDEO_CONFIG = 0x82
    const val VIDEO_FRAME = 0x83
    const val AUDIO_CONFIG = 0x84
    const val AUDIO_FRAME = 0x85
    const val SESSION_STOPPED = 0x86
    const val ERROR = 0x87
    /** Human-readable status for the controller to display (controlled -> controller). */
    const val NOTICE = 0x88

    fun isMedia(type: Int) = type == VIDEO_FRAME || type == AUDIO_FRAME
}

object VideoCodec {
    const val H264 = 1
    const val H265 = 2
}

object AudioCodec {
    const val OPUS = 1
}

class ProtocolException(message: String) : Exception(message)
