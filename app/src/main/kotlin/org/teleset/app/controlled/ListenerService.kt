// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.app.controlled

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.teleset.app.AppGraph
import org.teleset.app.MainActivity
import org.teleset.app.R
import org.teleset.core.CoreException
import org.teleset.core.ListenerDelegate
import org.teleset.core.NativeCore
import org.teleset.app.graph
import org.teleset.app.keys.KeyVault
import org.teleset.app.net.ServiceTypes
import org.teleset.protocol.ControlMessage
import org.teleset.protocol.ProtocolException
import org.teleset.protocol.SessionBody
import org.teleset.protocol.SessionConfig
import org.teleset.protocol.VideoCodec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import java.util.concurrent.Executors

sealed interface ReceiverState {
    data object Stopped : ReceiverState
    data class Listening(val port: Int) : ReceiverState
    data class Connected(val peerName: String, val port: Int) : ReceiverState
}

object Receiver {
    private val _state = MutableStateFlow<ReceiverState>(ReceiverState.Stopped)
    val state: StateFlow<ReceiverState> = _state.asStateFlow()

    internal fun updateState(newState: ReceiverState) {
        _state.value = newState
    }

    /** True while screen sharing is running (during a session, or waiting in "Stay ready"). */
    private val _sharing = MutableStateFlow(false)
    val sharing: StateFlow<Boolean> = _sharing.asStateFlow()

    internal fun updateSharing(on: Boolean) {
        _sharing.value = on
    }

    /**
     * "Stay ready": share the screen now (one "Start now" tap) and keep sharing ready with no
     * time limit, so a paired controller can connect while nobody is at this phone.
     */
    fun stayReady(context: Context, on: Boolean) {
        val intent = Intent(context, ListenerService::class.java).apply {
            action = if (on) ListenerService.ACTION_STAY_READY else ListenerService.ACTION_STAY_READY_OFF
        }
        context.startService(intent)
    }

    fun start(context: Context) {
        val intent = Intent(context, ListenerService::class.java).apply {
            action = ListenerService.ACTION_START
        }
        ContextCompat.startForegroundService(context, intent)
    }

    fun stop(context: Context) {
        val intent = Intent(context, ListenerService::class.java).apply {
            action = ListenerService.ACTION_STOP
        }
        context.startService(intent)
    }
}

/**
 * Foreground service that listens for incoming control sessions from paired controllers.
 */
class ListenerService : Service() {

    private var listenerHandle = 0L
    private var advertisement: AutoCloseable? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val executor = Executors.newSingleThreadExecutor()

    @Volatile private var currentPort = 0
    @Volatile private var currentPeerName: String? = null
    @Volatile private var activeSessionHandle = 0L
    /**
     * Screen sharing (assisted mode). Kept for [SHARE_GRACE_MS] after a session ends, so a
     * controller that reconnects gets the picture back without another "Start now".
     */
    @Volatile private var capture: AssistedCapture? = null
    private var graceJob: Job? = null
    private var screenWakeLock: PowerManager.WakeLock? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var touchNoticeSent = false

    /** Runs the helper check without blocking the session. */
    private val bootstrapScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val delegate = object : ListenerDelegate {
        override fun isTrusted(publicKey: ByteArray): Boolean {
            return graph.controllers.isTrusted(publicKey)
        }

        override fun onSession(publicKey: ByteArray, hello: ByteArray): ByteArray? {
            val msg = try {
                SessionBody.decode(hello)
            } catch (e: ProtocolException) {
                Log.w(TAG, "invalid hello payload: ${e.message}")
                return null
            }
            if (msg !is ControlMessage.StartSession) {
                Log.w(TAG, "expected StartSession, got $msg")
                return null
            }

            val peer = graph.controllers.peers.value.firstOrNull { it.publicKey.contentEquals(publicKey) }
            val peerName = peer?.name ?: "Paired Controller"
            currentPeerName = peerName

            // Acquire Wi-Fi low latency lock
            wifiLock?.let {
                if (!it.isHeld) runCatching { it.acquire() }
            }

            updateNotification("Being controlled by $peerName")
            Receiver.updateState(ReceiverState.Connected(peerName, currentPort))

            val ack = ControlMessage.HelloAck(1, Build.VERSION.SDK_INT, graph.deviceName)
            val replyPayload = SessionBody.encode(ack)

            val listener = listenerHandle
            if (listener != 0L) {
                executor.execute {
                    val sessionHandle = NativeCore.nativeListenerSession(listener)
                    if (sessionHandle != 0L) {
                        activeSessionHandle = sessionHandle
                        startSharing(sessionHandle, msg)
                    }
                }
            }

            return replyPayload
        }

        override fun onInput(body: ByteArray) {
            val msg = try {
                SessionBody.decode(body)
            } catch (e: ProtocolException) {
                return
            }
            val touchControl = TouchService.instance
            if (touchControl == null) {
                noteTouchControlOff()
                return
            }
            when (msg) {
                is ControlMessage.Touch -> {
                    val c = capture
                    val (w, h) = if (c != null && c.screenWidth > 0) c.screenWidth to c.screenHeight else realScreenSize()
                    touchControl.touch(msg, w, h)
                }
                is ControlMessage.Key -> touchControl.key(msg)
                else -> Unit
            }
        }

        override fun onMessage(body: ByteArray) {
            Log.d(TAG, "received message from controller, size=${body.size}")
        }

        override fun onKeyframeRequest() {
            capture?.requestKeyFrame()
        }

        override fun onBitrate(bitsPerSecond: Int) {
            capture?.setBitrate(bitsPerSecond)
        }

        override fun onClosed(reason: Int) {
            Log.i(TAG, "session closed, reason=$reason")
            endSession()
            currentPeerName = null

            wifiLock?.let {
                if (it.isHeld) runCatching { it.release() }
            }

            Receiver.updateState(if (currentPort != 0) ReceiverState.Listening(currentPort) else ReceiverState.Stopped)
            updateNotification("Ready to be controlled")
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        val notification = buildNotification("Starting receiver...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        val powerManager = getSystemService(PowerManager::class.java)
        wakeLock = powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "teleset:listener_wake_lock")?.apply {
            setReferenceCounted(false)
            acquire(12 * 60 * 60 * 1000L) // 12 hours max
        }

        val wifiManager = applicationContext.getSystemService(WifiManager::class.java)
        wifiLock = wifiManager?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "teleset:listener_wifi_lock")?.apply {
            setReferenceCounted(false)
        }

        startListener()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STAY_READY -> startStayingReady()
            ACTION_STAY_READY_OFF -> stopStayingReady()
        }
        return START_STICKY
    }

    /** Asks for "Start now" once, then keeps sharing ready for any paired controller. */
    private fun startStayingReady() {
        graph.stayReady = true
        graceJob?.cancel()
        if (capture?.stopped == false) return
        val config = SessionConfig(
            maxSize = graph.maxVideoSize,
            maxFps = STAY_READY_FPS,
            bitrate = START_BITRATE,
            videoCodec = VideoCodec.H264,
            audio = false,
            screenOff = false,
        )
        mainHandler.post {
            ScreenShareConsent.request(this) { resultCode, data ->
                if (resultCode != Activity.RESULT_OK) graph.stayReady = false
                onConsent(resultCode, data, config)
            }
        }
    }

    private fun stopStayingReady() {
        graph.stayReady = false
        if (activeSessionHandle == 0L) capture?.stop()
    }

    override fun onDestroy() {
        graph.stayReady = false
        Receiver.updateSharing(false)
        ScreenShareConsent.cancel()
        graceJob?.cancel()
        capture?.stop()
        keepScreenOn(false)

        val handle = listenerHandle
        listenerHandle = 0L
        if (handle != 0L) {
            NativeCore.nativeListenerStop(handle)
        }

        advertisement?.let {
            runCatching { it.close() }
            advertisement = null
        }

        wifiLock?.let {
            if (it.isHeld) runCatching { it.release() }
        }
        wakeLock?.let {
            if (it.isHeld) runCatching { it.release() }
        }

        bootstrapScope.cancel()
        executor.shutdownNow()
        Receiver.updateState(ReceiverState.Stopped)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startListener() {
        val privateKey = try {
            graph.vault.identity(KeyVault.Slot.CONTROLLED_IDENTITY)
        } catch (e: Exception) {
            Log.e(TAG, "could not read controlled identity key", e)
            stopSelf()
            return
        }

        var handle = startNativeListener(AppGraph.SESSION_PORT, privateKey)
        if (handle == 0L) {
            Log.w(TAG, "listener port ${AppGraph.SESSION_PORT} busy or failed, trying random port 0")
            handle = startNativeListener(0, privateKey)
        }
        privateKey.fill(0)

        if (handle == 0L) {
            Log.e(TAG, "failed to start native listener on any port")
            stopSelf()
            return
        }

        listenerHandle = handle
        val port = NativeCore.nativeListenerPort(handle)
        currentPort = port

        val rand = UUID.randomUUID().toString().take(6)
        advertisement = graph.nsd.advertise(ServiceTypes.SESSION, "teleset-$rand", port)
        Receiver.updateState(ReceiverState.Listening(port))
        updateNotification("Ready to be controlled")
        // Also answer on the account's private network, so a controller on another network can reach us.
        graph.tailnet.resume()
        graph.tailnet.expose(port)
    }

    /**
     * The native side throws when the port is already taken, rather than returning 0. Treat that
     * as "not available" so the caller can fall back to a random port instead of crashing.
     */
    private fun startNativeListener(port: Int, privateKey: ByteArray): Long =
        try {
            DebugTuning.applyTo(this)
            NativeCore.nativeListenerStart(port, privateKey, delegate, START_BITRATE, MIN_BITRATE, MAX_BITRATE)
        } catch (e: CoreException) {
            Log.w(TAG, "native listener on port $port failed: ${e.message}")
            0L
        }

    /**
     * A controller connected. If screen sharing is still running from a moment ago (the line
     * dropped and came back), the new session simply takes over the picture. Otherwise the person
     * holding this phone is asked to share the screen with Android's "Start now" prompt.
     */
    private fun startSharing(sessionHandle: Long, msg: ControlMessage.StartSession) {
        graceJob?.cancel()
        touchNoticeSent = false
        if (TouchService.instance == null) noteTouchControlOff()
        val running = capture
        if (running != null && !running.stopped) {
            Log.i(TAG, "reconnected: screen sharing continues without a new prompt")
            running.attach(sessionHandle)
            return
        }
        mainHandler.post {
            updateNotification("${currentPeerName ?: "A paired phone"} wants to see this screen. Tap Start now.")
            ScreenShareConsent.request(this) { resultCode, data -> onConsent(resultCode, data, msg.config) }
        }
    }

    private fun onConsent(resultCode: Int, data: Intent?, config: SessionConfig) {
        if (resultCode != Activity.RESULT_OK || data == null) {
            Log.i(TAG, "screen sharing not allowed")
            activeSessionHandle.takeIf { it != 0L }?.let {
                sendToController(it, ControlMessage.SessionStopped("The person at ${graph.deviceName} did not allow screen sharing."))
            }
            updateNotification("Ready to be controlled")
            return
        }
        try {
            // Android 14+: this service must be a screen-sharing foreground service before it takes
            // the permission.
            startForeground(
                NOTIFICATION_ID,
                buildNotification("Sharing this screen with ${currentPeerName ?: "a paired phone"}"),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
            val projection = getSystemService(MediaProjectionManager::class.java).getMediaProjection(resultCode, data)
                ?: throw IllegalStateException("Android gave no screen-sharing permission")
            val c = AssistedCapture(this, projection, config) { mainHandler.post { onSharingEnded() } }
            capture = c
            c.start()
            keepScreenOn(true)
            Receiver.updateSharing(true)
            val handle = activeSessionHandle
            if (handle != 0L) c.attach(handle) else scheduleSharingStop()
            Log.i(TAG, "screen sharing started")
        } catch (e: Exception) {
            Log.e(TAG, "screen sharing could not start", e)
            activeSessionHandle.takeIf { it != 0L }?.let {
                sendToController(it, ControlMessage.Error("screen sharing could not start: ${e.message ?: e.javaClass.simpleName}"))
            }
        }
    }

    /** The session ended: stop sending, keep sharing a little longer for a reconnect. */
    private fun endSession() {
        val handle = activeSessionHandle
        activeSessionHandle = 0L
        capture?.detach()
        // Detached first, so the encoder thread can't be sending on it while it is freed.
        if (handle != 0L) runCatching { NativeCore.nativeSessionRelease(handle) }
        if (capture != null) scheduleSharingStop()
    }

    private fun scheduleSharingStop() {
        graceJob?.cancel()
        if (graph.stayReady) return // keep sharing ready with no time limit
        graceJob = bootstrapScope.launch {
            delay(SHARE_GRACE_MS)
            if (activeSessionHandle == 0L) capture?.stop()
        }
    }

    /** Android or the person stopped sharing (or the grace time ran out). */
    private fun onSharingEnded() {
        capture = null
        keepScreenOn(false)
        Receiver.updateSharing(false)
        if (graph.stayReady) {
            // Android stopped it (the phone locked, someone tapped Stop): it needs a new tap.
            graph.stayReady = false
            updateNotification("Stay ready stopped. Open Teleset and tap Stay ready again.")
        }
        runCatching {
            startForeground(NOTIFICATION_ID, buildNotification("Ready to be controlled"), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        }
        activeSessionHandle.takeIf { it != 0L }?.let {
            sendToController(it, ControlMessage.SessionStopped("Screen sharing was stopped on ${graph.deviceName}."))
        }
    }

    private fun noteTouchControlOff() {
        if (touchNoticeSent) return
        touchNoticeSent = true
        activeSessionHandle.takeIf { it != 0L }?.let {
            sendToController(it, ControlMessage.Notice("Touch control is off on ${graph.deviceName}: turn on Teleset touch control in its Accessibility settings."))
        }
    }

    private fun sendToController(handle: Long, msg: ControlMessage) {
        runCatching { NativeCore.nativeSessionSendMessage(handle, SessionBody.encode(msg)) }
    }

    /** Keeps the screen on while sharing: Android stops screen sharing when the phone locks. */
    @Suppress("DEPRECATION")
    private fun keepScreenOn(on: Boolean) {
        if (on) {
            if (screenWakeLock == null) {
                screenWakeLock = getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "teleset:sharing")
                    .apply {
                        setReferenceCounted(false)
                        acquire(SHARE_MAX_MS)
                    }
            }
        } else {
            screenWakeLock?.let { if (it.isHeld) runCatching { it.release() } }
            screenWakeLock = null
        }
    }

    private fun realScreenSize(): Pair<Int, Int> {
        val metrics = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        getSystemService(android.hardware.display.DisplayManager::class.java)
            .getDisplay(android.view.Display.DEFAULT_DISPLAY).getRealMetrics(metrics)
        return metrics.widthPixels to metrics.heightPixels
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Remote Control Station",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Status of this phone while it is ready to be operated or being controlled remotely"
            setShowBadge(false)
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(channel)
    }

    private fun updateNotification(statusText: String) {
        val notification = buildNotification(statusText)
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(NOTIFICATION_ID, notification)
    }

    private fun buildNotification(statusText: String): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this, 0, launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, ListenerService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Teleset")
            .setContentText(statusText)
            .setContentIntent(contentPendingIntent)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        const val TAG = "teleset-listener"
        const val ACTION_START = "org.teleset.app.action.START"
        /** How long screen sharing waits for a dropped controller to reconnect. */
        private const val SHARE_GRACE_MS = 120_000L
        private const val SHARE_MAX_MS = 4 * 60 * 60 * 1000L
        const val ACTION_STOP = "org.teleset.app.action.STOP"
        const val ACTION_STAY_READY = "org.teleset.app.action.STAY_READY"
        const val ACTION_STAY_READY_OFF = "org.teleset.app.action.STAY_READY_OFF"
        private const val STAY_READY_FPS = 60
        const val CHANNEL_ID = "controlled_listener"
        const val NOTIFICATION_ID = 2001

        private const val START_BITRATE = 12_000_000
        private const val MIN_BITRATE = 2_000_000
        private const val MAX_BITRATE = 40_000_000
    }
}
