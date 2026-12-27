package com.relayhelp.phase1.capture;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.IBinder;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import com.relayhelp.phase1.R;

import org.json.JSONObject;
import org.webrtc.DataChannel;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.MediaStream;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RtpReceiver;
import org.webrtc.ScreenCapturerAndroid;
import org.webrtc.SessionDescription;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.VideoSource;
import org.webrtc.VideoTrack;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Visible sender service. LAN signaling is one-session, one-client, and uses a short code. */
public final class LanScreenShareService extends Service {
    public static final String EXTRA_RESULT_CODE = "projection_result_code";
    public static final String EXTRA_RESULT_DATA = "projection_result_data";
    public static final String EXTRA_SESSION_CODE = "session_code";
    public static final String EXTRA_PORT = "session_port";
    private static final String CHANNEL_ID = "remote_share";
    private static final int NOTIFICATION_ID = 2;

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private String sessionCode;
    private int port;
    private ServerSocket serverSocket;
    private Socket clientSocket;
    private BufferedWriter writer;
    private EglBase eglBase;
    private PeerConnectionFactory factory;
    private PeerConnection peer;
    private ScreenCapturerAndroid screenCapturer;
    private SurfaceTextureHelper textureHelper;
    private VideoSource videoSource;
    private DataChannel localControlChannel;

    @Override public void onCreate() {
        super.onCreate();
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID, getString(R.string.share_notification_channel), NotificationManager.IMPORTANCE_LOW);
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || !intent.hasExtra(EXTRA_RESULT_DATA)) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        Notification notification = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(getString(R.string.share_notification_title))
                .setContentText(getString(R.string.share_notification_text))
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setOngoing(true).build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        else startForeground(NOTIFICATION_ID, notification);

        sessionCode = intent.getStringExtra(EXTRA_SESSION_CODE);
        port = intent.getIntExtra(EXTRA_PORT, 46281);
        Intent projectionData = intent.getParcelableExtra(EXTRA_RESULT_DATA);
        startLocalCapture(projectionData);
        io.execute(this::serveOneController);
        return START_NOT_STICKY;
    }

    private void startLocalCapture(Intent projectionData) {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(this).createInitializationOptions());
        eglBase = EglBase.create();
        factory = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(new DefaultVideoEncoderFactory(eglBase.getEglBaseContext(), true, true))
                .createPeerConnectionFactory();
        textureHelper = SurfaceTextureHelper.create("ShareCapture", eglBase.getEglBaseContext());
        videoSource = factory.createVideoSource(true);
        screenCapturer = new ScreenCapturerAndroid(projectionData, new MediaProjection.Callback() {
            @Override public void onStop() { stopSelf(); }
        });
        screenCapturer.initialize(textureHelper, getApplicationContext(), videoSource.getCapturerObserver());
        DisplayMetrics metrics = getResources().getDisplayMetrics();
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            WindowManager wm = getSystemService(WindowManager.class);
            wm.getDefaultDisplay().getRealMetrics(metrics);
        }
        float scale = Math.min(1f, 1280f / Math.max(metrics.widthPixels, metrics.heightPixels));
        int width = Math.max(320, (int) (metrics.widthPixels * scale));
        int height = Math.max(320, (int) (metrics.heightPixels * scale));
        screenCapturer.startCapture(width, height, 24);
    }

    private void serveOneController() {
        try (ServerSocket server = new ServerSocket(port)) {
            serverSocket = server;
            server.setSoTimeout(0);
            BufferedReader reader;
            while (true) {
                Socket candidate = server.accept();
                candidate.setTcpNoDelay(true);
                BufferedReader candidateReader = new BufferedReader(new InputStreamReader(candidate.getInputStream(), StandardCharsets.UTF_8));
                BufferedWriter candidateWriter = new BufferedWriter(new OutputStreamWriter(candidate.getOutputStream(), StandardCharsets.UTF_8));
                String hello = candidateReader.readLine();
                if (("HELLO|" + sessionCode).equals(hello)) {
                    clientSocket = candidate;
                    reader = candidateReader;
                    writer = candidateWriter;
                    break;
                }
                candidateWriter.write("NO\n");
                candidateWriter.flush();
                candidate.close();
            }
            writer.write("OK\n"); writer.flush();
            createPeerAndOffer();
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("ANSWER|")) {
                    String answer = new String(Base64.getDecoder().decode(line.substring(7)), StandardCharsets.UTF_8);
                    peer.setRemoteDescription(new NoopSdpObserver(), new SessionDescription(SessionDescription.Type.ANSWER, answer));
                }
            }
            stopSelf();
        } catch (Exception error) {
            stopSelf();
        }
    }

    private void createPeerAndOffer() {
        PeerConnection.RTCConfiguration config = new PeerConnection.RTCConfiguration(new ArrayList<>());
        config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        peer = factory.createPeerConnection(config, new PeerConnection.Observer() {
            @Override public void onSignalingChange(PeerConnection.SignalingState state) { }
            @Override public void onIceConnectionChange(PeerConnection.IceConnectionState state) { }
            @Override public void onStandardizedIceConnectionChange(PeerConnection.IceConnectionState state) { }
            @Override public void onConnectionChange(PeerConnection.PeerConnectionState state) { }
            @Override public void onIceConnectionReceivingChange(boolean receiving) { }
            @Override public void onIceGatheringChange(PeerConnection.IceGatheringState state) {
                if (state == PeerConnection.IceGatheringState.COMPLETE) sendOffer();
            }
            @Override public void onIceCandidate(IceCandidate candidate) { }
            @Override public void onIceCandidatesRemoved(IceCandidate[] candidates) { }
            @Override public void onAddStream(MediaStream stream) { }
            @Override public void onRemoveStream(MediaStream stream) { }
            @Override public void onDataChannel(DataChannel channel) { registerControlChannel(channel); }
            @Override public void onRenegotiationNeeded() { }
            @Override public void onAddTrack(RtpReceiver receiver, MediaStream[] streams) { }
        });
        VideoTrack track = factory.createVideoTrack("screen-track", videoSource);
        peer.addTrack(track, java.util.Collections.singletonList("relay-help-screen"));
        DataChannel.Init options = new DataChannel.Init();
        localControlChannel = peer.createDataChannel("remote-control", options);
        registerControlChannel(localControlChannel);
        peer.createOffer(new NoopSdpObserver() {
            @Override public void onCreateSuccess(SessionDescription offer) {
                peer.setLocalDescription(new NoopSdpObserver(), offer);
            }
        }, new org.webrtc.MediaConstraints());
    }

    private void sendOffer() {
        try {
            SessionDescription local = peer.getLocalDescription();
            if (local == null || writer == null) return;
            String encoded = Base64.getEncoder().encodeToString(local.description.getBytes(StandardCharsets.UTF_8));
            synchronized (writer) { writer.write("OFFER|" + encoded + "\n"); writer.flush(); }
        } catch (Exception error) { stopSelf(); }
    }

    private void registerControlChannel(DataChannel channel) {
        channel.registerObserver(new DataChannel.Observer() {
            @Override public void onBufferedAmountChange(long previousAmount) { }
            @Override public void onStateChange() { }
            @Override public void onMessage(DataChannel.Buffer buffer) {
                if (buffer.binary) return;
                try {
                    ByteBuffer data = buffer.data;
                    byte[] bytes = new byte[data.remaining()];
                    data.get(bytes);
                    RemoteInputAccessibilityService.dispatchRemoteGesture(new JSONObject(new String(bytes, StandardCharsets.UTF_8)));
                } catch (Exception ignored) { }
            }
        });
    }

    @Override public void onDestroy() {
        try { if (clientSocket != null) clientSocket.close(); } catch (Exception ignored) { }
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) { }
        if (localControlChannel != null) localControlChannel.close();
        if (peer != null) peer.close();
        if (screenCapturer != null) screenCapturer.stopCapture();
        if (screenCapturer != null) screenCapturer.dispose();
        if (videoSource != null) videoSource.dispose();
        if (textureHelper != null) textureHelper.dispose();
        if (factory != null) factory.dispose();
        if (eglBase != null) eglBase.release();
        io.shutdownNow();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private static class NoopSdpObserver implements org.webrtc.SdpObserver {
        @Override public void onCreateSuccess(SessionDescription description) { }
        @Override public void onSetSuccess() { }
        @Override public void onCreateFailure(String error) { }
        @Override public void onSetFailure(String error) { }
    }
}
