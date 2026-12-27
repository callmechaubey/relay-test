package com.relayhelp.phase1.capture;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.util.DisplayMetrics;
import android.view.accessibility.AccessibilityEvent;

import org.json.JSONObject;

/** Injects only the explicit touch gestures sent during a visible, consented share session. */
public final class RemoteInputAccessibilityService extends AccessibilityService {
    private static volatile RemoteInputAccessibilityService activeInstance;

    @Override protected void onServiceConnected() { activeInstance = this; }
    @Override public void onAccessibilityEvent(AccessibilityEvent event) { }
    @Override public void onInterrupt() { }
    @Override public void onDestroy() { if (activeInstance == this) activeInstance = null; super.onDestroy(); }

    public static boolean dispatchRemoteGesture(JSONObject message) {
        RemoteInputAccessibilityService service = activeInstance;
        if (service == null) return false;
        DisplayMetrics metrics = service.getResources().getDisplayMetrics();
        float x0 = (float) message.optDouble("x0", 0) * metrics.widthPixels;
        float y0 = (float) message.optDouble("y0", 0) * metrics.heightPixels;
        float x1 = (float) message.optDouble("x1", 0) * metrics.widthPixels;
        float y1 = (float) message.optDouble("y1", 0) * metrics.heightPixels;
        int duration = Math.max(40, Math.min(900, message.optInt("duration", 80)));
        Path path = new Path();
        path.moveTo(x0, y0);
        path.lineTo(x1, y1);
        GestureDescription.StrokeDescription stroke = new GestureDescription.StrokeDescription(path, 0, duration);
        return service.dispatchGesture(new GestureDescription.Builder().addStroke(stroke).build(), null, null);
    }
}
