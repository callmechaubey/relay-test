// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SessionBodyTest {

    @Test
    fun roundTrips() {
        val msgs = listOf(
            ControlMessage.StartSession(SessionConfig(1920, 120, 12_000_000, VideoCodec.H264, audio = true, screenOff = true)),
            ControlMessage.HelloAck(1, 34, "OnePlus 12"),
            ControlMessage.VideoConfig(VideoCodec.H264, 1080, 2400),
            ControlMessage.SetScreenPower(true),
            ControlMessage.Touch(0, 0, 1080, 2400, listOf(Pointer(0, 540, 1200, 1f))),
            ControlMessage.Key(0, 3, 0, 0),
            ControlMessage.Notice("NO PICTURE YET"),
        )
        for (m in msgs) assertEquals(m, SessionBody.decode(SessionBody.encode(m)))
    }

    @Test
    fun movesAreLatestWinsEverythingElseReliable() {
        val p = listOf(Pointer(0, 1, 1, 1f))
        assertFalse(SessionBody.isReliableInput(ControlMessage.Touch(SessionBody.ACTION_MOVE, 0, 10, 10, p)))
        assertTrue(SessionBody.isReliableInput(ControlMessage.Touch(0, 0, 10, 10, p)))
        assertTrue(SessionBody.isReliableInput(ControlMessage.Touch(1, 0, 10, 10, p)))
        assertTrue(SessionBody.isReliableInput(ControlMessage.Key(0, 4, 0, 0)))
    }

    @Test
    fun rejectsEmptyAndMediaBodies() {
        for (bad in listOf(byteArrayOf(), byteArrayOf(MessageType.VIDEO_FRAME.toByte()))) {
            try {
                SessionBody.decode(bad)
                fail("accepted ${bad.toList()}")
            } catch (e: ProtocolException) {
                // expected
            }
        }
    }
}
