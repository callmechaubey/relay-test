// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.protocol

import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.channels.GatheringByteChannel
import java.nio.channels.ReadableByteChannel
import java.nio.channels.WritableByteChannel

/**
 * Reads framed messages. Not thread-safe: one reader thread per channel.
 *
 * The header is decoded into this object's fields instead of a new object per
 * message, and media payloads are read into a caller-owned buffer, so the video
 * path allocates nothing per frame.
 */
class FrameReader(private val channel: ReadableByteChannel) {
    private val headerBuf = ByteBuffer.allocateDirect(HelperProtocol.HEADER_SIZE)

    var type = 0; private set
    var flags = 0; private set
    var length = 0; private set
    var ptsUs = 0L; private set
    var encodedUs = 0L; private set

    /** Reads the next header. Returns false on a clean end of stream between messages. */
    fun readHeader(): Boolean {
        headerBuf.clear()
        if (!fill(headerBuf, eofAllowedAtStart = true)) return false
        headerBuf.flip()
        type = headerBuf.get().toInt() and 0xFF
        flags = headerBuf.get().toInt() and 0xFF
        val reserved = headerBuf.short.toInt()
        val len = headerBuf.int
        ptsUs = headerBuf.long
        encodedUs = headerBuf.long
        if (reserved != 0) throw ProtocolException("reserved header bits set")
        if (len < 0 || len > HelperProtocol.MAX_PAYLOAD) throw ProtocolException("payload length $len")
        length = len
        return true
    }

    /**
     * Reads the current message's payload into [dst] (cleared first) and flips it for
     * reading. Throws if [dst] is too small, so the caller can grow its buffer.
     */
    fun readPayload(dst: ByteBuffer) {
        if (dst.capacity() < length) throw ProtocolException("buffer ${dst.capacity()} < payload $length")
        dst.clear().limit(length)
        fill(dst, eofAllowedAtStart = false)
        dst.flip()
    }

    /** Reads and decodes the current message as a control message. */
    fun readControl(): ControlMessage {
        if (MessageType.isMedia(type)) throw ProtocolException("type 0x${type.toString(16)} is media")
        val buf = ByteBuffer.allocate(length)
        fill(buf, eofAllowedAtStart = false)
        buf.flip()
        return ControlCodec.decode(type, buf)
    }

    private fun fill(buf: ByteBuffer, eofAllowedAtStart: Boolean): Boolean {
        val start = buf.position()
        while (buf.hasRemaining()) {
            if (channel.read(buf) < 0) {
                if (eofAllowedAtStart && buf.position() == start) return false
                throw EOFException("stream ended mid-message")
            }
        }
        return true
    }
}

/** Writes framed messages. Thread-safe: video, audio and control threads share one writer. */
class FrameWriter(private val channel: WritableByteChannel) {
    private val headerBuf = ByteBuffer.allocateDirect(HelperProtocol.HEADER_SIZE)
    private val gathering = channel as? GatheringByteChannel
    private val pair = arrayOfNulls<ByteBuffer>(2)

    @Synchronized
    fun writeControl(msg: ControlMessage) {
        val payload = ByteBuffer.wrap(ControlCodec.encode(msg))
        write(msg.type, 0, 0L, 0L, payload)
    }

    /**
     * Writes a media frame straight from [payload] (position..limit), e.g. a MediaCodec output
     * buffer. [ptsUs] is the capture time and [encodedUs] the encoder output time, both on this
     * phone's monotonic clock.
     */
    @Synchronized
    fun writeMedia(type: Int, flags: Int, ptsUs: Long, encodedUs: Long, payload: ByteBuffer) {
        require(MessageType.isMedia(type)) { "type 0x${type.toString(16)} is not media" }
        write(type, flags, ptsUs, encodedUs, payload)
    }

    private fun write(type: Int, flags: Int, ptsUs: Long, encodedUs: Long, payload: ByteBuffer) {
        val len = payload.remaining()
        require(len <= HelperProtocol.MAX_PAYLOAD) { "payload $len too large" }
        headerBuf.clear()
        headerBuf.put(type.toByte()).put(flags.toByte()).putShort(0).putInt(len).putLong(ptsUs).putLong(encodedUs)
        headerBuf.flip()
        if (gathering != null) {
            pair[0] = headerBuf
            pair[1] = payload
            while (headerBuf.hasRemaining() || payload.hasRemaining()) gathering.write(pair)
            pair.fill(null)
        } else {
            while (headerBuf.hasRemaining()) channel.write(headerBuf)
            while (payload.hasRemaining()) channel.write(payload)
        }
    }
}
