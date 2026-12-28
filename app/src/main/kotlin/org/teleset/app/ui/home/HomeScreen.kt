// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.app.ui.home

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role as SemanticsRole
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.layout.Box
import org.teleset.app.net.TailnetLink
import org.teleset.app.net.TailnetState
import android.content.ComponentName
import android.content.Intent
import android.provider.Settings
import androidx.lifecycle.compose.LifecycleResumeEffect
import org.teleset.app.controlled.Receiver
import org.teleset.app.controlled.TouchService
import org.teleset.app.controlled.ReceiverState
import org.teleset.app.keys.TrustedPeer
import org.teleset.app.graph
import org.teleset.app.ui.components.BrassLever
import org.teleset.app.ui.components.DoubleRule
import org.teleset.app.ui.components.StationRow
import org.teleset.app.ui.components.Telegram
import org.teleset.app.ui.components.TelegraphButton
import org.teleset.app.ui.theme.LocalTelegraph
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.launch

enum class Role { CONTROLLER, CONTROLLED }

@Composable
fun HomeScreen(
    role: Role,
    onRoleChange: (Role) -> Unit,
    peers: List<TrustedPeer>,
    coreVersion: String,
    onPair: () -> Unit,
    onOperate: (TrustedPeer) -> Unit,
    onRemove: (TrustedPeer) -> Unit,
) {
    val t = LocalTelegraph.current
    var confirmRemove by remember { mutableStateOf<TrustedPeer?>(null) }
    val context = LocalContext.current
    val receiverState by Receiver.state.collectAsStateWithLifecycle()
    val line by context.graph.tailnet.state.collectAsStateWithLifecycle()
    val signedIn = line is TailnetState.Running
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
        onResult = { granted ->
            if (granted) Receiver.start(context)
        },
    )

    fun toggleReceiver() {
        if (receiverState is ReceiverState.Stopped) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                Receiver.start(context)
            }
        } else {
            Receiver.stop(context)
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(t.paper)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Masthead()

        BrassLever(
            rightSelected = role == Role.CONTROLLED,
            leftLabel = "CONTROLLER",
            rightLabel = "CONTROLLED",
            onChange = { right -> onRoleChange(if (right) Role.CONTROLLED else Role.CONTROLLER) },
            modifier = Modifier.fillMaxWidth(),
        )

        when (role) {
            Role.CONTROLLER -> {
                Telegram("Station register") {
                    if (peers.isEmpty()) {
                        Body("NO RECEIVERS ON YOUR WIRE YET. PAIR ONE TO BEGIN. STOP")
                    } else {
                        for (p in peers) {
                            StationRow(p.name, "PAIRED ${date(p.pairedAtMs)} · TAP TO OPERATE", onClick = { onOperate(p) }, trailing = {
                                TextAction("REMOVE") { confirmRemove = p }
                            })
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    TelegraphButton("Pair a new receiver", onClick = onPair, Modifier.align(Alignment.CenterHorizontally), primary = true)
                }
                Telegram("Line from anywhere") {
                    AnywhereLine(role, peers, onOperate)
                }
            }

            Role.CONTROLLED -> {
                Telegram("Receiving station") {
                    when (val s = receiverState) {
                        ReceiverState.Stopped -> if (!signedIn) {
                            Body("SIGN IN BELOW (“LINE FROM ANYWHERE”) BEFORE STARTING THE RECEIVER. ONLY PHONES ON YOUR ACCOUNT CAN CONNECT. STOP")
                        } else {
                            Body("RECEIVER UNIT IS STANDING BY. START IT TO LET A TRUSTED OPERATOR CONNECT. STOP")
                            Spacer(Modifier.height(14.dp))
                            TelegraphButton("Start receiver", onClick = ::toggleReceiver, Modifier.align(Alignment.CenterHorizontally), primary = true)
                        }
                        is ReceiverState.Listening -> {
                            Body("LISTENING ON PORT ${s.port}. READY TO BE OPERATED BY A TRUSTED CONTROLLER. STOP")
                            Spacer(Modifier.height(14.dp))
                            TelegraphButton("Stop receiver", onClick = ::toggleReceiver, Modifier.align(Alignment.CenterHorizontally), primary = false)
                        }
                        is ReceiverState.Connected -> {
                            Body("BEING OPERATED BY ${s.peerName.uppercase()}. LIVE LINE ACTIVE. STOP")
                            Spacer(Modifier.height(14.dp))
                            TelegraphButton("Disconnect & stop", onClick = ::toggleReceiver, Modifier.align(Alignment.CenterHorizontally), primary = false)
                        }
                    }
                }
                Telegram("Line from anywhere") {
                    AnywhereLine(role, peers, onOperate)
                }
                Telegram("Touch control") {
                    TouchControlSetup()
                }
                if (receiverState !is ReceiverState.Stopped) {
                    Telegram("Stay ready") {
                        StayReady()
                    }
                }
                Telegram("Trusted operators") {
                    if (peers.isEmpty()) {
                        Body("NO OPERATORS TRUSTED. STOP")
                    } else {
                        for (p in peers) {
                            StationRow(p.name, "TRUSTED ${date(p.pairedAtMs)}", trailing = {
                                TextAction("REMOVE") { confirmRemove = p }
                            })
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    TelegraphButton("Pair with an operator", onClick = onPair, Modifier.align(Alignment.CenterHorizontally), primary = true)
                }
            }
        }

        Text("WIRE: $coreVersion", style = MaterialTheme.typography.labelSmall, color = t.inkFaded)
    }

    confirmRemove?.let { peer ->
        AlertDialog(
            onDismissRequest = { confirmRemove = null },
            containerColor = t.paper,
            title = { Text("REMOVE ${peer.name.uppercase()}?", style = MaterialTheme.typography.titleMedium, color = t.oxblood) },
            text = {
                Text(
                    if (role == Role.CONTROLLER) "YOU WILL NO LONGER BE ABLE TO OPERATE IT UNTIL YOU PAIR AGAIN."
                    else "IT WILL NO LONGER BE ABLE TO OPERATE THIS PHONE UNTIL YOU PAIR AGAIN.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = t.ink,
                )
            },
            confirmButton = { TelegraphButton("Remove", onClick = { onRemove(peer); confirmRemove = null }, primary = true) },
            dismissButton = { TelegraphButton("Keep", onClick = { confirmRemove = null }) },
        )
    }
}

/**
 * Sign-in to the account's private network and, on a controller, the other phones on that
 * account. Phones signed in with the same account reach each other from any network.
 */
@Composable
private fun ColumnScope.AnywhereLine(role: Role, peers: List<TrustedPeer>, onOperate: (TrustedPeer) -> Unit) {
    val link = LocalContext.current.graph.tailnet
    val state by link.state.collectAsStateWithLifecycle()
    when (val s = state) {
        TailnetState.SignedOut -> {
            Body("SIGN IN WITH THE SAME ACCOUNT ON EACH OF YOUR PHONES TO REACH THEM FROM ANY NETWORK. STOP")
            Spacer(Modifier.height(14.dp))
            TelegraphButton("Sign in", onClick = link::signIn, Modifier.align(Alignment.CenterHorizontally), primary = true)
        }
        TailnetState.Starting -> Body("CONNECTING TO YOUR ACCOUNT… STOP")
        is TailnetState.NeedsSignIn -> {
            Body("FINISH SIGNING IN ON THE PAGE THAT OPENED. STOP")
            Spacer(Modifier.height(14.dp))
            TelegraphButton("Open sign-in page", onClick = link::reopenSignIn, Modifier.align(Alignment.CenterHorizontally), primary = true)
        }
        is TailnetState.Failed -> {
            Body("THE LINE FAILED: ${s.reason.uppercase()}. STOP")
            Spacer(Modifier.height(14.dp))
            TelegraphButton("Try again", onClick = link::signIn, Modifier.align(Alignment.CenterHorizontally), primary = false)
        }
        is TailnetState.Running -> {
            Body("SIGNED IN AS ${s.login.uppercase()}. STOP")
            if (role == Role.CONTROLLER) {
                val devicesFlow = remember(link) { link.devices() }
                val devices by devicesFlow.collectAsStateWithLifecycle(initialValue = emptyList())
                Spacer(Modifier.height(10.dp))
                if (devices.isEmpty()) {
                    Body("NO OTHER PHONES ON THIS ACCOUNT YET. SIGN IN ON THEM TOO. STOP")
                }
                for (d in devices) {
                    val peer = peers.firstOrNull { TailnetLink.hostnameFor(it.name) == d.hostname }
                    val where = when {
                        !d.online -> "OFFLINE"
                        d.direct -> "ONLINE · DIRECT"
                        else -> "ONLINE · RELAYED"
                    }
                    val action = if (peer != null) "TAP TO OPERATE" else "NOT PAIRED · USE “PAIR A NEW RECEIVER”"
                    StationRow(d.label.uppercase(), "$where · $action", onClick = peer?.let { p -> { onOperate(p) } })
                }
            }
            Spacer(Modifier.height(6.dp))
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                TextAction("SIGN OUT") { link.signOut() }
            }
        }
    }
}

/**
 * Touch control (an accessibility service) lets the controller tap and swipe on this phone. It is
 * switched on once, in Android's settings; this opens the right page.
 */
@Composable
private fun ColumnScope.TouchControlSetup() {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(TouchService.isEnabled(context)) }
    LifecycleResumeEffect(Unit) {
        enabled = TouchService.isEnabled(context)
        onPauseOrDispose { }
    }
    if (enabled) {
        Body("TOUCH CONTROL IS ON. YOUR OPERATOR CAN TAP AND SWIPE WHILE YOU SHARE THE SCREEN. STOP")
        return
    }
    Body("TOUCH CONTROL IS OFF: YOUR OPERATOR CAN SEE THIS SCREEN BUT NOT TOUCH IT. TURN IT ON ONCE: TAP BELOW, CHOOSE “TELESET TOUCH CONTROL” AND SWITCH IT ON. STOP")
    Spacer(Modifier.height(14.dp))
    TelegraphButton("Turn on touch control", onClick = {
        val component = ComponentName(context, TouchService::class.java).flattenToString()
        val details = Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
            .putExtra(Intent.EXTRA_COMPONENT_NAME, component)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val opened = runCatching { context.startActivity(details) }.isSuccess
        if (!opened) {
            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }, Modifier.align(Alignment.CenterHorizontally), primary = true)
}

/**
 * "Stay ready": tap "Start now" once, and a paired controller can connect later with nobody at
 * this phone. Android stops screen sharing when the phone locks, so it must stay on and unlocked.
 */
@Composable
private fun ColumnScope.StayReady() {
    val context = LocalContext.current
    val sharing by Receiver.sharing.collectAsStateWithLifecycle()
    if (sharing && context.graph.stayReady) {
        Body("STAYING READY: YOUR PAIRED PHONES CAN CONNECT WITHOUT A TAP HERE. KEEP THIS PHONE PLUGGED IN. ITS SCREEN STAYS ON AND UNLOCKED, SO ANYONE NEAR IT CAN USE IT. A RESTART OR “STOP SHARING” ENDS IT. STOP")
        Spacer(Modifier.height(14.dp))
        TelegraphButton("Stop staying ready", onClick = { Receiver.stayReady(context, false) }, Modifier.align(Alignment.CenterHorizontally))
    } else {
        Body("GOING OUT? TAP BELOW AND ALLOW SCREEN SHARING ONCE. YOU CAN THEN OPERATE THIS PHONE FROM ANYWHERE WITHOUT ANYONE TAPPING “START NOW” HERE. STOP")
        Spacer(Modifier.height(14.dp))
        TelegraphButton("Stay ready", onClick = { Receiver.stayReady(context, true) }, Modifier.align(Alignment.CenterHorizontally), primary = true)
    }
}

@Composable
private fun Body(text: String) {
    Text(text, style = MaterialTheme.typography.bodyLarge, color = LocalTelegraph.current.ink)
}

@Composable
private fun TextAction(label: String, onClick: () -> Unit) {
    Text(
        label,
        style = MaterialTheme.typography.labelSmall,
        color = LocalTelegraph.current.oxblood,
        modifier = Modifier
            .clickable(role = SemanticsRole.Button, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 10.dp),
    )
}

private fun date(ms: Long): String = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(ms)).uppercase()

@Composable
private fun Masthead() {
    val t = LocalTelegraph.current
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        DoubleRule()
        Spacer(Modifier.height(10.dp))
        Text(
            "TELESET CO.",
            style = MaterialTheme.typography.displaySmall,
            color = t.ink,
            textAlign = TextAlign.Center,
        )
        Text(
            "PRIVATE WIRE · ENCIPHERED · EST. 2026",
            style = MaterialTheme.typography.labelSmall,
            color = t.inkFaded,
        )
        Spacer(Modifier.height(10.dp))
        DoubleRule()
    }
}
