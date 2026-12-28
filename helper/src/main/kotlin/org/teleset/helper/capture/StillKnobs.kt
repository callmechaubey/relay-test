// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.helper.capture

import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * When the picture is sent once more as a keyframe after it stops changing. Read each time a
 * capture starts, from [PATH], so a tuning run can change it without a rebuild. Missing keys keep
 * their defaults.
 *
 * The defaults are the values we measured with: a picture still for 300 ms gets one keyframe, and
 * a blinking cursor (a change about twice a second) gets at most one keyframe a second.
 */
data class StillKnobs(val afterNs: Long, val gapNs: Long, val enabled: Boolean) {
    companion object {
        const val PATH = "/data/local/tmp/teleset-knobs.json"
        private const val TAG = "teleset-knobs"
        val DEFAULT = StillKnobs(afterNs = 300_000_000L, gapNs = 1_000_000_000L, enabled = true)

        fun load(): StillKnobs {
            val file = File(PATH)
            if (!file.isFile) return DEFAULT
            return try {
                val json = JSONObject(file.readText())
                val knobs = StillKnobs(
                    afterNs = json.optLong("still_after_ms", DEFAULT.afterNs / 1_000_000L) * 1_000_000L,
                    gapNs = json.optLong("still_gap_ms", DEFAULT.gapNs / 1_000_000L) * 1_000_000L,
                    enabled = json.optBoolean("still_enabled", DEFAULT.enabled),
                )
                Log.i(TAG, "still refresh: after ${knobs.afterNs / 1_000_000} ms, gap ${knobs.gapNs / 1_000_000} ms, enabled ${knobs.enabled}")
                knobs
            } catch (e: Exception) {
                Log.w(TAG, "ignoring $PATH: ${e.message}")
                DEFAULT
            }
        }
    }
}
