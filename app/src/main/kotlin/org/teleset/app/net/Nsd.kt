// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.app.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.ext.SdkExtensions
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Service types advertised on the local network. */
object ServiceTypes {
    /** A controller showing a pairing code. */
    const val PAIRING = "_teleset-pair._tcp"

    /** A controlled phone ready to be operated. */
    const val SESSION = "_teleset._udp"
}

data class FoundService(val name: String, val host: InetAddress, val port: Int)

/** Thin wrapper over NsdManager (mDNS/DNS-SD) for advertising and finding services. */
class Nsd(context: Context) {
    private val manager = context.getSystemService(NsdManager::class.java)
    private val executor = Executors.newSingleThreadExecutor()

    /** Advertises a service until the returned handle is closed. */
    fun advertise(type: String, name: String, port: Int): AutoCloseable {
        val info = NsdServiceInfo().apply {
            serviceName = name
            serviceType = type
            this.port = port
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {}
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
        }
        manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        return AutoCloseable { runCatching { manager.unregisterService(listener) } }
    }

    /** Emits the current list of resolved services of [type] while collected. */
    fun browse(type: String): Flow<List<FoundService>> = callbackFlow {
        val found = LinkedHashMap<String, FoundService>()
        val resolving = mutableSetOf<String>()
        fun publish() = trySend(found.values.toList())

        val discovery = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                close()
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}

            override fun onServiceFound(info: NsdServiceInfo) {
                synchronized(found) {
                    if (!resolving.add(info.serviceName)) return
                }
                resolve(info) { resolved ->
                    synchronized(found) {
                        resolving.remove(info.serviceName)
                        if (resolved != null) found[resolved.name] = resolved
                        publish()
                    }
                }
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                synchronized(found) {
                    found.remove(info.serviceName)
                    publish()
                }
            }
        }
        publish()
        manager.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, discovery)
        awaitClose { runCatching { manager.stopServiceDiscovery(discovery) } }
    }

    private fun resolve(info: NsdServiceInfo, done: (FoundService?) -> Unit) {
        if (hasServiceInfoCallback()) {
            resolveModern(info, done)
        } else {
            resolveLegacy(info, done)
        }
    }

    /** Android 14+ (and updated Android 13 modules): one-shot service info callback. */
    @Suppress("NewApi")
    private fun resolveModern(info: NsdServiceInfo, done: (FoundService?) -> Unit) {
        var finished = false
        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) = finish(null)
            override fun onServiceUpdated(updated: NsdServiceInfo) {
                val host = updated.hostAddresses.firstOrNull { it is java.net.Inet4Address } ?: updated.hostAddresses.firstOrNull()
                finish(host?.let { FoundService(updated.serviceName, it, updated.port) })
            }
            override fun onServiceLost() = finish(null)
            override fun onServiceInfoCallbackUnregistered() {}

            fun finish(result: FoundService?) {
                if (finished) return
                finished = true
                runCatching { manager.unregisterServiceInfoCallback(this) }
                done(result)
            }
        }
        manager.registerServiceInfoCallback(info, executor, callback)
    }

    /** Older Android: resolveService, which only allows one resolve at a time. */
    @Suppress("DEPRECATION")
    private fun resolveLegacy(info: NsdServiceInfo, done: (FoundService?) -> Unit) {
        executor.execute {
            val finished = CountDownLatch(1)
            val result = AtomicReference<FoundService?>(null)
            manager.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = finished.countDown()
                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    result.set(serviceInfo.host?.let { FoundService(serviceInfo.serviceName, it, serviceInfo.port) })
                    finished.countDown()
                }
            })
            // Serialise resolves: wait (bounded) for this one before starting the next.
            finished.await(5, TimeUnit.SECONDS)
            done(result.get())
        }
    }

    private fun hasServiceInfoCallback(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                SdkExtensions.getExtensionVersion(Build.VERSION_CODES.TIRAMISU) >= 7)
}
