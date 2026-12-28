// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.app.controlled

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent
import org.teleset.protocol.ControlMessage

/**
 * Assisted mode's touch control: the controller's touches become gestures on this phone, and its
 * keys become back / home / recents / lock / volume. It only acts; it never reads the screen
 * (see res/xml/touch_service.xml). The user switches it on once in Accessibility settings.
 *
 * A finger's movement is streamed as one continued gesture: each touch event extends the stroke
 * from where it last was, so drags and scrolls follow the finger instead of jumping at the end.
 * One finger only: gestures can't stream several fingers reliably.
 */
class TouchService : AccessibilityService() {
    private val main = Handler(Looper.getMainLooper())
    private var stroke: GestureDescription.StrokeDescription? = null
    private var lastX = 0f
    private var lastY = 0f
    private var lastMs = 0L

    override fun onServiceConnected() {
        instance = this
        Log.i(TAG, "touch control on")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    /** A touch from the controller, in its video coordinates; [screenWidth] x [screenHeight] is this screen. */
    fun touch(t: ControlMessage.Touch, screenWidth: Int, screenHeight: Int) {
        val p = t.pointers.firstOrNull() ?: return
        val x = (p.x * screenWidth / t.frameWidth.coerceAtLeast(1).toFloat()).coerceIn(0f, screenWidth - 1f)
        val y = (p.y * screenHeight / t.frameHeight.coerceAtLeast(1).toFloat()).coerceIn(0f, screenHeight - 1f)
        main.post { onTouch(t.action, x, y) }
    }

    private fun onTouch(action: Int, x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        val segmentMs = (now - lastMs).coerceIn(1, MAX_SEGMENT_MS)
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                val path = Path().apply { moveTo(x, y) }
                val s = GestureDescription.StrokeDescription(path, 0, 1, true)
                stroke = s
                dispatch(s)
            }
            MotionEvent.ACTION_MOVE -> {
                val previous = stroke ?: return
                if (x == lastX && y == lastY) return
                val path = Path().apply {
                    moveTo(lastX, lastY)
                    lineTo(x, y)
                }
                val s = previous.continueStroke(path, 0, segmentMs, true)
                stroke = s
                dispatch(s)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val previous = stroke ?: return
                val path = Path().apply {
                    moveTo(lastX, lastY)
                    lineTo(x, y)
                }
                dispatch(previous.continueStroke(path, 0, segmentMs, false))
                stroke = null
            }
            else -> return // extra fingers are ignored
        }
        lastX = x
        lastY = y
        lastMs = now
    }

    private fun dispatch(s: GestureDescription.StrokeDescription) {
        val ok = dispatchGesture(GestureDescription.Builder().addStroke(s).build(), null, null)
        if (!ok) Log.w(TAG, "gesture refused")
    }

    /** A key from the controller's bar or its volume buttons. */
    fun key(k: ControlMessage.Key) {
        main.post {
            when (k.keyCode) {
                // Volume follows the controller's button, repeats included.
                KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN -> if (k.action == KeyEvent.ACTION_DOWN) {
                    val direction = if (k.keyCode == KeyEvent.KEYCODE_VOLUME_UP) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                    getSystemService(AudioManager::class.java)
                        .adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
                }
                // The rest act once per press, on release.
                KeyEvent.KEYCODE_BACK -> if (k.action == KeyEvent.ACTION_UP) performGlobalAction(GLOBAL_ACTION_BACK)
                KeyEvent.KEYCODE_HOME -> if (k.action == KeyEvent.ACTION_UP) performGlobalAction(GLOBAL_ACTION_HOME)
                KeyEvent.KEYCODE_APP_SWITCH -> if (k.action == KeyEvent.ACTION_UP) performGlobalAction(GLOBAL_ACTION_RECENTS)
                KeyEvent.KEYCODE_POWER -> if (k.action == KeyEvent.ACTION_UP) performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
            }
        }
    }

    companion object {
        private const val TAG = "teleset-touch-control"

        /** Longest time one stroke segment may take, so a pause doesn't replay as a slow drag. */
        private const val MAX_SEGMENT_MS = 100L

        /** The running service, or null while touch control is switched off. */
        @Volatile var instance: TouchService? = null
            private set

        /** Whether the user has switched touch control on in Accessibility settings. */
        fun isEnabled(context: Context): Boolean {
            val me = ComponentName(context, TouchService::class.java).flattenToString()
            val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
            return enabled.split(':').any { it.equals(me, ignoreCase = true) }
        }
    }
}
