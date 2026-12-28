// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.app.pairing

import android.os.ParcelFileDescriptor
import android.util.Log
import org.teleset.app.AppGraph
import org.teleset.core.CoreException
import org.teleset.core.NativeCore
import org.teleset.core.PairingUi
import org.teleset.core.PeerIdentity
import org.teleset.app.keys.KeyVault
import org.teleset.app.keys.TrustedPeer
import org.teleset.app.net.LocalAddresses
import org.teleset.app.net.TailnetDevice
import org.teleset.app.net.TailnetLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The controlled phone's side of pairing: pick the controller from the phones signed in with the
 * same account, type the code it shows, then confirm "Trust <name>?". The connection goes over
 * the account's private network. Only after Trust is anything stored.
 */
class ControlledPairing(private val graph: AppGraph) {

    private companion object {
        const val TAG = "teleset-pairing"
    }

    sealed interface State {
        data object Browsing : State
        data class Connecting(val station: String) : State
        data class EnterCode(val station: String) : State
        data object Checking : State
        data class ConfirmTrust(val controllerName: String) : State
        data class Paired(val peer: TrustedPeer) : State
        data class Failed(val reason: String, val retryable: Boolean) : State
    }

    /** The other Teleset phones on this account. */
    val stations: Flow<List<TailnetDevice>> = graph.tailnet.devices()

    private val _state = MutableStateFlow<State>(State.Browsing)
    val state: StateFlow<State> = _state.asStateFlow()

    /** Answers handed from the UI to the blocked pairing thread. */
    private val codes = LinkedBlockingQueue<Answer<String>>()
    private val trust = LinkedBlockingQueue<Answer<Boolean>>()
    private var job: Job? = null
    @Volatile private var socket: Socket? = null
    @Volatile private var pathPort = 0

    private class Answer<T>(val value: T?)

    fun pair(scope: CoroutineScope, station: TailnetDevice) {
        if (job?.isActive == true) return
        codes.clear()
        trust.clear()
        _state.value = State.Connecting(station.label)
        job = scope.launch(Dispatchers.IO) { run(station) }
    }

    fun submitCode(code: String) {
        _state.value = State.Checking
        codes.offer(Answer(code))
    }

    fun answerTrust(trusted: Boolean) {
        _state.value = State.Checking
        trust.offer(Answer(trusted))
    }

    /** Abandons an attempt in progress and returns to the station list. */
    fun cancel() {
        codes.offer(Answer(null))
        trust.offer(Answer(false))
        // Shutting the connection down makes the blocked native exchange return at once.
        socket?.let { s -> runCatching { s.shutdownInput(); s.shutdownOutput(); s.close() } }
        job?.cancel()
        job = null
        _state.value = State.Browsing
    }

    fun reset() {
        _state.value = State.Browsing
    }

    private fun run(station: TailnetDevice) {
        try {
            val myPublic = graph.vault.publicKey(KeyVault.Slot.CONTROLLED_IDENTITY)
            val addresses = LocalAddresses.forPort(AppGraph.SESSION_PORT).toTypedArray()
            val port = graph.tailnet.openPairingPath(station) ?: throw java.io.IOException("no path")
            pathPort = port
            val connection = Socket().apply { connect(InetSocketAddress(TailnetLink.LOOPBACK, port), 5_000) }
            socket = connection
            // Rust owns a duplicate of the descriptor; keeping ours lets cancel() abort it.
            val fd = ParcelFileDescriptor.fromSocket(connection).detachFd()

            val ui = object : PairingUi {
                override fun enterCode(): String? {
                    _state.value = State.EnterCode(station.label)
                    return codes.poll(2, TimeUnit.MINUTES)?.value
                }

                override fun confirmTrust(controller: PeerIdentity): Boolean {
                    _state.value = State.ConfirmTrust(controller.name)
                    return trust.poll(2, TimeUnit.MINUTES)?.value ?: false
                }
            }
            val identity = NativeCore.nativePairAsControlled(fd, myPublic, graph.deviceName, addresses, ui)
            val peer = TrustedPeer.from(identity, System.currentTimeMillis())
            graph.controllers.put(peer)
            _state.value = State.Paired(peer)
        } catch (e: CoreException) {
            Log.w(TAG, "pairing with ${station.label} failed: ${e.code}")
            _state.value = when (e.code) {
                CoreException.Code.WRONG_CODE -> State.Failed("WRONG CODE. A NEW ONE IS SHOWING NOW.", retryable = true)
                CoreException.Code.LOCKED -> State.Failed("TOO MANY WRONG CODES. TRY AGAIN IN ${(e.lockedForMs + 999) / 1000} SECONDS.", retryable = true)
                CoreException.Code.DECLINED -> State.Failed("NOT TRUSTED. NOTHING WAS STORED.", retryable = true)
                CoreException.Code.VERSION -> State.Failed("THE OTHER SET RUNS A DIFFERENT VERSION.", retryable = false)
                CoreException.Code.CLOSED -> State.Browsing
                else -> State.Failed("THE LINE WAS BROKEN.", retryable = true)
            }
        } catch (e: KeyVault.LockedException) {
            _state.value = State.Failed("UNLOCK THIS PHONE TO PAIR.", retryable = true)
        } catch (e: Exception) {
            Log.w(TAG, "could not reach ${station.label}: ${e.message}")
            _state.value = State.Failed(
                "COULD NOT REACH ${station.label.uppercase()}. OPEN “PAIR A NEW RECEIVER” ON IT AND CHOOSE THIS PHONE.",
                retryable = true,
            )
        } finally {
            socket?.let { runCatching { it.close() } }
            socket = null
            if (pathPort != 0) {
                graph.tailnet.closePath(pathPort)
                pathPort = 0
            }
        }
    }
}
