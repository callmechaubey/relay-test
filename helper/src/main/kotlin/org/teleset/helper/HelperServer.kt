// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.helper

import android.os.Build
import android.util.Log
import org.teleset.helper.HelperMain.TAG
import org.teleset.helper.capture.FrameWriterSink
import org.teleset.helper.capture.HelperScreenSource
import org.teleset.helper.capture.ScreenEncoder
import org.teleset.helper.input.InputInjector
import org.teleset.helper.system.DisplayPower
import org.teleset.protocol.ControlMessage
import org.teleset.protocol.FrameReader
import org.teleset.protocol.FrameWriter
import org.teleset.protocol.HelperProtocol
import org.teleset.protocol.ProtocolException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel

/** Serves one app connection at a time; a new connection is accepted when the old one ends. */
class HelperServer(private val server: ServerSocketChannel, token: String) {

    private val expectedToken = token.toByteArray(Charsets.US_ASCII)

    fun serveForever() {
        while (true) {
            val channel = try {
                server.accept()
            } catch (e: IOException) {
                Log.e(TAG, "accept failed", e)
                continue
            }
            channel.use { handle(it) }
        }
    }

    private fun handle(channel: SocketChannel) {
        channel.socket().tcpNoDelay = true
        // TCP carries no peer UID, so authenticate with the shared token the app passed
        // when it launched this helper. Only our app knows it. (Loopback-only bind keeps
        // this reachable solely by local processes.)
        if (!verifyToken(channel)) {
            Log.w(TAG, "rejected connection: bad or missing token")
            return
        }

        val reader = FrameReader(channel)
        val writer = FrameWriter(channel)

        var screenEncoder: ScreenEncoder? = null
        var inputInjector: InputInjector? = null
        val displayPower = DisplayPower()

        try {
            if (!reader.readHeader()) return
            val hello = reader.readControl()
            if (hello !is ControlMessage.Hello || hello.version != HelperProtocol.VERSION) {
                writer.writeControl(ControlMessage.Error("expected Hello v${HelperProtocol.VERSION}, got $hello"))
                return
            }
            writer.writeControl(ControlMessage.HelloAck(HelperProtocol.VERSION, Build.VERSION.SDK_INT, deviceName()))

            while (reader.readHeader()) {
                when (val msg = reader.readControl()) {
                    ControlMessage.Heartbeat -> Unit

                    is ControlMessage.StartSession -> {
                        Log.i(TAG, "starting session: $msg")
                        screenEncoder?.stop()
                        val enc = ScreenEncoder(FrameWriterSink(writer), msg.config, HelperScreenSource())
                        screenEncoder = enc
                        enc.start()
                        inputInjector = InputInjector(enc.screenWidth, enc.screenHeight)

                        if (msg.config.screenOff) {
                            displayPower.setPower(false)
                        }
                    }

                    ControlMessage.StopSession -> {
                        Log.i(TAG, "stopping session")
                        screenEncoder?.stop()
                        screenEncoder = null
                        inputInjector = null
                        displayPower.restore()
                    }

                    is ControlMessage.Touch -> {
                        inputInjector?.injectTouch(msg)
                    }

                    is ControlMessage.Key -> {
                        inputInjector?.injectKey(msg)
                    }

                    ControlMessage.RequestKeyFrame -> {
                        screenEncoder?.requestKeyFrame()
                    }

                    is ControlMessage.SetBitrate -> {
                        screenEncoder?.setBitrate(msg.bitsPerSecond)
                    }

                    is ControlMessage.SetScreenPower -> {
                        displayPower.setPower(msg.on)
                    }

                    else -> Log.d(TAG, "ignoring $msg")
                }
            }
        } catch (e: ProtocolException) {
            Log.w(TAG, "protocol error from app: ${e.message}")
        } catch (e: IOException) {
            Log.i(TAG, "app connection closed: ${e.message}")
        } catch (t: Throwable) {
            // Never let one session's failure kill the helper; keep serving.
            Log.e(TAG, "session failed", t)
        } finally {
            screenEncoder?.stop()
            displayPower.restore()
        }
    }

    /** Reads exactly the token length and compares in constant time. */
    private fun verifyToken(channel: SocketChannel): Boolean {
        val buf = ByteBuffer.allocate(expectedToken.size)
        while (buf.hasRemaining()) {
            if (channel.read(buf) < 0) return false
        }
        val got = buf.array()
        var diff = 0
        for (i in expectedToken.indices) diff = diff or (got[i].toInt() xor expectedToken[i].toInt())
        return diff == 0
    }

    private fun deviceName(): String = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
}
