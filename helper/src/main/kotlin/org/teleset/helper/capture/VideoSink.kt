// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.helper.capture

import android.hardware.display.VirtualDisplay
import android.view.Surface
import java.nio.ByteBuffer

/** Where [ScreenEncoder]'s output goes. */
interface VideoSink {
    fun onVideoConfig(width: Int, height: Int)

    /** One encoded frame, between [data]'s position and limit. Called on the encoder thread. */
    fun onFrame(keyFrame: Boolean, captureUs: Long, encodedUs: Long, data: ByteBuffer)

    fun onError(message: String)
}

/** Where [ScreenEncoder]'s picture comes from. */
interface ScreenSource {
    /** The screen's size in pixels, as currently shown. */
    fun screenSize(): Pair<Int, Int>

    /** A display that mirrors the screen into [surface] at [width] x [height]. */
    fun createDisplay(width: Int, height: Int, surface: Surface): VirtualDisplay
}
