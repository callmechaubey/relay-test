// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.app.controlled

import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.Log
import org.json.JSONObject
import org.teleset.core.NativeCore
import java.io.File

/**
 * Tuning for test runs, so a latency matrix can change the video queue limit and the pacing floor
 * without a rebuild. Only debug builds read the file; tools/latency/knobs.sh writes it. Without the
 * file, or in a release build, the values below are used, and they are the values we measured with.
 */
object DebugTuning {
    const val FILE_NAME = "teleset-knobs.json"
    private const val TAG = "teleset-tuning"
    private const val DEFAULT_QUEUE_LIMIT_MS = 80
    private const val DEFAULT_PACING_FLOOR_MBPS = 40

    /** Reads the tuning file (debug builds only) and hands the values to the native core. */
    fun applyTo(context: Context) {
        val debuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val file = File(context.filesDir, FILE_NAME)
        var queueMs = DEFAULT_QUEUE_LIMIT_MS
        var floorMbps = DEFAULT_PACING_FLOOR_MBPS
        val fromFile = debuggable && file.isFile
        if (fromFile) {
            try {
                val json = JSONObject(file.readText())
                queueMs = json.optInt("video_queue_limit_ms", queueMs)
                floorMbps = json.optInt("pacing_floor_mbps", floorMbps)
            } catch (e: Exception) {
                Log.w(TAG, "ignoring ${file.path}: ${e.message}")
            }
        }
        Log.i(TAG, "queue limit $queueMs ms, pacing floor $floorMbps Mbit/s (from file: $fromFile)")
        NativeCore.nativeSetTuning(queueMs * 1_000L, floorMbps * 1_000_000L)
    }
}
