package com.relayhelp.phase1;

import android.app.Activity;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;
import org.webrtc.DataChannel;
import org.webrtc.DefaultVideoDecoderFactory;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.MediaStream;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RtpReceiver;
import org.webrtc.SessionDescription;
import org.webrtc.SurfaceViewRenderer;
import org.webrtc.VideoTrack;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Receives the sharing phone's video and sends touch gestures over an encrypted WebRTC data channel. */
public final class ControlActivity extends Activity {
    private static final int PORT = 46281;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private EglBase eglBase;
    private PeerConnectionFactory factory;
    private PeerConnection peer;
    private DataChannel controlChannel;
    private Socket socket;
    private BufferedWriter writer;
    private SurfaceViewRenderer renderer;
    private TextView status;
    private float downX;
    private float downY;
    private String pendingHost;
    private String pendingCode;
    private SessionDescription answerToSend;
    private boolean answerSent;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        showConnectForm();
    }

    private void showConnectForm() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setGravity(Gravity.CENTER_HORIZONTAL);
        layout.setPadding(28, 38, 28, 24);
        TextView title = new TextView(this);
        title.setText(R.string.control_title);
        title.setTextSize(24);
        layout.addView(title, matchWrap());
        TextView instructions = new TextView(this);
        instructions.setText(R.string.control_instructions);
        instructions.setPadding(0, 12, 0, 12);
        layout.addView(instructions, matchWrap());
        EditText host = new EditText(this);
        host.setSingleLine(true);
        host.setHint(R.string.sender_ip_hint);
        layout.addView(host, matchWrap());
        EditText code = new EditText(this);
        code.setSingleLine(true);
        code.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        code.setHint(R.string.session_code_hint);
        layout.addView(code, matchWrap());
        Button connect = new Button(this);
        connect.setText(R.string.connect_button);
        connect.setOnClickListener(v -> requestLocalNetworkThenConnect(host.getText().toString().trim(), code.getText().toString().trim()));
        layout.addView(connect, matchWrap());
        status = new TextView(this);
        status.setText(R.string.control_ready);
        status.setPadding(0, 16, 0, 0);
        layout.addView(status, matchWrap());
        setContentView(layout);
    }

    private void requestLocalNetworkThenConnect(String host, String code) {
        if (host.isEmpty() || code.length() != 6) {
            status.setText(R.string.enter_ip_and_code);
            return;
        }
        if (Build.VERSION.SDK_INT >= 37
                && checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") != PackageManager.PERMISSION_GRANTED) {
            pendingHost = host;
            pendingCode = code;
            requestPermissions(new String[]{"android.permission.ACCESS_LOCAL_NETWORK"}, 1701);
            return;
        }
        connectToSender(host, code);
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != 1701) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) connectToSender(pendingHost, pendingCode);
        else status.setText(R.string.local_network_denied);
    }

    private void connectToSender(String host, String code) {
        status.setText(R.string.connecting);
        io.execute(() -> {
            try {
                socket = connectWithRetry(host);
                BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                writer = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
                writer.write("HELLO|" + code + "\n");
                writer.flush();
                if (!"OK".equals(reader.readLine())) throw new IllegalStateException("Session code rejected or sharing stopped.");
                String offerLine = reader.readLine();
                if (offerLine == null || !offerLine.startsWith("OFFER|")) throw new IllegalStateException("No screen offer received.");
                String offerSdp = new String(Base64.getDecoder().decode(offerLine.substring(6)), StandardCharsets.UTF_8);
                runOnUiThread(() -> {
                    initializePeer();
                    showVideoView();
                    peer.setRemoteDescription(new NoopSdpObserver() {
                        @Override public void onSetSuccess() { createAnswer(); }
                        @Override public void onSetFailure(String error) { showFailure(error); }
                    }, new SessionDescription(SessionDescription.Type.OFFER, offerSdp));
                });
                while (reader.readLine() != null) { /* WebRTC carries media and control once negotiated. */ }
            } catch (Exception error) {
                showFailure(error.getMessage());
            }
        });
    }

    private void initializePeer() {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(this).createInitializationOptions());
        eglBase = EglBase.create();
        factory = PeerConnectionFactory.builder()
                .setVideoDecoderFactory(new DefaultVideoDecoderFactory(eglBase.getEglBaseContext()))
                .createPeerConnectionFactory();
        PeerConnection.RTCConfiguration config = new PeerConnection.RTCConfiguration(new ArrayList<>());
        config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        peer = factory.createPeerConnection(config, new PeerConnection.Observer() {
            @Override public void onSignalingChange(PeerConnection.SignalingState state) { }
            @Override public void onIceConnectionChange(PeerConnection.IceConnectionState state) {
                if (state == PeerConnection.IceConnectionState.CONNECTED || state == PeerConnection.IceConnectionState.COMPLETED)
                    runOnUiThread(() -> status.setText(R.string.control_live));
            }
            @Override public void onStandardizedIceConnectionChange(PeerConnection.IceConnectionState state) { }
            @Override public void onConnectionChange(PeerConnection.PeerConnectionState state) { }
            @Override public void onIceConnectionReceivingChange(boolean receiving) { }
            @Override public void onIceGatheringChange(PeerConnection.IceGatheringState state) {
                if (state == PeerConnection.IceGatheringState.COMPLETE) sendAnswerWhenGathered();
            }
            @Override public void onIceCandidate(IceCandidate candidate) { }
            @Override public void onIceCandidatesRemoved(IceCandidate[] candidates) { }
            @Override public void onAddStream(MediaStream stream) { if (!stream.videoTracks.isEmpty()) attachTrack(stream.videoTracks.get(0)); }
            @Override public void onRemoveStream(MediaStream stream) { }
            @Override public void onDataChannel(DataChannel channel) { controlChannel = channel; }
            @Override public void onRenegotiationNeeded() { }
            @Override public void onAddTrack(RtpReceiver receiver, MediaStream[] streams) {
                if (receiver.track() instanceof VideoTrack) attachTrack((VideoTrack) receiver.track());
            }
        });
    }

    private void createAnswer() {
        peer.createAnswer(new NoopSdpObserver() {
            @Override public void onCreateSuccess(SessionDescription answer) {
                peer.setLocalDescription(new NoopSdpObserver() {
                    @Override public void onSetSuccess() {
                        answerToSend = answer;
                        if (peer.iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE) sendAnswerWhenGathered();
                    }
                    @Override public void onSetFailure(String error) { showFailure(error); }
                }, answer);
            }
            @Override public void onCreateFailure(String error) { showFailure(error); }
        }, new org.webrtc.MediaConstraints());
    }

    private Socket connectWithRetry(String host) throws Exception {
        Exception last = null;
        for (int attempt = 0; attempt < 8; attempt++) {
            Socket candidate = new Socket();
            try {
                candidate.connect(new InetSocketAddress(host, PORT), 2500);
                candidate.setTcpNoDelay(true);
                return candidate;
            } catch (Exception error) {
                last = error;
                try { candidate.close(); } catch (Exception ignored) { }
                Thread.sleep(500);
            }
        }
        throw last == null ? new IllegalStateException("No connection attempt was made.") : last;
    }

    private synchronized void sendAnswerWhenGathered() {
        if (answerSent || answerToSend == null || writer == null) return;
        answerSent = true;
        SessionDescription answer = answerToSend;
        try {
            synchronized (writer) {
                writer.write("ANSWER|" + Base64.getEncoder().encodeToString(answer.description.getBytes(StandardCharsets.UTF_8)) + "\n");
                writer.flush();
            }
        } catch (Exception error) { showFailure(error.getMessage()); }
    }

    private void showVideoView() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(12, 16, 12, 16);
        status = new TextView(this);
        status.setText(R.string.connected_waiting_video);
        layout.addView(status, matchWrap());
        FrameLayout container = new FrameLayout(this);
        layout.addView(container, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        Button disconnect = new Button(this);
        disconnect.setText(R.string.disconnect_button);
        disconnect.setOnClickListener(v -> finish());
        layout.addView(disconnect, matchWrap());
        setContentView(layout);
        renderer = new SurfaceViewRenderer(this);
        renderer.init(eglBase.getEglBaseContext(), null);
        renderer.setScalingType(org.webrtc.RendererCommon.ScalingType.SCALE_ASPECT_FIT);
        container.addView(renderer, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        renderer.setOnTouchListener((view, event) -> sendTouch(event));
    }

    private void attachTrack(VideoTrack track) { runOnUiThread(() -> track.addSink(renderer)); }

    private boolean sendTouch(MotionEvent event) {
        float x = Math.max(0f, Math.min(1f, event.getX() / Math.max(1, renderer.getWidth())));
        float y = Math.max(0f, Math.min(1f, event.getY() / Math.max(1, renderer.getHeight())));
        if (event.getAction() == MotionEvent.ACTION_DOWN) { downX = x; downY = y; return true; }
        if (event.getAction() == MotionEvent.ACTION_UP && controlChannel != null && controlChannel.state() == DataChannel.State.OPEN) {
            try {
                int duration = (int) Math.max(40, Math.min(900, event.getEventTime() - event.getDownTime()));
                JSONObject message = new JSONObject().put("x0", downX).put("y0", downY).put("x1", x).put("y1", y).put("duration", duration);
                controlChannel.send(new DataChannel.Buffer(ByteBuffer.wrap(message.toString().getBytes(StandardCharsets.UTF_8)), false));
            } catch (Exception ignored) { }
        }
        return true;
    }

    private void showFailure(String message) {
        runOnUiThread(() -> { if (status != null) status.setText(getString(R.string.connection_failed, message == null ? "unknown" : message)); });
    }

    private void closeSession() {
        if (controlChannel != null) controlChannel.close();
        if (peer != null) peer.close();
        if (renderer != null) renderer.release();
        if (factory != null) factory.dispose();
        if (eglBase != null) eglBase.release();
        if (socket != null) try { socket.close(); } catch (Exception ignored) { }
        io.shutdownNow();
    }
    @Override protected void onDestroy() { closeSession(); super.onDestroy(); }
    private LinearLayout.LayoutParams matchWrap() { return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT); }

    private static class NoopSdpObserver implements org.webrtc.SdpObserver {
        @Override public void onCreateSuccess(SessionDescription description) { }
        @Override public void onSetSuccess() { }
        @Override public void onCreateFailure(String error) { }
        @Override public void onSetFailure(String error) { }
    }
}
