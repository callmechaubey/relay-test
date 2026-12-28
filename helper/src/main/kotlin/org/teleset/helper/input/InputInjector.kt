// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.helper.input

import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import org.teleset.helper.system.FakeContext
import org.teleset.protocol.ControlMessage
import java.lang.reflect.Method

@SuppressLint("DiscouragedPrivateApi", "PrivateApi")
class InputInjector(
    private val screenWidth: Int,
    private val screenHeight: Int,
) {
    private val inputManager: Any
    private val injectMethod: Method
    private val setDisplayIdMethod: Method?

    private var lastDownTime = 0L

    init {
        val ctx = FakeContext.get()
        inputManager = ctx.getSystemService(Context.INPUT_SERVICE)
        injectMethod = inputManager.javaClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
        setDisplayIdMethod = runCatching {
            InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
        }.getOrNull()
    }

    /** True from a gesture's DOWN until its first MOVE is logged. */
    private var moveLogPending = false

    fun injectTouch(touch: ControlMessage.Touch) {
        // Timestamps for the latency test: every DOWN (0) and UP (1), and the first MOVE (2) of each gesture.
        if (touch.action == 0) moveLogPending = true
        val logThis = touch.action == 0 || touch.action == 1 || (touch.action == 2 && moveLogPending)
        if (logThis) {
            if (touch.action == 2) moveLogPending = false
            Log.i(TAG, "inject action=${touch.action} at_us=${SystemClock.uptimeMillis() * 1000}")
        }
        val count = touch.pointers.size
        if (count == 0) return

        val scaleX = screenWidth.toFloat() / touch.frameWidth.toFloat().coerceAtLeast(1f)
        val scaleY = screenHeight.toFloat() / touch.frameHeight.toFloat().coerceAtLeast(1f)

        val props = Array(count) { i ->
            MotionEvent.PointerProperties().apply {
                id = touch.pointers[i].id
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(count) { i ->
            MotionEvent.PointerCoords().apply {
                x = touch.pointers[i].x * scaleX
                y = touch.pointers[i].y * scaleY
                pressure = touch.pointers[i].pressure
                size = 1f
            }
        }

        val actionMasked = when (touch.action) {
            MotionEvent.ACTION_POINTER_DOWN ->
                MotionEvent.ACTION_POINTER_DOWN or (touch.actionIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            MotionEvent.ACTION_POINTER_UP ->
                MotionEvent.ACTION_POINTER_UP or (touch.actionIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            else -> touch.action
        }

        val now = SystemClock.uptimeMillis()
        if (touch.action == MotionEvent.ACTION_DOWN) {
            lastDownTime = now
        }
        val downTime = if (lastDownTime > 0) lastDownTime else now

        val event = MotionEvent.obtain(
            downTime,
            now,
            actionMasked,
            count,
            props,
            coords,
            0,
            0,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0,
        )

        inject(event)
        event.recycle()
    }

    fun injectKey(key: ControlMessage.Key) {
        val now = SystemClock.uptimeMillis()
        val event = KeyEvent(
            now,
            now,
            key.action,
            key.keyCode,
            key.repeat,
            key.metaState,
            KeyCharacterMap.VIRTUAL_KEYBOARD,
            0,
            0,
            InputDevice.SOURCE_KEYBOARD,
        )
        inject(event)
    }

    private fun inject(event: InputEvent) {
        try {
            setDisplayIdMethod?.invoke(event, 0)
            // Mode 0 = INJECT_INPUT_EVENT_MODE_ASYNC
            injectMethod.invoke(inputManager, event, 0)
        } catch (e: Exception) {
            Log.w(TAG, "inject input event failed: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "teleset-input-injector"
    }
}
