// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.app.ui.pairing

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.teleset.app.graph
import org.teleset.app.net.TailnetDevice
import org.teleset.app.net.TailnetState
import org.teleset.app.ui.components.StationRow
import org.teleset.app.pairing.ControllerPairing
import org.teleset.app.pairing.ControllerPairing.State
import org.teleset.app.ui.components.RubberStamp
import org.teleset.app.ui.components.Telegram
import org.teleset.app.ui.components.TelegraphButton
import org.teleset.app.ui.components.TickerCode
import org.teleset.app.ui.theme.LocalTelegraph

/**
 * Controller: choose which of the account's phones to pair with, then show the pairing code for
 * that phone to type. Only phones signed in with the same account are listed or let through.
 */
@Composable
fun ControllerPairScreen(onDone: () -> Unit) {
    var receiver by remember { mutableStateOf<TailnetDevice?>(null) }
    when (val r = receiver) {
        null -> ChooseReceiver(onChoose = { receiver = it }, onCancel = onDone)
        else -> PairingCode(r, onDone)
    }
}

@Composable
private fun ChooseReceiver(onChoose: (TailnetDevice) -> Unit, onCancel: () -> Unit) {
    val t = LocalTelegraph.current
    val link = LocalContext.current.graph.tailnet
    val line by link.state.collectAsStateWithLifecycle()
    val devicesFlow = remember(link) { link.devices() }
    val devices by devicesFlow.collectAsStateWithLifecycle(initialValue = emptyList())

    Column(
        Modifier
            .fillMaxSize()
            .background(t.paper)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Telegram("Choose the receiver") {
            when {
                line !is TailnetState.Running ->
                    Body("SIGN IN FIRST: ON THE HOME SCREEN, “LINE FROM ANYWHERE” → SIGN IN. ONLY PHONES SIGNED IN WITH YOUR ACCOUNT CAN BE PAIRED. STOP")
                devices.isEmpty() ->
                    Body("NO OTHER PHONES ON YOUR ACCOUNT YET. SIGN IN TO TELESET WITH THE SAME ACCOUNT ON THE PHONE YOU WANT TO CONTROL. STOP")
                else -> {
                    Body("YOUR PHONES ON THE SAME ACCOUNT. CHOOSE THE ONE TO CONTROL:")
                    Spacer(Modifier.height(8.dp))
                    for (d in devices) {
                        StationRow(
                            d.label.uppercase(),
                            if (d.online) "ONLINE · TAP TO PAIR" else "OFFLINE",
                            onClick = if (d.online) ({ onChoose(d) }) else null,
                        )
                    }
                }
            }
        }
        TelegraphButton("Cancel", onClick = onCancel)
    }
}

/** Shows the code for [receiver] to type, and pairs with it alone. */
@Composable
private fun PairingCode(receiver: TailnetDevice, onDone: () -> Unit) {
    val t = LocalTelegraph.current
    val graph = LocalContext.current.graph
    val scope = rememberCoroutineScope()
    val pairing = remember(receiver) { ControllerPairing(graph) }
    DisposableEffect(pairing) {
        pairing.start(scope, receiver)
        onDispose { pairing.stop() }
    }
    val state by pairing.state.collectAsStateWithLifecycle()

    Column(
        Modifier
            .fillMaxSize()
            .background(t.paper)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Telegram("Pairing code") {
            when (val s = state) {
                State.Starting -> Body("OPENING THE WIRE…")
                is State.Showing -> {
                    Body("ON ${receiver.label.uppercase()}: SWITCH THE LEVER TO CONTROLLED, CHOOSE “PAIR WITH AN OPERATOR”, PICK THIS PHONE AND TYPE:")
                    Spacer(Modifier.height(16.dp))
                    TickerCode(s.code, s.remainingMs / 30_000f, Modifier.fillMaxWidth())
                    Spacer(Modifier.height(8.dp))
                    Hint("A NEW CODE IN ${(s.remainingMs + 999) / 1000} S. STOP")
                }
                is State.InProgress -> {
                    Body("A PHONE IS PAIRING. THE CODE HOLDS STILL UNTIL IT FINISHES.")
                    Spacer(Modifier.height(16.dp))
                    TickerCode(s.code, null, Modifier.fillMaxWidth())
                }
                is State.Locked -> {
                    Body("TOO MANY WRONG CODES. PAIRING RESUMES IN ${(s.remainingMs + 999) / 1000} SECONDS.")
                    Spacer(Modifier.height(16.dp))
                    RubberStamp("Locked", t.oxblood, Modifier.align(Alignment.CenterHorizontally))
                }
                is State.Rejected -> {
                    Spacer(Modifier.height(8.dp))
                    RubberStamp(s.reason, t.oxblood, Modifier.align(Alignment.CenterHorizontally))
                    Spacer(Modifier.height(8.dp))
                    Hint("A FRESH CODE FOLLOWS.")
                }
                is State.Paired -> {
                    Body("${s.peer.name.uppercase()} IS NOW ON YOUR WIRE. YOU MAY OPERATE IT FROM THE STATION REGISTER.")
                    Spacer(Modifier.height(16.dp))
                    RubberStamp("Approved", t.oxblood, Modifier.align(Alignment.CenterHorizontally))
                }
                is State.Failed -> Body(s.reason)
            }
        }

        TelegraphButton(
            if (state is State.Paired) "Done" else "Cancel",
            onClick = onDone,
            primary = state is State.Paired,
        )
    }
}

@Composable
internal fun Body(text: String) {
    Text(text, style = MaterialTheme.typography.bodyLarge, color = LocalTelegraph.current.ink)
}

@Composable
internal fun Hint(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = LocalTelegraph.current.inkFaded,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
}
