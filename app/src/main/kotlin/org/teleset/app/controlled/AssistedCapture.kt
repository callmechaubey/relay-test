// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.app.controlled

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import org.teleset.core.NativeCore
import org.teleset.helper.capture.ScreenEncoder
import org.teleset.helper.capture.ScreenSource
import org.teleset.helper.capture.VideoSink
import org.teleset.protocol.ControlMessage
import org.teleset.protocol.SessionBody
import org.teleset.protocol.SessionConfig
import org.teleset.protocol.VideoCodec
import java.nio.ByteBuffer

/**
 * Assisted mode's screen sharing, inside the app: Android's screen-recording permission
 * ([MediaProjection]) feeds the same GPU stage and hardware encoder the old helper used, and the
 * encoded frames go straight to the current session.
 *
 * It outlives a single session on purpose: when the line drops and the controller reconnects,
 * the new session is [attach]ed to the running capture, so nobody has to tap "Start now" again.
 */
class AssistedCapture(
    private val context: Context,
    private val projection: MediaProjection,
    config: SessionConfig,
    private val onEnded: () -> Unit,
) {
    private val lock = Any()
    private var sessionHandle = 0L
    @Volatile private var videoSize: Pair<Int, Int>? = null
    @Volatile var stopped = false
        private set

    var screenWidth = 0; private set
    var screenHeight = 0; private set
    private var densityDpi = 400

    private val source = object : ScreenSource {
        override fun screenSize(): Pair<Int, Int> {
            val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
            screenWidth = metrics.widthPixels
            screenHeight = metrics.heightPixels
            densityDpi = metrics.densityDpi
            return screenWidth to screenHeight
        }

        override fun createDisplay(width: Int, height: Int, surface: Surface): VirtualDisplay =
            projection.createVirtualDisplay(
                "teleset-mirror", width, height, densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null,
            ) ?: throw IllegalStateException("screen sharing was refused")
    }

    private val sink = object : VideoSink {
        override fun onVideoConfig(width: Int, height: Int) {
            videoSize = width to height
            synchronized(lock) { if (sessionHandle != 0L) sendConfig(sessionHandle) }
        }

        override fun onFrame(keyFrame: Boolean, captureUs: Long, encodedUs: Long, data: ByteBuffer) {
            synchronized(lock) {
                val h = sessionHandle
                if (h != 0L) {
                    runCatching {
                        NativeCore.nativeSessionSendVideo(h, data, data.position(), data.remaining(), keyFrame, captureUs, encodedUs)
                    }
                }
            }
        }

        override fun onError(message: String) {
            Log.e(TAG, message)
            synchronized(lock) {
                val h = sessionHandle
                if (h != 0L) runCatching { NativeCore.nativeSessionSendMessage(h, SessionBody.encode(ControlMessage.Error(message))) }
            }
        }
    }

    private val encoder = ScreenEncoder(sink, config, source)

    fun start() {
        // Android stops sharing when the person taps "Stop sharing" or the screen locks.
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                Log.i(TAG, "screen sharing stopped by Android")
                stop()
            }
        }, Handler(Looper.getMainLooper()))
        encoder.start()
    }

    /** Sends the picture to the session [handle] from now on (a new or reconnected controller). */
    fun attach(handle: Long) {
        synchronized(lock) {
            sessionHandle = handle
            sendConfig(handle)
        }
        encoder.requestKeyFrame()
    }

    /** The session ended: stop sending, keep capturing for a reconnect. Returns the old handle. */
    fun detach(): Long = synchronized(lock) { sessionHandle.also { sessionHandle = 0L } }

    fun requestKeyFrame() = encoder.requestKeyFrame()

    fun setBitrate(bitsPerSecond: Int) = encoder.setBitrate(bitsPerSecond)

    fun stop() {
        if (stopped) return
        stopped = true
        encoder.stop()
        runCatching { projection.stop() }
        onEnded()
    }

    private fun sendConfig(handle: Long) {
        val (w, h) = videoSize ?: return
        runCatching { NativeCore.nativeSessionSendMessage(handle, SessionBody.encode(ControlMessage.VideoConfig(VideoCodec.H264, w, h))) }
    }

    private companion object {
        const val TAG = "teleset-screen-share"
    }
}
