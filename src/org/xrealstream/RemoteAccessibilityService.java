package org.xrealstream;

import android.accessibilityservice.AccessibilityService;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

/**
 * Global rootless key interceptor for a chosen Bluetooth remote (e.g. Xiaomi RC).
 * Consumes key events from the selected remote and forwards them over UDP to the glasses.
 */
public final class RemoteAccessibilityService extends AccessibilityService {
    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        // Not needed; we only intercept hardware KeyEvents from the selected remote.
    }

    @Override public void onInterrupt() {}

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        String dev = GlassRemoteBridge.selectedDevice(this);
        if (!dev.isEmpty()) {
            GlassRemoteBridge.sendSeekStep(GlassRemoteBridge.seekStep(this));
        }
    }

    @Override protected boolean onKeyEvent(KeyEvent event) {
        return GlassRemoteBridge.handleKeyEvent(this, event);
    }
}
