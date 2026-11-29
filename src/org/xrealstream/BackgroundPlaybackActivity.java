package org.xrealstream;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;
import android.os.Bundle;
import java.security.MessageDigest;

public final class BackgroundPlaybackActivity extends Activity {
    private static final String STREAMTUBE = "org.smarttube.phone.xreal";
    private static final String STREAMTUBE_CERT =
            "e98462f4c8f3a526c055c71248553f9d5d08ba0d824d17d96df6099a728830c0";

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        boolean trusted = STREAMTUBE.equals(getCallingPackage()) && trustedCaller();
        android.util.Log.i("XrealStream", "handoff from " + getCallingPackage()
                + (trusted ? ": granted" : ": rejected"));
        if (trusted) {
            int flags = PendingIntent.FLAG_UPDATE_CURRENT |
                    (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent play = PendingIntent.getForegroundService(this, 0,
                    new Intent(this, StreamService.class).setAction(StreamService.PLAY), flags);
            PendingIntent control = PendingIntent.getService(this, 0,
                    new Intent(this, StreamService.class).setAction(StreamService.CONTROL), flags);
            setResult(RESULT_OK, new Intent().putExtra("play", play).putExtra("control", control));
        }
        finish();
    }

    private boolean trustedCaller() {
        try {
            byte[] digest = new byte[32];
            for (int i = 0; i < digest.length; i++) {
                digest[i] = (byte)Integer.parseInt(STREAMTUBE_CERT.substring(2 * i, 2 * i + 2), 16);
            }
            PackageManager manager = getPackageManager();
            if (Build.VERSION.SDK_INT >= 28) {
                return manager.hasSigningCertificate(STREAMTUBE, digest, PackageManager.CERT_INPUT_SHA256);
            }
            for (Signature signature : manager.getPackageInfo(STREAMTUBE, PackageManager.GET_SIGNATURES).signatures) {
                if (MessageDigest.isEqual(digest, MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()))) {
                    return true;
                }
            }
        } catch (PackageManager.NameNotFoundException | java.security.NoSuchAlgorithmException ignored) {}
        return false;
    }
}
