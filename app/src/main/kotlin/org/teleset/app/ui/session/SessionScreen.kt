// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.app.ui.session

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Rect
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.teleset.app.controller.ActiveSession
import org.teleset.app.controller.ControllerSession
import org.teleset.app.graph
import org.teleset.app.keys.TrustedPeer
import org.teleset.app.ui.components.Telegram
import org.teleset.app.ui.components.TelegraphButton
import org.teleset.app.ui.theme.LocalTelegraph

/** The mirror: the other phone's screen, full-bleed, operated by touch. */
@Composable
fun SessionScreen(peer: TrustedPeer, onExit: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val session = remember(peer.id) { ControllerSession(context, context.graph, peer) }

    DisposableEffect(session) {
        session.start(scope)
        ActiveSession.current = session
        onDispose {
            ActiveSession.current = null
            session.close()
        }
    }
    ImmersiveWhileShown()
    BackHandler { onExit() }

    val state by session.state.collectAsStateWithLifecycle()
    val size by session.videoSize.collectAsStateWithLifecycle()

    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        when (val s = state) {
            ControllerSession.State.Connecting -> Notice("Ringing", "CALLING ${peer.name.uppercase()}…", onExit)
            is ControllerSession.State.Closed -> Notice("Line closed", s.reason, onExit)
            is ControllerSession.State.Live, is ControllerSession.State.Reconnecting -> {
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        val (w, h) = size ?: (9 to 19)
                        Mirror(session, Modifier.aspectRatio(w.toFloat() / h.toFloat(), matchHeightConstraintsFirst = h > w))
                        if (s is ControllerSession.State.Reconnecting) {
                            Banner("RECONNECTING TO ${s.deviceName.uppercase()}… THE PICTURE RESUMES BY ITSELF.", Modifier.align(Alignment.TopCenter))
                        }
                        RoadTestCard(session, Modifier.align(Alignment.Center))
                        val notice by session.notice.collectAsStateWithLifecycle()
                        notice?.let { Banner(it, Modifier.align(Alignment.BottomCenter)) }
                    }
                    TelegraphBar(session, onExit)
                }
            }
        }
    }
}

/** The SurfaceView the decoder draws on. It has the video's aspect ratio, so touches map 1:1. */
@SuppressLint("ClickableViewAccessibility")
@Composable
private fun Mirror(session: ControllerSession, modifier: Modifier) {
    val maxFps = remember { session.decoderFrameRateHint() }
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            SurfaceView(ctx).apply {
                keepScreenOn = true
                // Deliver touches as they happen, not batched to the next frame.
                requestUnbufferedDispatch(InputDevice.SOURCE_CLASS_POINTER)
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) {
                        holder.surface.setFrameRate(maxFps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
                        session.decoder.attach(holder.surface)
                    }
                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
                    override fun surfaceDestroyed(holder: SurfaceHolder) = session.decoder.detach()
                })
                setOnTouchListener { view, event ->
                    if (event.actionMasked == MotionEvent.ACTION_DOWN) view.requestUnbufferedDispatch(event)
                    session.touch.onTouch(event, view.width, view.height)
                }
                addOnLayoutChangeListener { v, left, top, right, bottom, _, _, _, _ ->
                    // Keep the controller's own edge-swipe Back from stealing swipes near the
                    // edges (Android caps this at 200 dp per edge; the bar's Back always works).
                    val edge = (24 * resources.displayMetrics.density).toInt()
                    val height = bottom - top
                    v.systemGestureExclusionRects = listOf(Rect(0, 0, edge, height), Rect(right - left - edge, 0, right - left, height))
                }
            }
        },
    )
}

/** The thin control strip under the mirror: keys, line quality, hang up. Folds away. */
@Composable
private fun TelegraphBar(session: ControllerSession, onExit: () -> Unit) {
    val t = LocalTelegraph.current
    var expanded by remember { mutableStateOf(true) }
    val stats by session.stats.collectAsStateWithLifecycle()
    val stages by session.stages.collectAsStateWithLifecycle()
    val road by session.road.collectAsStateWithLifecycle()

    Column(Modifier.fillMaxWidth().background(t.bakelite)) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button) { expanded = !expanded }
                .padding(horizontal = 14.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // A still picture shows no new frames, so the latency is unknown until the next one.
            val line = stats?.let {
                val latency = if (it.latencyMs < 0) "—" else "${it.latencyMs} MS"
                "LINE $latency · ${"%.1f".format(it.bitrateMbps)} MBIT"
            } ?: "LINE —"
            Text(line, style = MaterialTheme.typography.labelSmall, color = t.brassHighlight)
            Spacer(Modifier.weight(1f))
            Text(if (expanded) "▾" else "▴", style = MaterialTheme.typography.labelLarge, color = t.brass)
        }
        if (expanded) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BarKey("◁") { session.touch.pressKey(KeyEvent.KEYCODE_BACK) }
                BarKey("○") { session.touch.pressKey(KeyEvent.KEYCODE_HOME) }
                BarKey("▢") { session.touch.pressKey(KeyEvent.KEYCODE_APP_SWITCH) }
                BarKey("−") { session.touch.pressKey(KeyEvent.KEYCODE_VOLUME_DOWN) }
                BarKey("+") { session.touch.pressKey(KeyEvent.KEYCODE_VOLUME_UP) }
                BarKey("⏻") { session.touch.pressKey(KeyEvent.KEYCODE_POWER) }
                BarKey("✕", highlight = true) { onExit() }
            }
            // Where the delay goes: preparing the picture on the other phone, the network
            // (including the sender's queue), and decoding + showing it here.
            val breakdown = stages?.let {
                "PICTURE ${it.encodeMs.toInt()} · NETWORK ${it.transitMs.toInt()} · SCREEN ${it.displayMs.toInt()} MS"
            } ?: "PICTURE — · NETWORK — · SCREEN —"
            val line = stats?.let { " · RTT ${it.rttMs} · QUEUE ${it.queueMs}" } ?: ""
            Text(
                breakdown + line,
                style = MaterialTheme.typography.labelSmall,
                color = t.brass,
                modifier = Modifier.padding(horizontal = 14.dp),
            )
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Tap to cycle the road: AUTO -> WI-FI -> PRIVATE NET; the session reconnects on it.
                Text(
                    "ROAD: ${road.label}",
                    style = MaterialTheme.typography.labelSmall,
                    color = t.brassHighlight,
                    modifier = Modifier
                        .clickable(role = Role.Button) {
                            val roads = ControllerSession.Road.entries
                            session.switchRoad(roads[(road.ordinal + 1) % roads.size])
                        }
                        .padding(vertical = 6.dp),
                )
                Spacer(Modifier.weight(1f))
                Text(
                    "TEST ROADS",
                    style = MaterialTheme.typography.labelSmall,
                    color = t.brassHighlight,
                    modifier = Modifier.clickable(role = Role.Button) { session.testRoads() }.padding(vertical = 6.dp),
                )
            }
        }
    }
}

/** A strip of text over the mirror. */
@Composable
private fun Banner(text: String, modifier: Modifier = Modifier) {
    val t = LocalTelegraph.current
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = t.paper,
        modifier = modifier.fillMaxWidth().background(t.oxblood).padding(horizontal = 14.dp, vertical = 10.dp),
    )
}

/** Progress and results of "Test roads", over the mirror. */
@Composable
private fun RoadTestCard(session: ControllerSession, modifier: Modifier = Modifier) {
    val test by session.roadTest.collectAsStateWithLifecycle()
    when (val r = test) {
        ControllerSession.RoadTest.Idle -> Unit
        is ControllerSession.RoadTest.Running -> Banner(
            "TESTING ${r.road.label}: ${r.secondsLeft} S LEFT. KEEP SOMETHING MOVING ON THE OTHER PHONE (PLAY A VIDEO).",
            modifier,
        )
        is ControllerSession.RoadTest.Done -> Column(modifier.padding(16.dp)) {
            Telegram("Road test") {
                for (res in r.results) {
                    val text = if (!res.connected) {
                        "${res.road.label}: NO CONNECTION."
                    } else if (res.frames == 0) {
                        "${res.road.label}: NO FRAMES (NOTHING MOVED ON THE OTHER PHONE)."
                    } else {
                        "${res.road.label}: ${res.totalMs} MS TYPICAL, ${res.worstTotalMs} MS WORST 5%. " +
                            "PICTURE ${res.pictureMs} · NETWORK ${res.networkMs} · SCREEN ${res.screenMs} MS. " +
                            "RTT ${res.rttMs} · QUEUE ${res.queueMs} MS · ${res.lostFrames} FRAMES LOST."
                    }
                    Text(text, style = MaterialTheme.typography.bodyMedium, color = LocalTelegraph.current.ink)
                    Spacer(Modifier.height(8.dp))
                }
                TelegraphButton("Close", onClick = session::dismissRoadTest, Modifier.align(Alignment.CenterHorizontally))
            }
        }
    }
}

@Composable
private fun BarKey(label: String, highlight: Boolean = false, onClick: () -> Unit) {
    val t = LocalTelegraph.current
    Box(
        Modifier
            .clickable(role = Role.Button, onClick = onClick)
            .width(44.dp)
            .height(40.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = MaterialTheme.typography.headlineSmall, color = if (highlight) t.oxblood else t.brass)
    }
}

@Composable
private fun Notice(title: String, text: String, onExit: () -> Unit) {
    val t = LocalTelegraph.current
    Column(
        Modifier.fillMaxSize().background(t.paper).padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Telegram(title) {
            Text(text, style = MaterialTheme.typography.bodyLarge, color = t.ink)
        }
        Spacer(Modifier.height(20.dp))
        TelegraphButton("Back to the register", onClick = onExit)
    }
}

/** Hides the controller's status and navigation bars while the mirror is on screen. */
@Composable
private fun ImmersiveWhileShown() {
    val view = LocalView.current
    DisposableEffect(view) {
        val window = (view.context as Activity).window
        val controller = WindowCompat.getInsetsController(window, view)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
        onDispose { controller.show(WindowInsetsCompat.Type.systemBars()) }
    }
}
