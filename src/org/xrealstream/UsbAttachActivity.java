package org.xrealstream;

import android.app.Activity;
import android.os.Bundle;

/**
 * Target of USB_DEVICE_ATTACHED for glasses with the USB Tunnel on. Being chosen here (with
 * "always") is what grants the app a lasting USB permission; the tunnel itself is opened by
 * StreamService when a session starts.
 */
public final class UsbAttachActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        finish();
    }
}
