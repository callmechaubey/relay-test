// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.app.net

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface

/** This phone's reachable addresses, to hand to a controller during pairing. */
object LocalAddresses {

    /** Tailscale gives each device an address in 100.64.0.0/10 (CGNAT space). */
    fun isTailscale(a: InetAddress): Boolean {
        val b = a.address
        return when (a) {
            is Inet4Address -> (b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xC0) == 0x40
            // Tailscale's IPv6 range: fd7a:115c:a1e0::/48
            is Inet6Address -> b.size == 16 && b[0] == 0xFD.toByte() && b[1] == 0x7A.toByte() &&
                b[2] == 0x11.toByte() && b[3] == 0x5C.toByte() && b[4] == 0xA1.toByte() && b[5] == 0xE0.toByte()
            else -> false
        }
    }

    /**
     * `host:port` strings: private LAN IPv4 addresses first, then Tailscale ones.
     * Link-local, loopback and mobile-carrier addresses are left out.
     */
    fun forPort(port: Int): List<String> {
        val lan = mutableListOf<String>()
        val tailscale = mutableListOf<String>()
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList() }.getOrNull().orEmpty()
        for (nif in interfaces) {
            if (!runCatching { nif.isUp && !nif.isLoopback }.getOrDefault(false)) continue
            for (a in nif.inetAddresses.toList()) {
                when {
                    isTailscale(a) -> tailscale += format(a, port)
                    a is Inet4Address && a.isSiteLocalAddress -> lan += format(a, port)
                }
            }
        }
        return (lan + tailscale).distinct()
    }

    fun format(a: InetAddress, port: Int): String {
        val host = a.hostAddress.orEmpty().substringBefore('%')
        return if (a is Inet6Address) "[$host]:$port" else "$host:$port"
    }
}
