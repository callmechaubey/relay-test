package com.relayhelp.phase1;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.relayhelp.phase1.capture.CapturePermissionGate;
import org.junit.Test;

public final class BuildSmokeTest {
    @Test
    public void acceptsOnlyAnApprovedResultWithPermissionData() {
        assertTrue(CapturePermissionGate.isGranted(1, true, 1));
        assertFalse(CapturePermissionGate.isGranted(0, true, 1));
        assertFalse(CapturePermissionGate.isGranted(1, false, 1));
    }
}
