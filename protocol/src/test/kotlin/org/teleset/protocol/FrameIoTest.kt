// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.channels.Channels

class FrameIoTest {

    private fun roundTrip(vararg messages: ControlMessage): List<ControlMessage> {
        val out = ByteArrayOutputStream()
        val writer = FrameWriter(Channels.newChannel(out))
        messages.forEach(writer::writeControl)
        val reader = FrameReader(Channels.newChannel(ByteArrayInputStream(out.toByteArray())))
        val result = mutableListOf<ControlMessage>()
        while (reader.readHeader()) result += reader.readControl()
        return result
    }

    @Test
    fun everyControlMessageRoundTrips() {
        val all = listOf(
            ControlMessage.Hello(HelperProtocol.VERSION),
            ControlMessage.StartSession(SessionConfig(1920, 120, 12_000_000, VideoCodec.H264, audio = true, screenOff = true)),
            ControlMessage.StartSession(SessionConfig(1280, 60, 4_000_000, VideoCodec.H265, audio = false, screenOff = false)),
            ControlMessage.StopSession,
            ControlMessage.SetBitrate(8_500_000),
            ControlMessage.RequestKeyFrame,
            ControlMessage.Touch(
                action = 5, actionIndex = 1, frameWidth = 1080, frameHeight = 2400,
                pointers = listOf(Pointer(0, 100, 200, 1f), Pointer(3, 1079, 2399, 0f)),
            ),
            ControlMessage.Key(action = 0, keyCode = 4, repeat = 0, metaState = 0),
            ControlMessage.SetScreenPower(false),
            ControlMessage.Heartbeat,
            ControlMessage.HelloAck(1, 35, "OnePlus 12 — Test"),
            ControlMessage.VideoConfig(VideoCodec.H264, 1080, 2400),
            ControlMessage.AudioConfig(AudioCodec.OPUS, 48_000, 2),
            ControlMessage.SessionStopped("screen locked"),
            ControlMessage.Error("encoder failed"),
        )
        assertEquals(all, roundTrip(*all.toTypedArray()))
    }

    @Test
    fun mediaFrameReadsIntoReusableBuffer() {
        val out = ByteArrayOutputStream()
        val writer = FrameWriter(Channels.newChannel(out))
        val frame = ByteBuffer.allocateDirect(5000)
        repeat(5000) { frame.put((it % 251).toByte()) }
        frame.flip()
        writer.writeMedia(MessageType.VIDEO_FRAME, HelperProtocol.FLAG_KEY_FRAME, 123_456L, 123_900L, frame)
        writer.writeControl(ControlMessage.Heartbeat)

        val reader = FrameReader(Channels.newChannel(ByteArrayInputStream(out.toByteArray())))
        val dst = ByteBuffer.allocateDirect(8192)
        assertTrue(reader.readHeader())
        assertEquals(MessageType.VIDEO_FRAME, reader.type)
        assertEquals(HelperProtocol.FLAG_KEY_FRAME, reader.flags)
        assertEquals(123_456L, reader.ptsUs)
        assertEquals(123_900L, reader.encodedUs)
        reader.readPayload(dst)
        assertEquals(5000, dst.remaining())
        for (i in 0 until 5000) assertEquals((i % 251).toByte(), dst.get(i))

        assertTrue(reader.readHeader())
        assertEquals(ControlMessage.Heartbeat, reader.readControl())
        assertFalse(reader.readHeader())
    }

    @Test
    fun longStringsAreTruncatedOnCharacterBoundary() {
        val name = "é".repeat(200) // 400 bytes of UTF-8
        val decoded = roundTrip(ControlMessage.Error(name)).single() as ControlMessage.Error
        assertEquals("é".repeat(128), decoded.message)
    }

    private fun header(type: Int, reserved: Int = 0, length: Int): ByteArray =
        ByteBuffer.allocate(HelperProtocol.HEADER_SIZE)
            .put(type.toByte()).put(0).putShort(reserved.toShort()).putInt(length).putLong(0).putLong(0).array()

    private fun readerOf(bytes: ByteArray) = FrameReader(Channels.newChannel(ByteArrayInputStream(bytes)))

    private inline fun <reified T : Throwable> assertThrows(block: () -> Unit) {
        try {
            block()
            fail("expected ${T::class.simpleName}")
        } catch (e: Throwable) {
            if (e !is T) throw e
        }
    }

    @Test
    fun rejectsOversizedLength() {
        assertThrows<ProtocolException> { readerOf(header(MessageType.VIDEO_FRAME, length = HelperProtocol.MAX_PAYLOAD + 1)).readHeader() }
        assertThrows<ProtocolException> { readerOf(header(MessageType.VIDEO_FRAME, length = -1)).readHeader() }
    }

    @Test
    fun rejectsReservedBits() {
        assertThrows<ProtocolException> { readerOf(header(MessageType.HEARTBEAT, reserved = 1, length = 0)).readHeader() }
    }

    @Test
    fun rejectsUnknownTypeAndTrailingBytes() {
        val unknown = readerOf(header(0x40, length = 0))
        assertTrue(unknown.readHeader())
        assertThrows<ProtocolException> { unknown.readControl() }

        val trailing = readerOf(header(MessageType.HEARTBEAT, length = 1) + byteArrayOf(0))
        assertTrue(trailing.readHeader())
        assertThrows<ProtocolException> { trailing.readControl() }
    }

    @Test
    fun rejectsMalformedTouch() {
        // Zero pointers.
        val zero = readerOf(header(MessageType.TOUCH, length = 7) + byteArrayOf(0, 0, 0, 10, 0, 10, 0))
        assertTrue(zero.readHeader())
        assertThrows<ProtocolException> { zero.readControl() }

        // actionIndex points past the pointer list.
        val badIndex = readerOf(header(MessageType.TOUCH, length = 14) + byteArrayOf(5, 1, 0, 10, 0, 10, 1, 0, 0, 1, 0, 1, 0, 0))
        assertTrue(badIndex.readHeader())
        assertThrows<ProtocolException> { badIndex.readControl() }
    }

    @Test
    fun truncatedStreamIsAnError() {
        val bytes = header(MessageType.SET_BITRATE, length = 4) + byteArrayOf(0, 1)
        val reader = readerOf(bytes)
        assertTrue(reader.readHeader())
        assertThrows<EOFException> { reader.readControl() }

        assertThrows<EOFException> { readerOf(bytes.copyOf(5)).readHeader() }
    }

    @Test
    fun invalidUtf8IsRejected() {
        val payload = byteArrayOf(0, 2, 0xC3.toByte(), 0x28)
        val reader = readerOf(header(MessageType.ERROR, length = payload.size) + payload)
        assertTrue(reader.readHeader())
        assertThrows<ProtocolException> { reader.readControl() }
    }
}
