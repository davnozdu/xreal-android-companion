package org.xrealstream;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import java.io.IOException;

/**
 * Foreground service inside XREAL Stream that keeps Boosteroid auth sync (TCP :27196)
 * and gamepad forwarding (UDP :27195) unfrozen by Android 14/15 while the screen is dimmed/off.
 */
public final class BoosteroidBridgeService extends Service {
    static final String PREFS = "xreal_boosteroid";
    static final String ACTION_STOP = "org.xrealstream.STOP_BOOSTEROID_BRIDGE";
    private static final String CHANNEL_ID = "xreal.boosteroid";
    private static final int NOTIF_ID = 2;
    private static final String TAG = "XrealBoosteroidSvc";

    private static volatile BoosteroidBridge sBridge;

    static BoosteroidBridge bridge() {
        return sBridge;
    }

    static boolean isLoggedIn(Context ctx) {
        return !ctx.getSharedPreferences(PREFS, MODE_PRIVATE).getString("access_token", "").isEmpty();
    }

    static String status(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences(PREFS, MODE_PRIVATE);
        if (p.getString("access_token", "").isEmpty()) return "Boosteroid · Войти";
        String title = p.getString("selected_title", "");
        if (!title.isEmpty()) return "Boosteroid · " + title;
        String who = p.getString("nickname", "");
        if (who.isEmpty()) who = p.getString("email", "");
        return "Boosteroid · " + (who.isEmpty() ? "выбрать игру" : who);
    }

    static void ensureStarted(Context ctx) {
        Intent i = new Intent(ctx, BoosteroidBridgeService.class);
        try {
            ctx.startForegroundService(i);
        } catch (RuntimeException e) {
            Log.w(TAG, "Cannot start Boosteroid bridge service: " + e.getMessage());
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        startForegroundCompat();
        if (sBridge == null) {
            BoosteroidBridge b = new BoosteroidBridge(this::buildSyncJson);
            try {
                b.start();
                sBridge = b;
            } catch (IOException e) {
                Log.e(TAG, "Failed to start bridge: " + e.getMessage());
            }
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        startForegroundCompat();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        BoosteroidBridge b = sBridge;
        sBridge = null;
        if (b != null) b.close();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void startForegroundCompat() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "Boosteroid (очки)", NotificationManager.IMPORTANCE_LOW);
            ch.setSound(null, null);
            nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(this, BoosteroidActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 20, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, BoosteroidBridgeService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 21, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification n = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("XREAL Stream · Boosteroid")
                .setContentText("Мост авторизации и геймпада для очков активен")
                .setContentIntent(pi)
                .addAction(new Notification.Action.Builder((Icon) null, "Остановить", stopPi).build())
                .setOngoing(true)
                .build();

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    private String buildSyncJson(boolean isLaunch) {
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        boolean fullHd = p.getBoolean("res_1080", true);
        boolean fps60 = p.getBoolean("fps_60", true);
        boolean audioOn = p.getBoolean("audio_on", true);
        int bitrateKbps = p.getInt("bitrate_mbps", 0) * 1000;
        return BoosteroidJson.stringify(BoosteroidJson.obj(
                "access_token", p.getString("access_token", ""),
                "refresh_token", p.getString("refresh_token", ""),
                "user_data", p.getString("user_data", ""),
                "device_id", p.getString("device_id", ""),
                "user_id", p.getString("user_id", ""),
                "email", p.getString("email", ""),
                "app_id", p.getInt("selected_app_id", 0),
                "width", fullHd ? 1920 : 1280,
                "height", fullHd ? 1080 : 720,
                "fps", fps60 ? 60 : 30,
                "bitrate", bitrateKbps,
                "audio", audioOn ? 1 : 0));
    }
}
