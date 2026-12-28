// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.app.pairing

import android.os.ParcelFileDescriptor
import android.util.Log
import org.teleset.app.AppGraph
import org.teleset.core.CoreException
import org.teleset.core.NativeCore
import org.teleset.app.keys.KeyVault
import org.teleset.app.keys.TrustedPeer
import org.teleset.app.net.TailnetDevice
import org.teleset.app.net.TailnetLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.ServerSocket
import java.net.Socket

/**
 * The controller's side of pairing: shows a rotating 6-digit code and runs the SPAKE2 exchange
 * with the receiver the user chose. The pairing server listens on loopback only; the account's
 * private network delivers connections to it from that receiver alone, and only when it is
 * signed in with the same account.
 *
 * The native code book is created and freed by the pairing thread itself, so it can
 * never be freed while a pairing exchange is still using it.
 */
class ControllerPairing(private val graph: AppGraph) {

    private companion object {
        const val TAG = "teleset-pairing"
    }

    sealed interface State {
        data object Starting : State
        data class Showing(val code: String, val remainingMs: Long) : State
        /** A phone connected; the code holds still until it finishes. */
        data class InProgress(val code: String) : State
        data class Locked(val remainingMs: Long) : State
        data class Paired(val peer: TrustedPeer) : State
        /** Shown briefly before a fresh code appears. */
        data class Rejected(val reason: String) : State
        data class Failed(val reason: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Starting)
    val state: StateFlow<State> = _state.asStateFlow()

    private val lock = Any()
    private var codeBook = 0L
    private var job: Job? = null
    @Volatile private var server: ServerSocket? = null
    @Volatile private var client: Socket? = null
    @Volatile private var holdOutcomeUntilMs = 0L

    fun start(scope: CoroutineScope, receiver: TailnetDevice) {
        if (job != null) return
        job = scope.launch(Dispatchers.IO) {
            val book = NativeCore.nativeCodeBookNew()
            synchronized(lock) { codeBook = book }
            try {
                val myPublic = graph.vault.publicKey(KeyVault.Slot.CONTROLLER_IDENTITY)
                val socket = ServerSocket(0, 1, TailnetLink.LOOPBACK).also { server = it }
                if (!graph.tailnet.exposePairing(socket.localPort, receiver)) {
                    _state.value = State.Failed("COULD NOT OPEN THE LINE. ARE YOU SIGNED IN?")
                    return@launch
                }
                launch { pollCode() }
                acceptLoop(socket, book, myPublic)
            } catch (e: KeyVault.LockedException) {
                _state.value = State.Failed("UNLOCK THIS PHONE TO PAIR.")
            } catch (e: Exception) {
                _state.update { if (it is State.Paired) it else State.Failed("PAIRING STOPPED.") }
            } finally {
                graph.tailnet.closePairing()
                runCatching { server?.close() }
                synchronized(lock) { codeBook = 0L }
                // acceptLoop has returned, so no exchange is using the code book.
                NativeCore.nativeCodeBookFree(book)
            }
        }
    }

    /** Stops advertising and aborts any exchange in progress. */
    fun stop() {
        runCatching { server?.close() }
        client?.let { c -> runCatching { c.shutdownInput(); c.shutdownOutput(); c.close() } }
        job?.cancel()
        job = null
    }

    private suspend fun pollCode() {
        while (currentCoroutineContext().isActive) {
            val values = synchronized(lock) { codeBook.takeIf { it != 0L }?.let { NativeCore.nativeCodeBookState(it) } }
            if (values != null && System.currentTimeMillis() >= holdOutcomeUntilMs) {
                val code = values[1].toString().padStart(6, '0')
                val next = when (values[0]) {
                    0L -> State.Showing(code, values[2])
                    1L -> State.InProgress(code)
                    else -> State.Locked(values[2])
                }
                _state.update { if (it is State.Paired) it else next }
            }
            delay(200)
        }
    }

    private fun acceptLoop(socket: ServerSocket, book: Long, myPublic: ByteArray) {
        while (!socket.isClosed) {
            val accepted = try {
                socket.accept()
            } catch (e: Exception) {
                return
            }
            client = accepted
            try {
                // Rust owns a duplicate of the descriptor; keeping ours lets stop() abort it.
                val fd = ParcelFileDescriptor.fromSocket(accepted).detachFd()
                val identity = NativeCore.nativePairAsController(fd, book, myPublic, graph.deviceName, emptyArray())
                val peer = TrustedPeer.from(identity, System.currentTimeMillis())
                graph.controlledDevices.put(peer)
                _state.value = State.Paired(peer)
                return
            } catch (e: CoreException) {
                val reason = when (e.code) {
                    CoreException.Code.WRONG_CODE -> "WRONG CODE"
                    CoreException.Code.DECLINED -> "REFUSED BY THE OTHER SET"
                    CoreException.Code.LOCKED -> "TOO MANY WRONG CODES"
                    CoreException.Code.VERSION -> "THE OTHER SET NEEDS AN UPDATE"
                    else -> "LINE BROKEN"
                }
                Log.w(TAG, "pairing failed: $reason (${e.code})")
                holdOutcomeUntilMs = System.currentTimeMillis() + 2_500
                _state.update { if (it is State.Paired) it else State.Rejected(reason) }
            } finally {
                runCatching { accepted.close() }
                client = null
            }
        }
    }
}
