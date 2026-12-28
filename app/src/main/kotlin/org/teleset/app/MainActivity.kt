// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.app

import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.teleset.app.controller.ActiveSession
import org.teleset.core.NativeCore
import org.teleset.app.ui.home.HomeScreen
import org.teleset.app.ui.home.Role
import org.teleset.app.ui.pairing.ControlledPairScreen
import org.teleset.app.ui.pairing.ControllerPairScreen
import org.teleset.app.ui.session.SessionScreen
import org.teleset.app.ui.theme.TelegraphTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val coreVersion = NativeCore.version()
        setContent {
            TelegraphTheme {
                App(graph, coreVersion)
            }
        }
    }

    /** While mirroring, the volume keys operate the other phone. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        ActiveSession.current?.onHardwareKey(event) == true || super.dispatchKeyEvent(event)
}

private object Routes {
    const val HOME = "home"
    const val PAIR = "pair"
    const val SESSION = "session:"
}

@Composable
private fun App(graph: AppGraph, coreVersion: String) {
    var route by rememberSaveable { mutableStateOf(Routes.HOME) }
    var role by remember { mutableStateOf(graph.role) }
    val store = if (role == Role.CONTROLLER) graph.controlledDevices else graph.controllers
    val peers by store.peers.collectAsStateWithLifecycle()
    // The file is the truth: refresh the copy in memory whenever this list is shown.
    LaunchedEffect(store) { withContext(Dispatchers.IO) { store.reload() } }

    if (route != Routes.HOME) BackHandler { route = Routes.HOME }

    when {
        route == Routes.PAIR && role == Role.CONTROLLER -> ControllerPairScreen(onDone = { route = Routes.HOME })
        route == Routes.PAIR -> ControlledPairScreen(onDone = { route = Routes.HOME })
        route.startsWith(Routes.SESSION) -> {
            val peer = graph.controlledDevices.find(route.removePrefix(Routes.SESSION))
            if (peer == null) {
                // The peer was removed; go home (outside composition).
                LaunchedEffect(route) { route = Routes.HOME }
            } else {
                SessionScreen(peer, onExit = { route = Routes.HOME })
            }
        }
        else -> HomeScreen(
            role = role,
            onRoleChange = {
                role = it
                graph.role = it
            },
            peers = peers,
            coreVersion = coreVersion,
            onPair = { route = Routes.PAIR },
            onOperate = { route = Routes.SESSION + it.id },
            onRemove = { store.remove(it) },
        )
    }
}
