// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.app.ui.pairing

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.teleset.app.graph
import org.teleset.app.net.TailnetState
import org.teleset.app.pairing.ControlledPairing
import org.teleset.app.pairing.ControlledPairing.State
import org.teleset.app.ui.components.CodeEntry
import org.teleset.app.ui.components.RubberStamp
import org.teleset.app.ui.components.StationRow
import org.teleset.app.ui.components.Telegram
import org.teleset.app.ui.components.TelegraphButton
import org.teleset.app.ui.theme.LocalTelegraph

/** Controlled: pick the controller from the account's phones, type its code, then decide whether to trust it. */
@Composable
fun ControlledPairScreen(onDone: () -> Unit) {
    val t = LocalTelegraph.current
    val graph = LocalContext.current.graph
    val scope = rememberCoroutineScope()
    val pairing = remember { ControlledPairing(graph) }
    DisposableEffect(Unit) { onDispose { pairing.cancel() } }

    val state by pairing.state.collectAsStateWithLifecycle()
    val stations by pairing.stations.collectAsStateWithLifecycle(initialValue = emptyList())
    val line by graph.tailnet.state.collectAsStateWithLifecycle()
    var code by remember { mutableStateOf("") }

    BackHandler(enabled = state !is State.Browsing && state !is State.Paired) {
        pairing.cancel()
        code = ""
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(t.paper)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        when (val s = state) {
            State.Browsing -> Telegram("Your operators") {
                if (line !is TailnetState.Running) {
                    Body("SIGN IN FIRST: ON THE HOME SCREEN, “LINE FROM ANYWHERE” → SIGN IN. ONLY PHONES SIGNED IN WITH YOUR ACCOUNT CAN PAIR. STOP")
                } else {
                    Body("ON THE CONTROLLER, OPEN “PAIR A NEW RECEIVER” AND CHOOSE THIS PHONE. THEN TAP THE CONTROLLER BELOW AND TYPE ITS CODE:")
                    Spacer(Modifier.height(8.dp))
                    if (stations.isEmpty()) {
                        Hint("NO OTHER PHONES ON YOUR ACCOUNT YET. SIGN IN TO TELESET WITH THE SAME ACCOUNT ON THE CONTROLLER.")
                    } else {
                        for (station in stations) {
                            StationRow(
                                station.label.uppercase(),
                                if (station.online) "ON YOUR ACCOUNT · TAP TO ENTER ITS CODE" else "OFFLINE",
                                onClick = if (station.online) ({
                                    code = ""
                                    pairing.pair(scope, station)
                                }) else null,
                            )
                        }
                    }
                }
            }

            is State.Connecting -> Telegram("Ringing") { Body("CONNECTING TO ${s.station.uppercase()}…") }

            is State.EnterCode -> Telegram("Enter the code") {
                Body("TYPE THE CODE SHOWN ON ${s.station.uppercase()}.")
                Spacer(Modifier.height(16.dp))
                CodeEntry(code, { code = it }, Modifier.align(Alignment.CenterHorizontally))
                Spacer(Modifier.height(16.dp))
                Row(Modifier.align(Alignment.CenterHorizontally), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TelegraphButton("Cancel", onClick = { pairing.cancel(); code = "" })
                    TelegraphButton("Send", onClick = { pairing.submitCode(code) }, primary = true, enabled = code.length == 6)
                }
            }

            State.Checking -> Telegram("Checking") { Body("VERIFYING THE CODE WITHOUT SENDING IT…") }

            is State.ConfirmTrust -> Telegram("Trust this operator?") {
                Body(
                    "${s.controllerName.uppercase()} WILL BE ABLE TO SEE AND OPERATE THIS PHONE WHENEVER IT CONNECTS, " +
                        "EVEN WITH THE SCREEN OFF. THIS PHONE WILL ALWAYS SHOW WHEN IT IS BEING CONTROLLED, " +
                        "AND YOU CAN REMOVE THE OPERATOR AT ANY TIME.",
                )
                Spacer(Modifier.height(16.dp))
                Row(Modifier.align(Alignment.CenterHorizontally), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TelegraphButton("Refuse", onClick = { pairing.answerTrust(false) })
                    TelegraphButton("Trust", onClick = { pairing.answerTrust(true) }, primary = true)
                }
            }

            is State.Paired -> Telegram("Paired") {
                Body("${s.peer.name.uppercase()} MAY NOW OPERATE THIS PHONE.")
                Spacer(Modifier.height(16.dp))
                RubberStamp("Trusted", t.oxblood, Modifier.align(Alignment.CenterHorizontally))
            }

            is State.Failed -> Telegram("Not paired") {
                Body(s.reason)
                Spacer(Modifier.height(16.dp))
                RubberStamp("Refused", t.oxblood, Modifier.align(Alignment.CenterHorizontally))
                if (s.retryable) {
                    Spacer(Modifier.height(16.dp))
                    TelegraphButton("Try again", onClick = { code = ""; pairing.reset() }, Modifier.align(Alignment.CenterHorizontally))
                }
            }
        }

        TelegraphButton(if (state is State.Paired) "Done" else "Back", onClick = onDone, primary = state is State.Paired)
    }
}
