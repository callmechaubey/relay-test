// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.helper.system

import android.annotation.SuppressLint
import android.os.Build
import android.os.IBinder
import android.util.Log

@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
class DisplayPower {
    @Volatile private var isOff = false

    fun setPower(on: Boolean) {
        if (!on && isOff) return
        if (on && !isOff) return

        try {
            // Android 15+ requestDisplayPower
            if (Build.VERSION.SDK_INT >= 35) {
                val dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal")
                val dmg = dmgClass.getMethod("getInstance").invoke(null)
                val method = dmgClass.getMethod("requestDisplayPower", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
                method.invoke(dmg, 0, on)
                isOff = !on
                return
            }

            // SurfaceControl / DisplayControl power mode
            val scClass = Class.forName("android.view.SurfaceControl")
            val setDisplayPowerMode = scClass.getMethod(
                "setDisplayPowerMode",
                IBinder::class.java,
                Int::class.javaPrimitiveType
            )

            val mode = if (on) POWER_MODE_NORMAL else POWER_MODE_OFF

            val token = getDisplayToken(scClass)
            if (token != null) {
                setDisplayPowerMode.invoke(null, token, mode)
                isOff = !on
            } else {
                Log.w(TAG, "could not retrieve display token to set power mode")
            }
        } catch (e: Exception) {
            Log.w(TAG, "failed to change display power: ${e.message}")
        }
    }

    fun restore() {
        if (isOff) {
            setPower(true)
        }
    }

    private fun getDisplayToken(scClass: Class<*>): IBinder? {
        // Try getInternalDisplayToken
        runCatching {
            return scClass.getMethod("getInternalDisplayToken").invoke(null) as? IBinder
        }

        // Try getBuiltInDisplay
        runCatching {
            return scClass.getMethod("getBuiltInDisplay").invoke(null) as? IBinder
        }

        // Try getPhysicalDisplayIds and getPhysicalDisplayToken
        runCatching {
            val ids = scClass.getMethod("getPhysicalDisplayIds").invoke(null) as? LongArray
            if (ids != null && ids.isNotEmpty()) {
                val getToken = scClass.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType)
                return getToken.invoke(null, ids[0]) as? IBinder
            }
        }

        // Try DisplayControl on Android 14+
        if (Build.VERSION.SDK_INT >= 34) {
            runCatching {
                val dcClass = Class.forName("com.android.server.display.DisplayControl")
                val ids = dcClass.getMethod("getPhysicalDisplayIds").invoke(null) as? LongArray
                if (ids != null && ids.isNotEmpty()) {
                    val getToken = dcClass.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType)
                    return getToken.invoke(null, ids[0]) as? IBinder
                }
            }
        }

        return null
    }

    companion object {
        private const val TAG = "teleset-display-power"
        private const val POWER_MODE_OFF = 0
        private const val POWER_MODE_NORMAL = 2
    }
}
