// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.app.controller

import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import org.teleset.protocol.ControlCodec
import org.teleset.protocol.ControlMessage
import org.teleset.protocol.Pointer
import org.teleset.protocol.SessionBody

/**
 * Turns touches on the mirror into touch messages for the other phone.
 *
 * Every event carries all fingers currently down, in the other phone's video
 * coordinates, exactly as Android reports them here, so multi-finger gestures
 * (pinch, rotate, two-finger scroll) come through intact. Downs and ups are sent
 * reliably; moves are latest-wins.
 */
class TouchForwarder(private val send: (body: ByteArray, reliable: Boolean) -> Unit) {

    @Volatile var videoWidth = 0
    @Volatile var videoHeight = 0

    /** True from a gesture's DOWN until its first MOVE is logged. */
    private var moveLogPending = false

    private companion object {
        const val TAG = "teleset-touch"
    }

    /**
     * Forwards [event], which happened on a view of [viewWidth] x [viewHeight] that shows
     * the whole video (the view keeps the video's aspect ratio). Returns true if sent.
     */
    fun onTouch(event: MotionEvent, viewWidth: Int, viewHeight: Int): Boolean {
        val w = videoWidth
        val h = videoHeight
        if (w <= 0 || h <= 0 || viewWidth <= 0 || viewHeight <= 0) return false
        val count = event.pointerCount.coerceAtMost(ControlCodec.MAX_POINTERS)
        val sx = w.toFloat() / viewWidth
        val sy = h.toFloat() / viewHeight
        val pointers = List(count) { i ->
            Pointer(
                id = event.getPointerId(i),
                x = (event.getX(i) * sx).toInt().coerceIn(0, w - 1),
                y = (event.getY(i) * sy).toInt().coerceIn(0, h - 1),
                pressure = event.getPressure(i).coerceIn(0f, 1f),
            )
        }
        val msg = ControlMessage.Touch(
            action = event.actionMasked,
            actionIndex = event.actionIndex.coerceAtMost(count - 1),
            frameWidth = w,
            frameHeight = h,
            pointers = pointers,
        )
        // Timestamps for the latency test: every DOWN and UP, and the first MOVE of each gesture.
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) moveLogPending = true
        val logThis = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP ||
            (action == MotionEvent.ACTION_MOVE && moveLogPending)
        if (logThis) {
            if (action == MotionEvent.ACTION_MOVE) moveLogPending = false
            Log.i(TAG, "touch action=$action at_us=${SystemClock.uptimeMillis() * 1000}")
        }
        send(SessionBody.encode(msg), SessionBody.isReliableInput(msg))
        return true
    }

    /** Presses and releases one key on the other phone (Back, Home, Recents, Power, Volume). */
    fun pressKey(keyCode: Int) {
        key(KeyEvent.ACTION_DOWN, keyCode)
        key(KeyEvent.ACTION_UP, keyCode)
    }

    fun key(action: Int, keyCode: Int, repeat: Int = 0) {
        send(SessionBody.encode(ControlMessage.Key(action, keyCode, repeat, 0)), true)
    }
}
