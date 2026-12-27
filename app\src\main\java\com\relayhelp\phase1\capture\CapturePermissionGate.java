package com.relayhelp.phase1.capture;

/** Pure permission-result check shared with the activity and local unit tests. */
public final class CapturePermissionGate {
    private CapturePermissionGate() {}

    public static boolean isGranted(int resultCode, boolean hasResultData, int successCode) {
        return resultCode == successCode && hasResultData;
    }
}
