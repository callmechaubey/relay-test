// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.protocol

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

data class SessionConfig(
    /** Cap on the long edge of the video, in pixels (e.g. 1920). */
    val maxSize: Int,
    val maxFps: Int,
    val bitrate: Int,
    val videoCodec: Int,
    val audio: Boolean,
    val screenOff: Boolean,
)

/** One finger of a touch event, in video-frame pixel coordinates. [pressure] is 0..1. */
data class Pointer(val id: Int, val x: Int, val y: Int, val pressure: Float)

/** Every non-media message. Media frames bypass this to avoid per-frame allocation. */
sealed class ControlMessage(val type: Int) {
    // app -> helper
    data class Hello(val version: Int) : ControlMessage(MessageType.HELLO)
    data class StartSession(val config: SessionConfig) : ControlMessage(MessageType.START_SESSION)
    data object StopSession : ControlMessage(MessageType.STOP_SESSION)
    data class SetBitrate(val bitsPerSecond: Int) : ControlMessage(MessageType.SET_BITRATE)
    data object RequestKeyFrame : ControlMessage(MessageType.REQUEST_KEY_FRAME)

    /**
     * Mirrors an Android MotionEvent: [action] is `MotionEvent.getActionMasked()`,
     * [actionIndex] selects the pointer that went down/up, and [pointers] holds every
     * finger currently on the screen. [frameWidth]/[frameHeight] are the video size the
     * controller saw, so the helper can drop events that raced a rotation.
     */
    data class Touch(
        val action: Int,
        val actionIndex: Int,
        val frameWidth: Int,
        val frameHeight: Int,
        val pointers: List<Pointer>,
    ) : ControlMessage(MessageType.TOUCH)

    data class Key(val action: Int, val keyCode: Int, val repeat: Int, val metaState: Int) :
        ControlMessage(MessageType.KEY)

    data class SetScreenPower(val on: Boolean) : ControlMessage(MessageType.SET_SCREEN_POWER)
    data object Heartbeat : ControlMessage(MessageType.HEARTBEAT)

    // helper -> app
    data class HelloAck(val version: Int, val sdkInt: Int, val deviceName: String) :
        ControlMessage(MessageType.HELLO_ACK)

    data class VideoConfig(val codec: Int, val width: Int, val height: Int) :
        ControlMessage(MessageType.VIDEO_CONFIG)

    data class AudioConfig(val codec: Int, val sampleRate: Int, val channels: Int) :
        ControlMessage(MessageType.AUDIO_CONFIG)

    data class SessionStopped(val reason: String) : ControlMessage(MessageType.SESSION_STOPPED)
    data class Error(val message: String) : ControlMessage(MessageType.ERROR)
    data class Notice(val text: String) : ControlMessage(MessageType.NOTICE)
}

object ControlCodec {
    const val MAX_POINTERS = 16
    const val MAX_STRING_BYTES = 256

    private const val SESSION_FLAG_AUDIO = 0x01
    private const val SESSION_FLAG_SCREEN_OFF = 0x02

    fun encode(msg: ControlMessage): ByteArray {
        val buf = ByteBuffer.allocate(payloadSize(msg))
        when (msg) {
            is ControlMessage.Hello -> buf.putShort(msg.version.toShort())
            is ControlMessage.StartSession -> with(msg.config) {
                buf.putShort(maxSize.toShort()).putShort(maxFps.toShort()).putInt(bitrate)
                buf.put(videoCodec.toByte())
                var flags = 0
                if (audio) flags = flags or SESSION_FLAG_AUDIO
                if (screenOff) flags = flags or SESSION_FLAG_SCREEN_OFF
                buf.put(flags.toByte())
            }
            ControlMessage.StopSession, ControlMessage.RequestKeyFrame, ControlMessage.Heartbeat -> Unit
            is ControlMessage.SetBitrate -> buf.putInt(msg.bitsPerSecond)
            is ControlMessage.Touch -> {
                require(msg.pointers.size in 1..MAX_POINTERS) { "pointer count ${msg.pointers.size}" }
                buf.put(msg.action.toByte()).put(msg.actionIndex.toByte())
                buf.putShort(msg.frameWidth.toShort()).putShort(msg.frameHeight.toShort())
                buf.put(msg.pointers.size.toByte())
                for (p in msg.pointers) {
                    buf.put(p.id.toByte())
                    buf.putShort(p.x.coerceIn(0, 0xFFFF).toShort())
                    buf.putShort(p.y.coerceIn(0, 0xFFFF).toShort())
                    buf.putShort((p.pressure.coerceIn(0f, 1f) * 0xFFFF).toInt().toShort())
                }
            }
            is ControlMessage.Key -> buf.put(msg.action.toByte()).putInt(msg.keyCode).putInt(msg.repeat).putInt(msg.metaState)
            is ControlMessage.SetScreenPower -> buf.put(if (msg.on) 1 else 0)
            is ControlMessage.HelloAck -> {
                buf.putShort(msg.version.toShort()).putShort(msg.sdkInt.toShort())
                putString(buf, msg.deviceName)
            }
            is ControlMessage.VideoConfig -> buf.put(msg.codec.toByte()).putShort(msg.width.toShort()).putShort(msg.height.toShort())
            is ControlMessage.AudioConfig -> buf.put(msg.codec.toByte()).putInt(msg.sampleRate).put(msg.channels.toByte())
            is ControlMessage.SessionStopped -> putString(buf, msg.reason)
            is ControlMessage.Error -> putString(buf, msg.message)
            is ControlMessage.Notice -> putString(buf, msg.text)
        }
        check(!buf.hasRemaining()) { "payloadSize mismatch for ${msg::class.simpleName}" }
        return buf.array()
    }

    /** Decodes a control payload. Rejects anything malformed rather than guessing. */
    fun decode(type: Int, payload: ByteBuffer): ControlMessage {
        try {
            val msg = decodeUnchecked(type, payload)
            if (payload.hasRemaining()) throw ProtocolException("trailing bytes in type 0x${type.toString(16)}")
            return msg
        } catch (e: java.nio.BufferUnderflowException) {
            throw ProtocolException("truncated payload for type 0x${type.toString(16)}")
        }
    }

    private fun decodeUnchecked(type: Int, b: ByteBuffer): ControlMessage = when (type) {
        MessageType.HELLO -> ControlMessage.Hello(b.u16())
        MessageType.START_SESSION -> {
            val maxSize = b.u16()
            val maxFps = b.u16()
            val bitrate = b.int
            val codec = b.u8()
            val flags = b.u8()
            ControlMessage.StartSession(
                SessionConfig(
                    maxSize = maxSize,
                    maxFps = maxFps,
                    bitrate = bitrate,
                    videoCodec = codec,
                    audio = flags and SESSION_FLAG_AUDIO != 0,
                    screenOff = flags and SESSION_FLAG_SCREEN_OFF != 0,
                ),
            )
        }
        MessageType.STOP_SESSION -> ControlMessage.StopSession
        MessageType.SET_BITRATE -> ControlMessage.SetBitrate(b.int)
        MessageType.REQUEST_KEY_FRAME -> ControlMessage.RequestKeyFrame
        MessageType.TOUCH -> {
            val action = b.u8()
            val actionIndex = b.u8()
            val frameWidth = b.u16()
            val frameHeight = b.u16()
            val count = b.u8()
            if (count !in 1..MAX_POINTERS) throw ProtocolException("pointer count $count")
            if (actionIndex >= count) throw ProtocolException("actionIndex $actionIndex >= $count")
            val pointers = List(count) {
                Pointer(id = b.u8(), x = b.u16(), y = b.u16(), pressure = b.u16() / 65535f)
            }
            ControlMessage.Touch(action, actionIndex, frameWidth, frameHeight, pointers)
        }
        MessageType.KEY -> ControlMessage.Key(action = b.u8(), keyCode = b.int, repeat = b.int, metaState = b.int)
        MessageType.SET_SCREEN_POWER -> when (b.u8()) {
            0 -> ControlMessage.SetScreenPower(false)
            1 -> ControlMessage.SetScreenPower(true)
            else -> throw ProtocolException("bad screen power value")
        }
        MessageType.HEARTBEAT -> ControlMessage.Heartbeat
        MessageType.HELLO_ACK -> ControlMessage.HelloAck(version = b.u16(), sdkInt = b.u16(), deviceName = getString(b))
        MessageType.VIDEO_CONFIG -> ControlMessage.VideoConfig(codec = b.u8(), width = b.u16(), height = b.u16())
        MessageType.AUDIO_CONFIG -> ControlMessage.AudioConfig(codec = b.u8(), sampleRate = b.int, channels = b.u8())
        MessageType.SESSION_STOPPED -> ControlMessage.SessionStopped(getString(b))
        MessageType.ERROR -> ControlMessage.Error(getString(b))
        MessageType.NOTICE -> ControlMessage.Notice(getString(b))
        else -> throw ProtocolException("unknown control type 0x${type.toString(16)}")
    }

    private fun payloadSize(msg: ControlMessage): Int = when (msg) {
        is ControlMessage.Hello -> 2
        is ControlMessage.StartSession -> 10
        ControlMessage.StopSession, ControlMessage.RequestKeyFrame, ControlMessage.Heartbeat -> 0
        is ControlMessage.SetBitrate -> 4
        is ControlMessage.Touch -> 7 + 7 * msg.pointers.size
        is ControlMessage.Key -> 13
        is ControlMessage.SetScreenPower -> 1
        is ControlMessage.HelloAck -> 4 + stringSize(msg.deviceName)
        is ControlMessage.VideoConfig -> 5
        is ControlMessage.AudioConfig -> 6
        is ControlMessage.SessionStopped -> stringSize(msg.reason)
        is ControlMessage.Error -> stringSize(msg.message)
        is ControlMessage.Notice -> stringSize(msg.text)
    }

    private fun truncatedUtf8(s: String): ByteArray {
        val bytes = s.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size <= MAX_STRING_BYTES) return bytes
        // Cut on a character boundary so the result stays valid UTF-8.
        var end = MAX_STRING_BYTES
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
        return bytes.copyOf(end)
    }

    private fun stringSize(s: String) = 2 + truncatedUtf8(s).size

    private fun putString(buf: ByteBuffer, s: String) {
        val bytes = truncatedUtf8(s)
        buf.putShort(bytes.size.toShort()).put(bytes)
    }

    private fun getString(b: ByteBuffer): String {
        val len = b.u16()
        if (len > MAX_STRING_BYTES) throw ProtocolException("string too long: $len")
        if (len > b.remaining()) throw ProtocolException("truncated string")
        val slice = b.slice().limit(len) as ByteBuffer
        b.position(b.position() + len)
        return try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(slice)
                .toString()
        } catch (e: CharacterCodingException) {
            throw ProtocolException("invalid UTF-8")
        }
    }

    private fun ByteBuffer.u8(): Int = get().toInt() and 0xFF
    private fun ByteBuffer.u16(): Int = short.toInt() and 0xFFFF
}
