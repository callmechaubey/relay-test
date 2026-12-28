// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.app.controller

/**
 * Average and worst delay per stage of the video path, over windows of about two seconds.
 *
 * The stages are measured on one clock (this phone's), so they add up:
 * `encode + transit + display = total`. "Transit" covers the sender's queue, the network and
 * the wait for the last piece of the frame, since the sender's queue and the network can't be
 * separated without a send-time stamp.
 */
class StageStats {
    /** Averages over one window, in milliseconds. */
    data class Window(val frames: Int, val encodeMs: Float, val transitMs: Float, val displayMs: Float, val totalMs: Float, val worstTotalMs: Float) {
        val line: String
            get() = "stages frames=$frames encode=${f(encodeMs)}ms transit=${f(transitMs)}ms " +
                "display=${f(displayMs)}ms total=${f(totalMs)}ms worst=${f(worstTotalMs)}ms"

        private fun f(v: Float) = "%.1f".format(v)
    }

    private var windowStartUs = 0L
    private var frames = 0
    private val sums = LongArray(COUNT)
    private val maxes = LongArray(COUNT)

    /**
     * Adds one rendered frame. Returns the window's averages when it has closed, otherwise null.
     */
    fun record(timing: FrameTiming, renderedUs: Long): Window? {
        if (windowStartUs == 0L) windowStartUs = renderedUs
        val values = longArrayOf(
            timing.encodedUs - timing.captureUs,
            timing.completeUs - timing.enqueuedUs,
            renderedUs - timing.completeUs,
            renderedUs - timing.captureUs,
        )
        for (i in 0 until COUNT) {
            sums[i] += values[i]
            maxes[i] = maxOf(maxes[i], values[i])
        }
        frames++
        if (renderedUs - windowStartUs < WINDOW_US) return null

        val window = Window(
            frames = frames,
            encodeMs = avg(sums[0]),
            transitMs = avg(sums[1]),
            displayMs = avg(sums[2]),
            totalMs = avg(sums[3]),
            worstTotalMs = maxes[3] / 1000f,
        )
        windowStartUs = renderedUs
        frames = 0
        sums.fill(0)
        maxes.fill(0)
        return window
    }

    private fun avg(sumUs: Long): Float = sumUs / 1000f / frames

    companion object {
        private const val COUNT = 4
        private const val WINDOW_US = 2_000_000L
    }
}
