package com.relayhelp.phase1;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.relayhelp.phase1.capture.CapturePermissionGate;
import com.relayhelp.phase1.capture.LanScreenShareService;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.security.SecureRandom;
import java.util.Collections;

/** Share-side screen: displays a one-time LAN code and starts capture only after Android consent. */
public final class ShareActivity extends Activity {
    private static final int REQUEST_SCREEN_CAPTURE = 1501;
    private static final int REQUEST_NOTIFICATIONS = 1502;
    private static final int REQUEST_LOCAL_NETWORK = 1503;
    private static final int PORT = 46281;
    private String sessionCode;
    private TextView status;
    private TextView accessibilityStatus;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        sessionCode = String.format(java.util.Locale.US, "%06d", new SecureRandom().nextInt(1_000_000));
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setGravity(Gravity.CENTER_HORIZONTAL);
        layout.setPadding(28, 38, 28, 24);

        TextView title = new TextView(this);
        title.setText(R.string.share_title);
        title.setTextSize(24);
        layout.addView(title, matchWrap());
        TextView instructions = new TextView(this);
        instructions.setText(R.string.share_instructions);
        instructions.setPadding(0, 12, 0, 12);
        layout.addView(instructions, matchWrap());
        TextView address = new TextView(this);
        address.setText(getString(R.string.share_address, getLocalIpv4(), PORT));
        address.setTextSize(18);
        layout.addView(address, matchWrap());
        TextView code = new TextView(this);
        code.setText(getString(R.string.share_code, sessionCode));
        code.setTextSize(28);
        code.setPadding(0, 12, 0, 12);
        layout.addView(code, matchWrap());

        Button enable = new Button(this);
        enable.setText(R.string.enable_touch_control);
        enable.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        layout.addView(enable, matchWrap());
        accessibilityStatus = new TextView(this);
        accessibilityStatus.setTextSize(13);
        accessibilityStatus.setPadding(0, 0, 0, 8);
        layout.addView(accessibilityStatus, matchWrap());
        TextView disclosure = new TextView(this);
        disclosure.setText(R.string.accessibility_disclosure);
        disclosure.setTextSize(13);
        layout.addView(disclosure, matchWrap());

        Button start = new Button(this);
        start.setText(R.string.start_sharing);
        start.setOnClickListener(v -> requestLocalNetworkPermission());
        layout.addView(start, matchWrap());
        Button stop = new Button(this);
        stop.setText(R.string.stop_sharing);
        stop.setOnClickListener(v -> {
            stopService(new Intent(this, LanScreenShareService.class));
            status.setText(R.string.sharing_stopped);
        });
        layout.addView(stop, matchWrap());
        status = new TextView(this);
        status.setText(R.string.capture_ready);
        status.setPadding(0, 16, 0, 0);
        layout.addView(status, matchWrap());
        setContentView(layout);
    }

    @Override protected void onResume() {
        super.onResume();
        if (accessibilityStatus == null) return;
        String enabled = android.provider.Settings.Secure.getString(
                getContentResolver(), android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        String component = getPackageName() + "/" + com.relayhelp.phase1.capture.RemoteInputAccessibilityService.class.getName();
        boolean active = enabled != null && enabled.toLowerCase(java.util.Locale.ROOT).contains(component.toLowerCase(java.util.Locale.ROOT));
        accessibilityStatus.setText(active ? R.string.touch_control_enabled : R.string.touch_control_not_enabled);
    }

    private void requestLocalNetworkPermission() {
        if (Build.VERSION.SDK_INT >= 37
                && checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.ACCESS_LOCAL_NETWORK"}, REQUEST_LOCAL_NETWORK);
            return;
        }
        requestNotificationPermission();
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQUEST_NOTIFICATIONS);
            return;
        }
        MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_SCREEN_CAPTURE);
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        boolean granted = results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED;
        if (requestCode == REQUEST_LOCAL_NETWORK) {
            if (granted) requestNotificationPermission(); else status.setText(R.string.local_network_denied);
        } else if (requestCode == REQUEST_NOTIFICATIONS) {
            if (granted) requestNotificationPermission(); else status.setText(R.string.notification_permission_required);
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_SCREEN_CAPTURE) return;
        if (!CapturePermissionGate.isGranted(resultCode, data != null, RESULT_OK)) {
            status.setText(R.string.capture_declined);
            return;
        }
        Intent service = new Intent(this, LanScreenShareService.class)
                .putExtra(LanScreenShareService.EXTRA_RESULT_CODE, resultCode)
                .putExtra(LanScreenShareService.EXTRA_RESULT_DATA, data)
                .putExtra(LanScreenShareService.EXTRA_SESSION_CODE, sessionCode)
                .putExtra(LanScreenShareService.EXTRA_PORT, PORT);
        startForegroundService(service);
        status.setText(R.string.share_waiting);
    }

    private String getLocalIpv4() {
        try {
            ConnectivityManager connectivity = getSystemService(ConnectivityManager.class);
            if (connectivity != null) {
                android.net.Network active = connectivity.getActiveNetwork();
                android.net.LinkProperties properties = active == null ? null : connectivity.getLinkProperties(active);
                if (properties != null) {
                    for (LinkAddress link : properties.getLinkAddresses()) {
                        InetAddress address = link.getAddress();
                        if (address instanceof Inet4Address && address.isSiteLocalAddress()) return address.getHostAddress();
                    }
                }
            }
            for (NetworkInterface network : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!network.isUp() || network.isLoopback()) continue;
                for (InetAddress address : Collections.list(network.getInetAddresses())) {
                    if (address instanceof Inet4Address && address.isSiteLocalAddress()) return address.getHostAddress();
                }
            }
        } catch (Exception ignored) { }
        return getString(R.string.ip_unavailable);
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }
}
