// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.helper.capture

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.util.Log
import android.view.Display
import android.view.Surface
import org.teleset.helper.system.FakeContext
import org.teleset.protocol.ControlMessage
import org.teleset.protocol.FrameWriter
import org.teleset.protocol.HelperProtocol
import org.teleset.protocol.MessageType
import org.teleset.protocol.VideoCodec
import java.nio.ByteBuffer

/** The privileged helper's screen: hidden display APIs, available to the shell user only. */
@SuppressLint("DiscouragedPrivateApi", "PrivateApi")
class HelperScreenSource : ScreenSource {
    override fun screenSize(): Pair<Int, Int> {
        try {
            val dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal")
            val dmg = dmgClass.getDeclaredMethod("getInstance").invoke(null)
            val info = dmgClass.getDeclaredMethod("getDisplayInfo", Int::class.javaPrimitiveType).invoke(dmg, Display.DEFAULT_DISPLAY)
            if (info != null) {
                val w = info.javaClass.getDeclaredField("logicalWidth").getInt(info)
                val h = info.javaClass.getDeclaredField("logicalHeight").getInt(info)
                if (w > 0 && h > 0) return w to h
            }
        } catch (t: Throwable) {
            Log.w(TAG, "could not query screen size via DisplayManagerGlobal: ${t.message}")
        }
        return 1080 to 2400
    }

    override fun createDisplay(width: Int, height: Int, surface: Surface): VirtualDisplay {
        try {
            val method = DisplayManager::class.java.getMethod(
                "createVirtualDisplay",
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Surface::class.java,
            )
            return method.invoke(null, "teleset-mirror", width, height, Display.DEFAULT_DISPLAY, surface) as VirtualDisplay
        } catch (e: Exception) {
            Log.d(TAG, "createVirtualDisplay hidden static method failed, trying instance method")
        }
        val dm = FakeContext.get().getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        return dm.createVirtualDisplay(
            "teleset-mirror", width, height, 400, surface,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR or DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC,
        )
    }

    private companion object {
        const val TAG = "teleset-screen-encoder"
    }
}

/** The privileged helper's output: the framed loopback socket to the app. */
class FrameWriterSink(private val writer: FrameWriter) : VideoSink {
    override fun onVideoConfig(width: Int, height: Int) {
        writer.writeControl(ControlMessage.VideoConfig(VideoCodec.H264, width, height))
    }

    override fun onFrame(keyFrame: Boolean, captureUs: Long, encodedUs: Long, data: ByteBuffer) {
        writer.writeMedia(MessageType.VIDEO_FRAME, if (keyFrame) HelperProtocol.FLAG_KEY_FRAME else 0, captureUs, encodedUs, data)
    }

    override fun onError(message: String) {
        runCatching { writer.writeControl(ControlMessage.Error(message)) }
    }
}
