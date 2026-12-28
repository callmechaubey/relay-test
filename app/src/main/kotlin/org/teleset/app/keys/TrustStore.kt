// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.app.keys

import android.content.Context
import android.util.Base64
import android.util.Log
import org.teleset.core.PeerIdentity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** A paired phone, as remembered after pairing. */
data class TrustedPeer(
    val publicKey: ByteArray,
    val name: String,
    /** `host:port` addresses (LAN, Tailscale) the controlled phone can be reached at. */
    val addresses: List<String>,
    val pairedAtMs: Long,
) {
    /** Stable id for lists and navigation: the base64 of the public key. */
    val id: String get() = Base64.encodeToString(publicKey, Base64.NO_WRAP or Base64.URL_SAFE)

    override fun equals(other: Any?) = other is TrustedPeer && publicKey.contentEquals(other.publicKey)
    override fun hashCode() = publicKey.contentHashCode()

    companion object {
        fun from(identity: PeerIdentity, nowMs: Long) =
            TrustedPeer(identity.publicKey, identity.name, identity.addresses.toList(), nowMs)
    }
}

/**
 * The encrypted list of paired phones. A controller keeps the controlled phones it
 * may operate; a controlled phone keeps the controllers it trusts.
 */
class TrustStore(context: Context, private val vault: KeyVault, fileName: String) {
    private val file = File(context.noBackupFilesDir, fileName)
    private val _peers = MutableStateFlow(load())
    val peers: StateFlow<List<TrustedPeer>> = _peers.asStateFlow()

    fun isTrusted(publicKey: ByteArray): Boolean = _peers.value.any { it.publicKey.contentEquals(publicKey) }

    fun find(id: String): TrustedPeer? = _peers.value.firstOrNull { it.id == id }

    /** Re-reads the list from disk. Logs when the copy in memory had fallen behind the file. */
    @Synchronized
    fun reload() {
        val fresh = current()
        if (fresh.map { it.id }.toSet() != _peers.value.map { it.id }.toSet()) {
            Log.w(TAG, "trusted list was stale: ${_peers.value.size} in memory, ${fresh.size} on disk")
        }
        _peers.value = fresh
    }

    /** Adds or replaces (same key) a peer. */
    @Synchronized
    fun put(peer: TrustedPeer) {
        save(current().filterNot { it == peer } + peer)
    }

    @Synchronized
    fun remove(peer: TrustedPeer) {
        save(current().filterNot { it == peer })
    }

    @Synchronized
    fun updateAddresses(publicKey: ByteArray, addresses: List<String>) {
        save(current().map { if (it.publicKey.contentEquals(publicKey)) it.copy(addresses = addresses) else it })
    }

    /**
     * The list as it is on disk, so a copy that fell behind can't overwrite peers saved since.
     * If the file can't be read right now, the copy in memory is used, as before.
     */
    private fun current(): List<TrustedPeer> = try {
        load()
    } catch (e: Exception) {
        Log.e(TAG, "could not read ${file.name}; using the copy in memory", e)
        _peers.value
    }

    private fun save(list: List<TrustedPeer>) {
        val json = JSONArray()
        for (p in list) {
            json.put(
                JSONObject()
                    .put("key", Base64.encodeToString(p.publicKey, Base64.NO_WRAP))
                    .put("name", p.name)
                    .put("addresses", JSONArray(p.addresses))
                    .put("pairedAt", p.pairedAtMs),
            )
        }
        KeyVault.writeAtomically(file, vault.encrypt(KeyVault.Slot.STORE, json.toString().toByteArray()))
        _peers.value = list
    }

    private fun load(): List<TrustedPeer> {
        if (!file.exists()) return emptyList()
        val json = JSONArray(String(vault.decrypt(KeyVault.Slot.STORE, file.readBytes())))
        return List(json.length()) { i ->
            val o = json.getJSONObject(i)
            val addrs = o.getJSONArray("addresses")
            TrustedPeer(
                publicKey = Base64.decode(o.getString("key"), Base64.NO_WRAP),
                name = o.getString("name"),
                addresses = List(addrs.length()) { addrs.getString(it) },
                pairedAtMs = o.getLong("pairedAt"),
            )
        }
    }

    companion object {
        private const val TAG = "teleset-trust"

        /** On a controller: the controlled phones it may operate. */
        const val CONTROLLED_DEVICES = "trusted_controlled.bin"

        /** On a controlled phone: the controllers allowed to operate it. */
        const val CONTROLLERS = "trusted_controllers.bin"
    }
}
