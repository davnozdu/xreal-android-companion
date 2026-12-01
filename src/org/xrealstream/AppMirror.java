package org.xrealstream;

import android.content.Context;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Streams one Android app to the glasses: scrcpy-server (bundled, Apache 2.0) runs with root
 * through su, creates a 1920x1080 virtual display, starts the app there and encodes it as raw
 * H.264. The glasses read that stream from our HTTP server like any other video, in live mode
 * (launcher "START ... LIVE"). The phone's own screen stays free.
 *
 * Measured with a Mac relay (2026-11-30): no visible lag; 1080p must stay at 30 fps (the
 * glasses need ~28 ms per 1080p frame), so the server is capped at 30.
 */
final class AppMirror implements MediaHttp.Media {
    static final String SCHEME = "xreal-app";
    private static final String TAG = "XrealApp";
    private static final String SERVER_VERSION = "5.0.1";
    private static final String ASSET = "scrcpy-server.jar";
    private static final String DEVICE_JAR = "/data/local/tmp/xreal-scrcpy.jar";
    private static final int TYPE_INJECT_KEYCODE = 0, TYPE_INJECT_TOUCH = 2, TYPE_INJECT_SCROLL = 3;
    private static final int TYPE_START_APP = 16, TYPE_SET_DISPLAY_POWER = 10;
    static final String BLANK = "app_blank_phone";   // 1 = turn the phone panel off while mirroring
    private static final int WIDTH = 1920, HEIGHT = 1080;
    private static final long FINGER = -2;   // scrcpy POINTER_ID_GENERIC_FINGER
    private static final Pattern DISPLAY = Pattern.compile("New display: .*\\(id=(\\d+)\\)");
    static final String FPS = "app_fps", BITRATE = "app_bitrate_mbps", DPI = "app_dpi", RECENT = "app_recent";
    static final int[] FPS_CHOICES = {24, 30, 60}, BITRATE_CHOICES = {4, 6, 8, 12}, DPI_CHOICES = {160, 200, 240, 280, 320};

    private static java.io.File logFile;

    /** This phone filters app logcat; keep our own short log: run-as org.xrealstream cat files/app-mirror.log */
    static synchronized void log(String line) {
        Log.i(TAG, line);
        if (logFile == null) return;
        try {
            if (logFile.length() > 512 * 1024) logFile.delete();
            try (java.io.FileWriter out = new java.io.FileWriter(logFile, true)) {
                out.write(new java.text.SimpleDateFormat("HH:mm:ss.SSS ", Locale.ROOT).format(new java.util.Date())
                        + line + "\n");
            }
        } catch (IOException ignored) {}
    }

    static int setting(Context context, String key) {
        int fallback = FPS.equals(key) ? 30 : BITRATE.equals(key) ? 8 : 240;
        return context.getSharedPreferences(StreamService.PREFS, Context.MODE_PRIVATE).getInt(key, fallback);
    }

    /** Most recent first, at most 5. */
    static java.util.List<String> recent(Context context) {
        String value = context.getSharedPreferences(StreamService.PREFS, Context.MODE_PRIVATE).getString(RECENT, "");
        java.util.List<String> list = new java.util.ArrayList<>();
        for (String pkg : value.split(",")) if (!pkg.isEmpty()) list.add(pkg);
        return list;
    }

    static void remember(Context context, String pkg) {
        java.util.List<String> list = recent(context);
        list.remove(pkg);
        list.add(0, pkg);
        while (list.size() > 5) list.remove(list.size() - 1);
        context.getSharedPreferences(StreamService.PREFS, Context.MODE_PRIVATE).edit()
                .putString(RECENT, android.text.TextUtils.join(",", list)).apply();
    }

    private final String packageName;
    private final String scid;
    private Process server, shell;
    private Writer shellInput;
    private LocalServerSocket listener;
    private LocalSocket video, control;
    private volatile int displayId = -1;
    private volatile boolean closed, ended;
    private final Object sinkLock = new Object();
    private OutputStream sink;
    private Thread reader, waker;
    private final Context context;
    private android.os.PowerManager.WakeLock awake;
    private android.content.BroadcastReceiver powerKey;
    private volatile boolean blanked;
    private RemoteInput remote;

    AppMirror(Context context, String packageName) throws IOException, InterruptedException {
        this.packageName = packageName;
        this.context = context.getApplicationContext();
        logFile = new java.io.File(context.getFilesDir(), "app-mirror.log");
        log("start " + packageName);
        scid = String.format(Locale.ROOT, "%08x", new SecureRandom().nextInt() & 0x7fffffff);
        try {
            start(context);
        } catch (IOException | InterruptedException | RuntimeException error) {
            close();
            throw error;
        }
    }

    static String packageOf(android.net.Uri uri) {
        return SCHEME.equals(uri.getScheme()) ? uri.getSchemeSpecificPart() : null;
    }

    private void start(Context context) throws IOException, InterruptedException {
        File jar = new File(context.getFilesDir(), ASSET);
        try (InputStream in = context.getAssets().open(ASSET); OutputStream out = new FileOutputStream(jar)) {
            byte[] buffer = new byte[65536];
            int count;
            while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
        }
        // One root shell for the whole session: copies the jar now, keeps the display awake later.
        shell = new ProcessBuilder("su").redirectErrorStream(true).start();
        shellInput = new OutputStreamWriter(shell.getOutputStream(), StandardCharsets.UTF_8);
        drain(shell.getInputStream(), "su");
        root("cp '" + jar.getAbsolutePath() + "' " + DEVICE_JAR + " && chmod 644 " + DEVICE_JAR
                + " && chown 2000:2000 " + DEVICE_JAR);

        listener = new LocalServerSocket("scrcpy_" + scid);
        String command = "CLASSPATH=" + DEVICE_JAR + " app_process / com.genymobile.scrcpy.Server "
                + SERVER_VERSION + " scid=" + scid + " log_level=debug tunnel_forward=false"
                + " audio=false control=true cleanup=true raw_stream=true video_codec=h264"
                + " video_bit_rate=" + setting(context, BITRATE) * 1000000
                + " max_fps=" + setting(context, FPS)
                + " new_display=1920x1080/" + setting(context, DPI)
                + " video_codec_options=i-frame-interval:int=2,prepend-sps-pps-to-idr-frames:int=1";
        // scrcpy expects the shell user (its fake context is com.android.shell); fall back to
        // plain root if this su cannot switch users.
        for (String[] launch : new String[][]{{"su", "2000", "-c", command}, {"su", "-c", command}}) {
            server = new ProcessBuilder(launch).redirectErrorStream(true).start();
            drain(server.getInputStream(), "server");
            video = accept(8000);
            if (video != null) break;
            server.destroy();
            if (closed) throw new InterruptedException();
            log("scrcpy-server did not connect as " + launch[1]);
        }
        if (video == null) throw new IOException("Нет root-доступа для трансляции приложения");
        control = accept(4000);
        if (control == null) throw new IOException("scrcpy: нет канала управления");
        drain(control.getInputStream(), null);

        byte[] name = packageName.getBytes(StandardCharsets.UTF_8);
        if (name.length > 255) throw new IOException("Слишком длинное имя пакета");
        synchronized (this) {
            OutputStream out = control.getOutputStream();
            out.write(new byte[]{(byte)TYPE_START_APP, (byte)name.length});
            out.write(name);
            out.flush();
        }

        reader = new Thread(this::pump, "xreal-app-video");
        reader.start();
        keepAwake();
        if (RemoteInput.enabled(context)) {
            try {
                remote = new RemoteInput(context, this::injectKey);
                remote.start();
            } catch (IOException e) {
                log("remote input unavailable: " + e);
            }
        }
    }

    private LocalSocket accept(long timeoutMs) throws IOException {
        LocalSocket[] result = new LocalSocket[1];
        IOException[] failure = new IOException[1];
        Thread acceptor = new Thread(() -> {
            try { result[0] = listener.accept(); } catch (IOException e) { failure[0] = e; }
        }, "xreal-app-accept");
        acceptor.start();
        try {
            acceptor.join(timeoutMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (acceptor.isAlive()) {
            // LocalServerSocket.accept cannot time out: reopen the listener under the same name.
            listener.close();
            try { acceptor.join(1000); } catch (InterruptedException ignored) {}
            if (result[0] == null && !closed) listener = new LocalServerSocket("scrcpy_" + scid);
        }
        return result[0];
    }

    private void drain(InputStream input, String label) {
        Thread thread = new Thread(() -> {
            try (InputStream in = input) {
                if (label == null) {
                    byte[] buffer = new byte[4096];
                    while (in.read(buffer) != -1) {}
                    return;
                }
                BufferedReader lines = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
                String line;
                while ((line = lines.readLine()) != null) {
                    log(label + ": " + line);
                    Matcher matcher = DISPLAY.matcher(line);
                    if (matcher.find()) displayId = Integer.parseInt(matcher.group(1));
                }
            } catch (IOException | NumberFormatException ignored) {}
        }, "xreal-app-log");
        thread.setDaemon(true);
        thread.start();
    }

    private synchronized void root(String line) throws IOException {
        shellInput.write(line + "\n");
        shellInput.flush();
    }

    /**
     * On this phone the virtual display stays in display group 0 (FLAG_OWN_DISPLAY_GROUP has no
     * effect), so it goes dark with the phone's screen. Keep the system awake instead and turn
     * only the phone's panel off (scrcpy SET_DISPLAY_POWER, like --turn-screen-off). The power
     * key then toggles the phone's panel; the mirrored app keeps running either way.
     */
    private void keepAwake() {
        android.os.PowerManager power = (android.os.PowerManager) context.getSystemService(Context.POWER_SERVICE);
        @SuppressWarnings("deprecation")
        int level = android.os.PowerManager.SCREEN_DIM_WAKE_LOCK | android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP;
        awake = power.newWakeLock(level, "XREAL Stream:app mirror");
        awake.acquire();
        boolean blank = context.getSharedPreferences(StreamService.PREFS, Context.MODE_PRIVATE).getInt(BLANK, 1) == 1;
        powerKey = new android.content.BroadcastReceiver() {
            @Override public void onReceive(Context c, android.content.Intent intent) {
                if (closed) return;
                boolean wasBlanked = blanked;
                new Thread(() -> {
                    try {
                        root("input keyevent 224");   // the power key put everything to sleep: wake
                        if (!wasBlanked) {
                            Thread.sleep(600);
                            setPanel(false);
                        } else {
                            blanked = false;
                        }
                    } catch (IOException | InterruptedException ignored) {}
                }, "xreal-app-power").start();
            }
        };
        context.registerReceiver(powerKey, new android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_OFF));
        waker = new Thread(() -> {
            try {
                if (blank) {
                    Thread.sleep(1500);
                    setPanel(false);
                }
                // Android may power the panel back on (dimming, brightness); turn it off again.
                // Also log the battery current: the glasses run on the phone's USB power, so it
                // is the whole system's draw (run-as org.xrealstream cat files/app-mirror.log).
                android.os.BatteryManager battery =
                        (android.os.BatteryManager) context.getSystemService(Context.BATTERY_SERVICE);
                while (!closed) {
                    Thread.sleep(10000);
                    if (blanked && !closed) setPanel(false);
                    if (battery != null) {
                        android.content.Intent state = context.registerReceiver(null,
                                new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
                        int mv = state == null ? 0 : state.getIntExtra(android.os.BatteryManager.EXTRA_VOLTAGE, 0);
                        log("power: current_ua=" + battery.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
                                + " avg_ua=" + battery.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE)
                                + " mv=" + mv + " level=" + battery.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
                                + " panel=" + (blanked ? "off" : "on"));
                    }
                }
            } catch (InterruptedException | IOException ignored) {}
        }, "xreal-app-panel");
        waker.setDaemon(true);
        waker.start();
    }

    private void setPanel(boolean on) throws IOException {
        if (control == null || closed && !on) return;
        synchronized (this) {
            OutputStream out = control.getOutputStream();
            out.write(new byte[]{(byte) TYPE_SET_DISPLAY_POWER, (byte) (on ? 1 : 0)});
            out.flush();
        }
        blanked = !on;
    }

    private void injectKey(int keycode, int action) throws IOException {
        if (control == null || closed) return;
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream(14);
        java.io.DataOutputStream msg = new java.io.DataOutputStream(bytes);
        msg.writeByte(TYPE_INJECT_KEYCODE);
        msg.writeByte(action);
        msg.writeInt(keycode);
        msg.writeInt(0);
        msg.writeInt(0);
        synchronized (this) {
            OutputStream out = control.getOutputStream();
            out.write(bytes.toByteArray());
            out.flush();
        }
    }

    private void pump() {
        byte[] buffer = new byte[256 * 1024];
        try (InputStream in = video.getInputStream()) {
            int count;
            while (!closed && (count = in.read(buffer)) != -1) {
                OutputStream target;
                synchronized (sinkLock) { target = sink; }
                if (target == null) continue;   // nobody watching yet; SPS/PPS repeat at each IDR
                try {
                    target.write(buffer, 0, count);
                    target.flush();
                } catch (IOException e) {
                    synchronized (sinkLock) {
                        if (sink == target) sink = null;
                        sinkLock.notifyAll();
                    }
                }
            }
        } catch (IOException ignored) {
        } finally {
            synchronized (sinkLock) {
                ended = true;
                sinkLock.notifyAll();
            }
        }
    }

    @Override public boolean relay(String path, String suffix, String method, String range, OutputStream out)
            throws IOException {
        if (suffix.startsWith("/input/")) {
            // AirMouse on the glasses: tap/X/Y, scroll/X/Y/D, back (X, Y in 0..10000)
            boolean done = false;
            try { done = inject(suffix.substring(7).split("/")); }
            catch (NumberFormatException | IOException e) { log("input " + suffix + ": " + e); }
            log("input " + suffix.substring(7) + (done ? " sent" : " NOT sent"));
            MediaHttp.reply(out, done ? "204 No Content" : "400 Bad Request", "");
            return true;
        }
        if (!suffix.isEmpty()) return false;
        MediaHttp.headers(out, "200 OK", "Content-Type: video/h264\r\n");
        if ("HEAD".equals(method)) return true;
        synchronized (sinkLock) {
            sink = out;   // a reconnect takes the stream over from the previous request
            sinkLock.notifyAll();
            try {
                while (sink == out && !ended && !closed) sinkLock.wait(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (sink == out) sink = null;
        }
        return true;
    }

    private boolean inject(String[] part) throws IOException {
        if (control == null || closed) return false;
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream(64);
        java.io.DataOutputStream msg = new java.io.DataOutputStream(bytes);
        if (part.length == 1 && "back".equals(part[0])) {
            relaunchIfGone();
            for (int action = 0; action <= 1; action++) {   // KEYCODE_BACK down + up
                msg.writeByte(TYPE_INJECT_KEYCODE);
                msg.writeByte(action);
                msg.writeInt(4);
                msg.writeInt(0);
                msg.writeInt(0);
            }
        } else if (part.length >= 3 && ("tap".equals(part[0]) || "scroll".equals(part[0]))) {
            int x = clamp(Integer.parseInt(part[1])) * (WIDTH - 1) / 10000;
            int y = clamp(Integer.parseInt(part[2])) * (HEIGHT - 1) / 10000;
            if ("tap".equals(part[0])) {
                for (int action = 0; action <= 1; action++) {   // finger down + up
                    msg.writeByte(TYPE_INJECT_TOUCH);
                    msg.writeByte(action);
                    msg.writeLong(FINGER);
                    position(msg, x, y);
                    msg.writeShort(action == 0 ? 0xffff : 0);
                    msg.writeInt(0);
                    msg.writeInt(0);
                }
            } else {
                int notches = part.length > 3 ? Math.max(-4, Math.min(4, Integer.parseInt(part[3]))) : 1;
                msg.writeByte(TYPE_INJECT_SCROLL);
                position(msg, x, y);
                msg.writeShort(0);
                msg.writeShort(notches * 2 * 0x7fff / 16);   // i16 fixed point of [-16, 16]
                msg.writeInt(0);
            }
        } else {
            return false;
        }
        synchronized (this) {
            OutputStream out = control.getOutputStream();
            out.write(bytes.toByteArray());
            out.flush();
        }
        return true;
    }

    private volatile long relaunchCheckAt;

    /** "Back" on the app's first screen closes it, and the virtual display has no home screen:
     *  look a moment later and start the app again if nothing of it is left on the display. */
    private void relaunchIfGone() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - relaunchCheckAt < 800) return;   // one check per burst of presses
        relaunchCheckAt = now;
        Thread check = new Thread(() -> {
            try {
                Thread.sleep(1200);
                int id = displayId;
                if (closed || id < 0 || appOnDisplay(id)) return;
                log("app left display " + id + " after back: starting it again");
                byte[] name = packageName.getBytes(StandardCharsets.UTF_8);
                synchronized (this) {
                    OutputStream out = control.getOutputStream();
                    out.write(new byte[]{(byte) TYPE_START_APP, (byte) name.length});
                    out.write(name);
                    out.flush();
                }
            } catch (IOException | InterruptedException e) {
                log("relaunch check failed: " + e);
            }
        }, "xreal-app-relaunch");
        check.setDaemon(true);
        check.start();
    }

    private boolean appOnDisplay(int id) throws IOException, InterruptedException {
        Process dump = new ProcessBuilder("su", "-c", "dumpsys activity activities").redirectErrorStream(true).start();
        boolean inside = false, found = false;
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(dump.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = lines.readLine()) != null) {
                String text = line.trim();
                if (text.startsWith("Display #")) inside = text.startsWith("Display #" + id + " ");
                else if (inside && text.contains("ActivityRecord") && text.contains(packageName)) found = true;
            }
        }
        dump.waitFor();
        return found;
    }

    private static int clamp(int value) { return Math.max(0, Math.min(10000, value)); }

    private static void position(java.io.DataOutputStream msg, int x, int y) throws IOException {
        msg.writeInt(x);
        msg.writeInt(y);
        msg.writeShort(WIDTH);
        msg.writeShort(HEIGHT);
    }

    /** The phone side ended (scrcpy-server or the app's display went away). */
    boolean streamEnded() {
        synchronized (sinkLock) { return ended; }
    }

    public long length() { return 0; }
    public String type() { return "video/h264"; }
    public InputStream open(long offset) throws IOException { throw new IOException("Live stream"); }

    @Override public void close() {
        if (remote != null) remote.close();
        // Removing the display destroys the app's window, but its player (YouTube etc.) keeps
        // playing in the background on the phone: pause it first.
        try {
            injectKey(127, 0);   // KEYCODE_MEDIA_PAUSE
            injectKey(127, 1);
            Thread.sleep(200);
        } catch (IOException | InterruptedException ignored) {}
        if (blanked) {
            try { setPanel(true); } catch (IOException ignored) {}
        }
        closed = true;
        if (powerKey != null) {
            try { context.unregisterReceiver(powerKey); } catch (IllegalArgumentException ignored) {}
        }
        if (awake != null && awake.isHeld()) awake.release();
        synchronized (sinkLock) { sinkLock.notifyAll(); }
        for (AutoCloseable c : new AutoCloseable[]{control, video, listener}) {
            if (c == null) continue;
            try { c.close(); } catch (Exception ignored) {}
        }
        try {
            if (shellInput != null) {
                // The server exits when its sockets close; make sure, and restore its settings.
                root("pkill -f 'scid=" + scid + "'");
                root("exit");
            }
        } catch (IOException ignored) {}
        if (server != null) server.destroy();
        if (shell != null) shell.destroy();
        if (waker != null) waker.interrupt();
    }
}
