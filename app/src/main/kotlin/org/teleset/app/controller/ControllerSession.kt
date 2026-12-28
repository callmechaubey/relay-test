// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.app.controller

import android.content.Context
import android.hardware.display.DisplayManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import org.teleset.app.AppGraph
import org.teleset.core.CoreException
import org.teleset.core.NativeCore
import org.teleset.core.SessionCallbacks
import org.teleset.app.keys.KeyVault
import org.teleset.app.keys.TrustedPeer
import org.teleset.app.net.LocalAddresses
import org.teleset.app.net.ServiceTypes
import org.teleset.protocol.ControlMessage
import org.teleset.protocol.ProtocolException
import org.teleset.protocol.SessionBody
import org.teleset.protocol.SessionConfig
import org.teleset.protocol.VideoCodec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** The controller's live link to one controlled phone. */
class ControllerSession(
    private val context: Context,
    private val graph: AppGraph,
    val peer: TrustedPeer,
) {
    sealed interface State {
        data object Connecting : State
        data class Live(val deviceName: String) : State
        /** The line went dead; the last picture stays up while the session re-dials by itself. */
        data class Reconnecting(val deviceName: String) : State
        data class Closed(val reason: String) : State
    }

    /** Which road a session takes to the controlled phone. */
    enum class Road(val label: String) { AUTO("AUTO"), WIFI("WI-FI"), PRIVATE("PRIVATE NET") }

    /** One road's numbers from the road test (medians over the test window, in ms). */
    data class RoadResult(
        val road: Road,
        val connected: Boolean,
        val frames: Int = 0,
        val totalMs: Int = 0,
        val worstTotalMs: Int = 0,
        val pictureMs: Int = 0,
        val networkMs: Int = 0,
        val screenMs: Int = 0,
        val rttMs: Int = 0,
        val queueMs: Int = 0,
        val lostFrames: Long = 0,
    )

    sealed interface RoadTest {
        data object Idle : RoadTest
        data class Running(val road: Road, val secondsLeft: Int) : RoadTest
        data class Done(val results: List<RoadResult>) : RoadTest
    }

    data class Stats(
        /** Capture to display, smoothed. -1 while the picture is still: no new frame has been shown lately. */
        val latencyMs: Int,
        val rttMs: Int,
        val bitrateMbps: Float,
        val lossPercent: Float,
        val framesRecovered: Long,
        val framesLost: Long,
        val framesLate: Long,
        val nacksSent: Long,
        val retransmits: Long,
        /** Round trip above its recent minimum: time spent waiting in queues on the way. */
        val queueMs: Int,
    )

    private val _state = MutableStateFlow<State>(State.Connecting)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _stats = MutableStateFlow<Stats?>(null)
    val stats: StateFlow<Stats?> = _stats.asStateFlow()

    private val _videoSize = MutableStateFlow<Pair<Int, Int>?>(null)
    val videoSize: StateFlow<Pair<Int, Int>?> = _videoSize.asStateFlow()

    private val _road = MutableStateFlow(Road.AUTO)
    val road: StateFlow<Road> = _road.asStateFlow()

    /** Where the delay goes, averaged over the last two seconds of frames. */
    private val _stages = MutableStateFlow<StageStats.Window?>(null)
    val stages: StateFlow<StageStats.Window?> = _stages.asStateFlow()

    /** A message from the controlled phone to show over the mirror (e.g. touch control is off). */
    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice.asStateFlow()

    private val _roadTest = MutableStateFlow<RoadTest>(RoadTest.Idle)
    val roadTest: StateFlow<RoadTest> = _roadTest.asStateFlow()

    private var scope: CoroutineScope? = null
    private var reconnectJob: Job? = null
    private var testJob: Job? = null
    @Volatile private var lastName: String = peer.name

    /** Which road the last live session took, so a reconnect tries that one first. */
    @Volatile private var lastRoadWasTailnet = false
    @Volatile private var sample: RoadSample? = null

    /** Set while this side closes a session on purpose (road switch, reconnect), so it isn't reported. */
    private val dropping = AtomicBoolean(false)

    /** Native session handle. Every use goes through [withHandle], so release can't race a call. */
    private val handleLock = Any()
    private var handle = 0L
    private var closed = false

    /** Loopback port leading to the peer over the account's private network, or 0. */
    private var tailnetPort = 0

    @Volatile private var smoothedLatencyUs = 0.0
    @Volatile private var lastRenderedNs = 0L
    private var wifiLock: WifiManager.WifiLock? = null
    private val stageStats = StageStats()

    val decoder = VideoDecoder(object : VideoDecoder.Listener {
        override fun onFrameRendered(timing: FrameTiming, renderedUs: Long) {
            // Capture and rendering are both on this phone's clock: the core converts the times.
            val latency = (renderedUs - timing.captureUs).toDouble()
            if (latency in 0.0..2_000_000.0) {
                smoothedLatencyUs = if (smoothedLatencyUs == 0.0) latency else smoothedLatencyUs * 0.9 + latency * 0.1
            }
            lastRenderedNs = System.nanoTime()
            // Per frame, for the latency test: when it was captured, encoded, sent, received and shown.
            Log.i(
                TAG,
                "frame cap_us=${timing.captureUs} rendered_us=$renderedUs " +
                    "enc_us=${timing.encodedUs} enq_us=${timing.enqueuedUs} done_us=${timing.completeUs}",
            )
            stageStats.record(timing, renderedUs)?.let {
                Log.i(TAG, it.line)
                _stages.value = it
            }
            sample?.add(timing, renderedUs)
        }

        override fun onNeedKeyFrame() {
            withHandle { NativeCore.nativeSessionRequestKeyFrame(it) }
        }
    })

    val touch = TouchForwarder { body, reliable ->
        withHandle { NativeCore.nativeSessionSendInput(it, body, reliable) }
    }

    fun start(scope: CoroutineScope) {
        this.scope = scope
        scope.launch(Dispatchers.IO) { openLine(firstAttempt = true) }
        scope.launch(Dispatchers.Default) { pollStats() }
    }

    /** Hangs up and frees everything. Safe to call more than once. */
    fun close() {
        reconnectJob?.cancel()
        testJob?.cancel()
        synchronized(handleLock) {
            closed = true
            val h = handle
            handle = 0L
            if (h != 0L) {
                runCatching { NativeCore.nativeSessionClose(h) }
                NativeCore.nativeSessionRelease(h)
            }
            if (tailnetPort != 0) {
                graph.tailnet.closePath(tailnetPort)
                tailnetPort = 0
            }
        }
        releaseWifiLock()
        decoder.close()
    }

    /** Routes the controller's own volume keys to the other phone. */
    fun onHardwareKey(event: KeyEvent): Boolean {
        if (_state.value !is State.Live) return false
        return when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) {
                    touch.key(event.action, event.keyCode, event.repeatCount)
                }
                true
            }
            else -> false
        }
    }

    private inline fun withHandle(block: (Long) -> Unit) {
        synchronized(handleLock) {
            val h = handle
            if (h != 0L) runCatching { block(h) }
        }
    }

    private fun userClosed(): Boolean = synchronized(handleLock) { closed }

    /**
     * Opens one session on the current road and returns true once it is live. The first attempt
     * reports failure on screen; later attempts (reconnecting) just return false.
     */
    private suspend fun openLine(firstAttempt: Boolean): Boolean {
        val privateKey = try {
            graph.vault.identity(KeyVault.Slot.CONTROLLER_IDENTITY)
        } catch (e: KeyVault.LockedException) {
            _state.value = State.Closed("UNLOCK THIS PHONE TO CONNECT.")
            return false
        }
        try {
            val road = _road.value
            val hello = SessionBody.encode(
                ControlMessage.StartSession(
                    SessionConfig(
                        maxSize = graph.maxVideoSize,
                        maxFps = displayMaxFps(),
                        bitrate = START_BITRATE,
                        videoCodec = VideoCodec.H264,
                        audio = false,
                        screenOff = graph.screenOffDuringSession,
                    ),
                ),
            )
            // One road at a time. Dialling both at once made the controlled phone open a session
            // per road, the second replacing the first, so the controller kept a dead one.
            // Auto: home Wi-Fi first (answers within milliseconds when it works), then the
            // account's private network.
            var h = 0L
            var lastError: CoreException? = null
            // Reconnecting: the road that worked last goes first, home Wi-Fi gets a short try, and
            // the slow local search is skipped (a phone that just left the Wi-Fi isn't on it).
            val tryLan = road != Road.PRIVATE && (road == Road.WIFI || onWifi())
            val tailnetFirst = road == Road.AUTO && !firstAttempt && lastRoadWasTailnet
            if (tryLan && !tailnetFirst) {
                val lan = if (firstAttempt) (peer.addresses + discoverLan()).distinct() else peer.addresses
                if (lan.isNotEmpty()) {
                    val timeout = when {
                        road == Road.WIFI -> CONNECT_TIMEOUT_MS
                        firstAttempt -> LAN_FIRST_TIMEOUT_MS
                        else -> LAN_RECONNECT_TIMEOUT_MS
                    }
                    try {
                        h = dial(lan, privateKey, hello, timeout)
                        if (h != 0L) lastRoadWasTailnet = false
                    } catch (e: CoreException) {
                        lastError = e
                    }
                }
            }
            if (h == 0L && road != Road.WIFI) {
                val viaTailnet = graph.tailnet.openPath(peer.name)
                val keepPath = synchronized(handleLock) {
                    if (!closed && viaTailnet != null) tailnetPort = viaTailnet
                    !closed
                }
                if (!keepPath) {
                    viaTailnet?.let { graph.tailnet.closePath(it) }
                    return false
                }
                if (viaTailnet != null) {
                    try {
                        h = dial(listOf("127.0.0.1:$viaTailnet"), privateKey, hello, CONNECT_TIMEOUT_MS)
                        if (h != 0L) lastRoadWasTailnet = true
                    } catch (e: CoreException) {
                        lastError = e
                        dropTailnetPath()
                    }
                }
            }
            // Tailnet first didn't answer: give home Wi-Fi its short try after all.
            if (h == 0L && tryLan && tailnetFirst && peer.addresses.isNotEmpty()) {
                try {
                    h = dial(peer.addresses, privateKey, hello, LAN_RECONNECT_TIMEOUT_MS)
                    if (h != 0L) lastRoadWasTailnet = false
                } catch (e: CoreException) {
                    lastError = e
                }
            }
            if (h == 0L) {
                if (firstAttempt) {
                    _state.value = State.Closed(
                        if (lastError == null) {
                            "NO ROAD TO ${peer.name.uppercase()} ON ${road.label}. IS IT SIGNED IN AND RECEIVING?"
                        } else if (lastError.code == CoreException.Code.TIMEOUT) {
                            "NO ANSWER FROM ${peer.name.uppercase()}. IS IT ON AND READY TO BE CONTROLLED?"
                        } else {
                            "COULD NOT OPEN THE LINE."
                        },
                    )
                }
                return false
            }
            val stillWanted = synchronized(handleLock) {
                if (!closed) handle = h
                !closed
            }
            if (!stillWanted) {
                // The screen was left while the call was ringing: hang up at once.
                runCatching { NativeCore.nativeSessionClose(h) }
                NativeCore.nativeSessionRelease(h)
                return false
            }
            val name = runCatching {
                (SessionBody.decode(NativeCore.nativeSessionReply(h)) as? ControlMessage.HelloAck)?.deviceName
            }.getOrNull()
            lastName = name ?: peer.name
            acquireWifiLock()
            _state.update { if (it is State.Closed) it else State.Live(lastName) }
            Log.i(TAG, "line open on road ${road.label}")
            return true
        } catch (e: CoreException) {
            dropTailnetPath()
            if (firstAttempt) _state.value = State.Closed("COULD NOT OPEN THE LINE.")
            return false
        } finally {
            privateKey.fill(0)
        }
    }

    private fun dial(candidates: List<String>, privateKey: ByteArray, hello: ByteArray, timeoutMs: Int): Long =
        NativeCore.nativeConnect(
            candidates.toTypedArray(), privateKey, peer.publicKey, hello, callbacks,
            START_BITRATE, MIN_BITRATE, MAX_BITRATE, timeoutMs,
        )

    /** Whether this phone is on Wi-Fi now (otherwise home addresses can't answer). */
    private fun onWifi(): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        return cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }

    private fun dropTailnetPath() {
        val port = synchronized(handleLock) { tailnetPort.also { tailnetPort = 0 } }
        if (port != 0) graph.tailnet.closePath(port)
    }

    /** Closes the current session on purpose (it is dead, or the road changes); the screen stays. */
    private fun dropLine() {
        dropping.set(true)
        try {
            synchronized(handleLock) {
                val h = handle
                handle = 0L
                if (h != 0L) {
                    runCatching { NativeCore.nativeSessionClose(h) }
                    NativeCore.nativeSessionRelease(h)
                }
            }
        } finally {
            dropping.set(false)
        }
        dropTailnetPath()
    }

    /**
     * Keeps the last picture up and re-dials about once a second, on every road the current
     * setting allows, until the line is live again or the screen is left.
     */
    private fun startReconnect() {
        if (userClosed() || _state.value is State.Closed) return
        _state.value = State.Reconnecting(lastName)
        val sc = scope ?: return
        if (reconnectJob?.isActive == true) return
        reconnectJob = sc.launch(Dispatchers.IO) {
            Log.i(TAG, "reconnecting on road ${_road.value.label}")
            dropLine()
            while (isActive && !userClosed() && _state.value is State.Reconnecting) {
                if (openLine(firstAttempt = false)) return@launch
                delay(RECONNECT_GAP_MS)
            }
        }
    }

    /** Switches the road and reconnects on it. */
    fun switchRoad(road: Road) {
        if (_road.value == road) return
        _road.value = road
        startReconnect()
    }

    /**
     * Runs the session for [TEST_SECONDS] on the Wi-Fi road, then on the private road, and
     * reports where the delay goes on each. Something must move on the controlled phone's screen
     * (a video playing), or there are no frames to measure.
     */
    fun testRoads() {
        val sc = scope ?: return
        if (_roadTest.value is RoadTest.Running) return
        testJob = sc.launch(Dispatchers.Default) {
            val results = mutableListOf<RoadResult>()
            for (road in listOf(Road.WIFI, Road.PRIVATE)) {
                _roadTest.value = RoadTest.Running(road, TEST_SECONDS)
                if (_road.value != road) switchRoad(road) else startReconnect()
                val live = withTimeoutOrNull(ROAD_CONNECT_TIMEOUT_MS) { state.first { it is State.Live } } != null
                if (!live) {
                    results += RoadResult(road, connected = false)
                    continue
                }
                delay(WARMUP_MS)
                val lostBefore = _stats.value?.framesLost ?: 0L
                val s = RoadSample().also { sample = it }
                for (left in TEST_SECONDS downTo 1) {
                    _roadTest.value = RoadTest.Running(road, left)
                    delay(1_000)
                    s.addStats(_stats.value)
                }
                sample = null
                results += s.result(road, (_stats.value?.framesLost ?: 0L) - lostBefore)
            }
            switchRoad(Road.AUTO)
            _roadTest.value = RoadTest.Done(results)
            results.forEach { Log.i(TAG, "road test: $it") }
        }
    }

    fun dismissRoadTest() {
        _roadTest.value = RoadTest.Idle
    }

    /** Frame and line numbers collected for one road during the road test. */
    private class RoadSample {
        private val total = ArrayList<Float>()
        private val picture = ArrayList<Float>()
        private val network = ArrayList<Float>()
        private val screen = ArrayList<Float>()
        private var rttSum = 0L
        private var queueSum = 0L
        private var polls = 0

        @Synchronized
        fun add(t: FrameTiming, renderedUs: Long) {
            val totalMs = (renderedUs - t.captureUs) / 1000f
            if (totalMs !in 0f..5_000f) return
            total += totalMs
            picture += (t.encodedUs - t.captureUs) / 1000f
            network += (t.completeUs - t.enqueuedUs) / 1000f
            screen += (renderedUs - t.completeUs) / 1000f
        }

        @Synchronized
        fun addStats(stats: Stats?) {
            stats ?: return
            rttSum += stats.rttMs
            queueSum += stats.queueMs
            polls++
        }

        @Synchronized
        fun result(road: Road, lost: Long) = RoadResult(
            road = road,
            connected = true,
            frames = total.size,
            totalMs = pct(total, 50),
            worstTotalMs = pct(total, 95),
            pictureMs = pct(picture, 50),
            networkMs = pct(network, 50),
            screenMs = pct(screen, 50),
            rttMs = if (polls == 0) 0 else (rttSum / polls).toInt(),
            queueMs = if (polls == 0) 0 else (queueSum / polls).toInt(),
            lostFrames = lost,
        )

        private fun pct(values: List<Float>, p: Int): Int {
            if (values.isEmpty()) return 0
            val sorted = values.sorted()
            return sorted[((sorted.size - 1) * p / 100)].toInt()
        }
    }

    /** Controlled phones currently advertising on the local network. */
    private suspend fun discoverLan(): List<String> =
        withTimeoutOrNull(LAN_DISCOVERY_MS) {
            graph.nsd.browse(ServiceTypes.SESSION).first { it.isNotEmpty() }
        }.orEmpty().map { LocalAddresses.format(it.host, it.port) }

    private val callbacks = object : SessionCallbacks {
        override fun onVideoFrame(
            keyFrame: Boolean,
            captureUs: Long,
            encodedUs: Long,
            enqueuedUs: Long,
            completeUs: Long,
            data: ByteBuffer,
        ) {
            decoder.submit(keyFrame, FrameTiming(captureUs, encodedUs, enqueuedUs, completeUs), data)
        }

        override fun onMessage(body: ByteArray) {
            val msg = try {
                SessionBody.decode(body)
            } catch (e: ProtocolException) {
                Log.w(TAG, "bad message from controlled phone: ${e.message}")
                return
            }
            when (msg) {
                is ControlMessage.VideoConfig -> {
                    touch.videoWidth = msg.width
                    touch.videoHeight = msg.height
                    _videoSize.value = msg.width to msg.height
                    decoder.setVideoSize(msg.width, msg.height)
                }
                is ControlMessage.SessionStopped -> _state.value = State.Closed(msg.reason.uppercase())
                is ControlMessage.Error -> _state.value = State.Closed("THE OTHER SET REPORTED A FAULT: ${msg.message.uppercase()}")
                is ControlMessage.Notice -> _notice.value = msg.text.uppercase()
                else -> Unit
            }
        }

        override fun onClosed(reason: Int) {
            if (dropping.get()) return // closed on purpose: a road switch or a reconnect
            // The line went dead (nothing heard for a few seconds): re-dial instead of giving up.
            if (reason == 2 && !userClosed() && (_state.value is State.Live || _state.value is State.Reconnecting)) {
                startReconnect()
                return
            }
            releaseWifiLock()
            _state.update {
                if (it is State.Closed) it else State.Closed(
                    when (reason) {
                        0 -> "LINE CLOSED."
                        1 -> "THE OTHER SET HUNG UP."
                        2 -> "THE LINE WENT DEAD."
                        else -> "ANOTHER OPERATOR TOOK THE LINE."
                    },
                )
            }
        }
    }

    private suspend fun pollStats() {
        var polls = 0
        while (kotlinx.coroutines.currentCoroutineContext().isActive && _state.value !is State.Closed) {
            var raw: LongArray? = null
            withHandle { raw = NativeCore.nativeSessionStats(it) }
            raw?.let { s ->
                _stats.value = Stats(
                    latencyMs = if (System.nanoTime() - lastRenderedNs < LIVE_WINDOW_NS) (smoothedLatencyUs / 1000).toInt() else -1,
                    rttMs = (s[0] / 1000).toInt(),
                    bitrateMbps = s[2] / 1_000_000f,
                    lossPercent = s[3] / 10_000f,
                    framesRecovered = s[6],
                    framesLost = s[7],
                    framesLate = s[8],
                    nacksSent = s[9],
                    retransmits = s[10],
                    queueMs = (s[4] / 1000).toInt(),
                )
                // Once a second: where the delay sits (queueing, loss, repair, round trip).
                if (polls++ % 2 == 0) {
                    Log.i(
                        TAG,
                        "stats line=${(smoothedLatencyUs / 1000).toInt()}ms rtt=${s[0] / 1000}ms offset=${s[1]}us " +
                            "queue=${s[4] / 1000}ms loss=${s[3] / 10_000f}% bitrate=${s[2] / 1_000_000f}Mbps " +
                            "delivered=${s[5]} recovered=${s[6]} lost=${s[7]} late=${s[8]} " +
                            "nacks=${s[9]} retransmits=${s[10]}",
                    )
                }
            }
            delay(500)
        }
    }

    /** Frame rate to request for the mirror surface, so the screen runs at its fastest. */
    fun decoderFrameRateHint(): Float = displayMaxFps().toFloat()

    /** Highest refresh rate this phone's screen supports, capped at 120 Hz. */
    private fun displayMaxFps(): Int {
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val max = display?.supportedModes?.maxOfOrNull { it.refreshRate } ?: 60f
        return max.toInt().coerceIn(60, 120)
    }

    private fun acquireWifiLock() {
        if (wifiLock != null) return
        // Keeps Wi-Fi out of power-save while live: power-save adds tens of ms of jitter.
        wifiLock = context.getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "teleset:session")
            .apply { setReferenceCounted(false); acquire() }
    }

    private fun releaseWifiLock() {
        wifiLock?.let { runCatching { it.release() } }
        wifiLock = null
    }

    companion object {
        private const val TAG = "teleset-controller"
        private const val START_BITRATE = 12_000_000
        private const val MIN_BITRATE = 2_000_000
        private const val MAX_BITRATE = 40_000_000
        private const val CONNECT_TIMEOUT_MS = 4_000
        /** Auto: how long home Wi-Fi gets before the private network is tried. */
        private const val LAN_FIRST_TIMEOUT_MS = 1_500
        /** Reconnecting: home Wi-Fi answers within milliseconds when the phone is still on it. */
        private const val LAN_RECONNECT_TIMEOUT_MS = 800
        private const val LAN_DISCOVERY_MS = 600L
        private const val LIVE_WINDOW_NS = 1_500_000_000L
        private const val RECONNECT_GAP_MS = 500L
        private const val TEST_SECONDS = 50
        private const val WARMUP_MS = 5_000L
        private const val ROAD_CONNECT_TIMEOUT_MS = 20_000L
    }
}
