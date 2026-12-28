// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.app.net

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.teleset.app.AppGraph
import org.teleset.tailnet.Tailnet
import java.io.File
import java.net.InetAddress
import java.net.NetworkInterface

/** Where this phone stands on the account's private network. */
sealed interface TailnetState {
    data object SignedOut : TailnetState
    data object Starting : TailnetState
    data class NeedsSignIn(val url: String) : TailnetState
    data class Running(val ip: String, val login: String) : TailnetState
    data class Failed(val reason: String) : TailnetState
}

/** Another Teleset phone signed in with the same account. */
data class TailnetDevice(
    /** Tailnet host name, `teleset-…`. */
    val hostname: String,
    /** For display: the host name without the prefix. */
    val label: String,
    val ip: String,
    val online: Boolean,
    /** True when packets go straight to the phone, false when a relay carries them. */
    val direct: Boolean,
)

/**
 * The phone's line to the account's private network (Tailscale's engine, embedded; see `tailnet/`).
 * Phones signed in with the same account see each other from any network.
 *
 * The engine runs inside the app. Teleset's own sockets stay as they are: [openPath] gives a
 * loopback port that leads to another phone, and [expose] makes this phone's receiver answer
 * on the tailnet.
 */
class TailnetLink(private val context: Context, private val deviceName: () -> String) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val prefs = context.getSharedPreferences("tailnet", Context.MODE_PRIVATE)

    private val _state = MutableStateFlow<TailnetState>(TailnetState.SignedOut)
    val state: StateFlow<TailnetState> = _state.asStateFlow()

    @Volatile private var engineStarted = false
    @Volatile private var exposedPort = 0
    @Volatile private var wantedExposePort = 0

    /** True once this phone is signed in and on the account's network. */
    val isOnline: Boolean get() = _state.value is TailnetState.Running

    /** Whether the user signed in before, so the line comes up without asking. */
    private val signedInBefore: Boolean get() = prefs.getBoolean(KEY_SIGNED_IN, false)

    /** Brings the line up in the background if this phone was signed in before. */
    fun resume() {
        if (signedInBefore) scope.launch { bringUp(interactive = false) }
    }

    /** The user tapped Sign in: opens the account's sign-in page in the browser if needed. */
    fun signIn() {
        scope.launch { bringUp(interactive = true) }
    }

    /** Opens the sign-in page again (the user closed the browser before finishing). */
    fun reopenSignIn() {
        (state.value as? TailnetState.NeedsSignIn)?.let { scope.launch { openBrowser(it.url) } }
    }

    fun signOut() {
        scope.launch {
            lock.withLock {
                runCatching { Tailnet.logout() }.onFailure { Log.w(TAG, "logout: ${it.message}") }
                prefs.edit().putBoolean(KEY_SIGNED_IN, false).apply()
                exposedPort = 0
                _state.value = TailnetState.SignedOut
            }
        }
    }

    private suspend fun bringUp(interactive: Boolean) = lock.withLock {
        if (_state.value is TailnetState.Running) return@withLock
        _state.value = TailnetState.Starting
        try {
            startEngine()
            val url = Tailnet.loginURL(LOGIN_URL_TIMEOUT_MS)
            if (url.isNotEmpty()) {
                _state.value = TailnetState.NeedsSignIn(url)
                if (!interactive) return@withLock // signed out elsewhere: wait for a tap
                openBrowser(url)
            }
            val ip = Tailnet.waitRunning(if (url.isEmpty()) JOIN_TIMEOUT_MS else SIGN_IN_TIMEOUT_MS)
            prefs.edit().putBoolean(KEY_SIGNED_IN, true).apply()
            val login = runCatching { JSONObject(Tailnet.status()).optString("selfLogin") }.getOrDefault("")
            _state.value = TailnetState.Running(ip, login)
            Log.i(TAG, "on the tailnet as $ip ($login)")
            exposeIfWanted()
        } catch (e: LinkageError) {
            // The Go library is built for arm64 only while we test (missing .so, or its class
            // failed to initialise on an earlier call).
            _state.value = TailnetState.Failed("NOT AVAILABLE ON THIS PHONE YET")
        } catch (e: Exception) {
            Log.w(TAG, "tailnet: ${e.message}")
            _state.value = TailnetState.Failed(e.message ?: "COULD NOT REACH THE ACCOUNT")
        }
    }

    private fun startEngine() {
        if (engineStarted) return
        Tailnet.setInterfaces(describeInterfaces())
        val dir = File(context.noBackupFilesDir, "tailnet").apply { mkdirs() }
        Tailnet.start(dir.absolutePath, CONTROL_URL, hostnameFor(deviceName()))
        watchNetworks()
        engineStarted = true
    }

    private suspend fun openBrowser(url: String) = withContext(Dispatchers.Main) {
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { Log.w(TAG, "could not open the sign-in page: ${it.message}") }
    }

    /** Keeps the engine's view of the phone's networks current (Android hides them from Go). */
    private fun watchNetworks() {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = refreshInterfaces()
            override fun onLost(network: Network) = refreshInterfaces()
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) = refreshInterfaces()
        })
    }

    private fun refreshInterfaces() {
        runCatching {
            Tailnet.setInterfaces(describeInterfaces())
            // Without this the engine re-checks only every 10 minutes on Android.
            Tailnet.networkChanged()
        }.onFailure { Log.w(TAG, "interfaces: ${it.message}") }
    }

    /**
     * Controlled phone: answer on the tailnet. Datagrams to this phone's tailnet address and the
     * session port go to the receiver listening on [localPort]. Remembered until the line is up.
     */
    fun expose(localPort: Int) {
        wantedExposePort = localPort
        scope.launch { lock.withLock { exposeIfWanted() } }
    }

    private fun exposeIfWanted() {
        val port = wantedExposePort
        if (port == 0 || exposedPort == port || _state.value !is TailnetState.Running) return
        if (exposedPort != 0) {
            Log.w(TAG, "receiver moved from port $exposedPort to $port; the tailnet still leads to the old one")
            return
        }
        try {
            Tailnet.expose(AppGraph.SESSION_PORT.toLong(), port.toLong())
            exposedPort = port
        } catch (e: Exception) {
            Log.w(TAG, "expose: ${e.message}")
        }
    }

    /** The other Teleset phones on this account, refreshed every few seconds while collected. */
    fun devices(): Flow<List<TailnetDevice>> = flow {
        while (true) {
            emit(if (_state.value is TailnetState.Running) currentDevices() else emptyList())
            delay(DEVICE_REFRESH_MS)
        }
    }.flowOn(Dispatchers.IO)

    private fun currentDevices(): List<TailnetDevice> = runCatching {
        val st = JSONObject(Tailnet.status())
        val me = st.optString("selfLogin")
        val peers = st.optJSONArray("peers") ?: return@runCatching emptyList()
        (0 until peers.length()).mapNotNull { i ->
            val p = peers.getJSONObject(i)
            val name = p.optString("name")
            val ips = p.optJSONArray("ips")
            val ip4 = (0 until (ips?.length() ?: 0)).map { ips!!.getString(it) }.firstOrNull { '.' in it }
            if (!name.startsWith(PREFIX) || ip4 == null || (me.isNotEmpty() && p.optString("login") != me)) {
                null
            } else {
                TailnetDevice(
                    hostname = name,
                    label = name.removePrefix(PREFIX).replace('-', ' '),
                    ip = ip4,
                    online = p.optBoolean("online"),
                    direct = p.optString("direct").isNotEmpty(),
                )
            }
        }.sortedBy { it.label }
    }.getOrElse {
        Log.w(TAG, "status: ${it.message}")
        emptyList()
    }

    /**
     * Controller: a loopback port that leads to the paired phone called [peerName] over the
     * tailnet, or null when that phone isn't on the account (or the line is down). Close it with
     * [closePath] when the session ends.
     */
    fun openPath(peerName: String): Int? {
        if (_state.value !is TailnetState.Running) return null
        val device = currentDevices().firstOrNull { it.hostname == hostnameFor(peerName) } ?: return null
        return try {
            Tailnet.connect("${device.ip}:${AppGraph.SESSION_PORT}").toInt().also {
                Log.i(TAG, "path to ${device.hostname} (${device.ip}) via 127.0.0.1:$it")
            }
        } catch (e: Exception) {
            Log.w(TAG, "path to ${device.hostname}: ${e.message}")
            null
        }
    }

    fun closePath(port: Int) {
        runCatching { Tailnet.disconnect(port.toLong()) }
    }

    /**
     * Controller showing a pairing code: accept the pairing connection on the tailnet, only from
     * [receiver] and only if it is signed in with this phone's account, and pass it to the
     * pairing server on loopback [localPort].
     */
    fun exposePairing(localPort: Int, receiver: TailnetDevice): Boolean = try {
        Tailnet.exposeTCP(AppGraph.PAIRING_PORT.toLong(), localPort.toLong(), receiver.ip)
        true
    } catch (e: Exception) {
        Log.w(TAG, "pairing listener: ${e.message}")
        false
    }

    fun closePairing() {
        runCatching { Tailnet.unexpose(AppGraph.PAIRING_PORT.toLong()) }
    }

    /** Receiver: a loopback port that leads to [controller]'s pairing listener. Close with [closePath]. */
    fun openPairingPath(controller: TailnetDevice): Int? = try {
        Tailnet.connectTCP("${controller.ip}:${AppGraph.PAIRING_PORT}").toInt()
    } catch (e: Exception) {
        Log.w(TAG, "pairing path to ${controller.hostname}: ${e.message}")
        null
    }

    /** Builds the interface list in the format `tailnet.SetInterfaces` reads. */
    private fun describeInterfaces(): String = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().joinToString("\n") { ni ->
            val addrs = ni.interfaceAddresses.orEmpty()
            val flags = buildString {
                if (ni.isUp) append('u')
                if (ni.isLoopback) append('l')
                if (ni.isPointToPoint) append('p')
                if (ni.supportsMulticast()) append('m')
                if (addrs.any { it.broadcast != null }) append('b')
            }
            val list = addrs.mapNotNull { ia ->
                ia.address?.hostAddress?.substringBefore('%')?.let { "$it/${ia.networkPrefixLength}" }
            }.joinToString(",")
            "${ni.name}|${ni.index}|${ni.mtu}|$flags|$list"
        }
    }.getOrElse {
        Log.w(TAG, "listing interfaces: ${it.message}")
        ""
    }

    companion object {
        private const val TAG = "teleset-tailnet"
        private const val KEY_SIGNED_IN = "signed_in"
        /** Empty: Tailscale's own coordination servers (the user signs in with Google etc.). */
        private const val CONTROL_URL = ""
        private const val PREFIX = "teleset-"
        private const val LOGIN_URL_TIMEOUT_MS = 20_000L
        private const val JOIN_TIMEOUT_MS = 60_000L
        private const val SIGN_IN_TIMEOUT_MS = 10 * 60_000L
        private const val DEVICE_REFRESH_MS = 3_000L

        /**
         * The loopback address the Go side uses (127.0.0.1). Android's getLoopbackAddress() is
         * ::1, a different address: a socket on one never meets a socket on the other, which made
         * every pairing fail at once.
         */
        val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

        /** `teleset-` plus the device name, in the letters a tailnet host name allows. */
        fun hostnameFor(name: String): String =
            PREFIX + name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(50).ifEmpty { "phone" }
    }
}
