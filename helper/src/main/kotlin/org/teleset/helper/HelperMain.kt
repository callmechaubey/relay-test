// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.helper

import android.os.Looper
import android.os.Process
import android.util.Log
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.channels.ServerSocketChannel
import kotlin.system.exitProcess

/**
 * Entry point of the privileged helper.
 *
 * Launched through wireless debugging as the shell user:
 * `CLASSPATH=<app apk> app_process / org.teleset.helper.HelperMain --port=<p> --token=<hex>`
 *
 * It listens only on the loopback interface. SELinux forbids an ordinary app from
 * connecting to a unix socket owned by this shell-uid process, so the app↔helper hop
 * is loopback TCP instead; because TCP carries no peer UID, the app proves itself with
 * the shared [token] it passed on this command line.
 */
object HelperMain {
    const val TAG = "teleset-helper"

    @JvmStatic
    fun main(args: Array<String>) {
        fun arg(name: String): String? =
            args.firstNotNullOfOrNull { a -> a.removePrefix("--$name=").takeIf { it != a } }

        val port = arg("port")?.toIntOrNull()
        val token = arg("token")
        if (port == null || port !in 1..65535 || token.isNullOrEmpty()) {
            System.err.println("usage: HelperMain --port=<loopback port> --token=<hex>")
            exitProcess(2)
        }

        // The hidden framework classes (ActivityThread/FakeContext) construct a Handler
        // during init, which requires a Looper on the thread that first touches them.
        // Capture and injection are synchronous (own threads), so the looper only needs
        // to be prepared, not looping.
        if (Looper.myLooper() == null) {
            Looper.prepareMainLooper()
        }

        val server = try {
            ServerSocketChannel.open().apply {
                bind(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 1)
            }
        } catch (e: IOException) {
            // Port already bound: a helper is already running. Nothing to do.
            Log.i(TAG, "helper already running (loopback port $port busy)")
            exitProcess(0)
        }

        Log.i(TAG, "helper started as uid ${Process.myUid()} on loopback port $port")
        HelperServer(server, token).serveForever()
    }
}
