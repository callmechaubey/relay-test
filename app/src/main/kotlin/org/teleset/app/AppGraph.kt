// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.app

import android.app.Application
import android.content.Context
import android.os.Build
import android.provider.Settings
import org.teleset.app.keys.KeyVault
import org.teleset.app.keys.TrustStore
import org.teleset.app.net.Nsd
import org.teleset.app.net.TailnetLink
import org.teleset.app.ui.home.Role

/** Process-wide singletons, created once by [TelesetApp]. */
class AppGraph(val context: Context) {
    val vault = KeyVault(context)
    val nsd = Nsd(context)

    /** On a controller: controlled phones this phone may operate. */
    val controlledDevices by lazy { TrustStore(context, vault, TrustStore.CONTROLLED_DEVICES) }

    /** On a controlled phone: controllers allowed to operate it. */
    val controllers by lazy { TrustStore(context, vault, TrustStore.CONTROLLERS) }

    /** The line to the account's private network, so phones on the same account reach each other anywhere. */
    val tailnet by lazy { TailnetLink(context) { deviceName } }

    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var role: Role
        get() = runCatching { Role.valueOf(prefs.getString("role", null) ?: "") }.getOrDefault(Role.CONTROLLER)
        set(value) = prefs.edit().putString("role", value.name).apply()

    /** Whether the controlled phone's own screen goes dark during a session. */
    var screenOffDuringSession: Boolean
        get() = prefs.getBoolean("screen_off", true)
        set(value) = prefs.edit().putBoolean("screen_off", value).apply()

    /** "Stay ready": keep screen sharing alive with no time limit while waiting for a controller. */
    var stayReady: Boolean
        get() = prefs.getBoolean("stay_ready", false)
        set(value) = prefs.edit().putBoolean("stay_ready", value).apply()

    /** Cap on the long edge of the mirrored video. */
    var maxVideoSize: Int
        get() = prefs.getInt("max_size", 1600)
        set(value) = prefs.edit().putInt("max_size", value).apply()

    /** The name the user gave this phone, as shown to the other phone. */
    val deviceName: String
        get() = Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
            ?.takeIf { it.isNotBlank() }
            ?: "${Build.MANUFACTURER} ${Build.MODEL}".trim()

    companion object {
        /** UDP port a controlled phone listens on (stored in pairing records). */
        const val SESSION_PORT = 47000

        /** Tailnet TCP port a controller showing a pairing code answers on. */
        const val PAIRING_PORT = 47001
    }
}

class TelesetApp : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
        // Rejoin the account's network if this phone signed in before.
        graph.tailnet.resume()
    }
}

val Context.graph: AppGraph get() = (applicationContext as TelesetApp).graph
