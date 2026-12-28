// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.protocol

import java.nio.ByteBuffer

/**
 * App messages carried over the encrypted phone-to-phone session (handshake
 * payloads, reliable messages and touch input) reuse the helper's control-message
 * encoding: one type byte followed by the [ControlCodec] payload. The controlled
 * app can then pass touch and key messages to the helper without re-encoding them.
 */
object SessionBody {
    fun encode(msg: ControlMessage): ByteArray {
        val payload = ControlCodec.encode(msg)
        return ByteArray(1 + payload.size).also {
            it[0] = msg.type.toByte()
            payload.copyInto(it, 1)
        }
    }

    /** Decodes a session body; throws [ProtocolException] on anything malformed. */
    fun decode(body: ByteArray): ControlMessage {
        if (body.isEmpty()) throw ProtocolException("empty session body")
        val type = body[0].toInt() and 0xFF
        if (MessageType.isMedia(type)) throw ProtocolException("media type in session body")
        return ControlCodec.decode(type, ByteBuffer.wrap(body, 1, body.size - 1).slice())
    }

    /**
     * Whether a touch/key body must be delivered reliably. Finger moves are
     * latest-wins (the next move carries the full pointer state); everything else
     * (downs, ups, cancels, keys) must arrive.
     */
    fun isReliableInput(msg: ControlMessage): Boolean =
        !(msg is ControlMessage.Touch && msg.action == ACTION_MOVE)

    /** `MotionEvent.ACTION_MOVE`, duplicated so this module stays free of Android. */
    const val ACTION_MOVE = 2
}
