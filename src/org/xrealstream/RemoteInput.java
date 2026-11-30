package org.xrealstream;

import android.content.Context;
import android.media.AudioManager;
import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * Bluetooth remotes and gamepads for a mirrored app, bypassing Android's own input routing:
 * InputGrabber (root) grabs the devices and reports raw evdev events; this maps them to key
 * events on the glasses' virtual display. Volume keys change the phone's volume.
 */
final class RemoteInput {
    interface Keys { void key(int keycode, int action) throws IOException; }

    static final String MODE = "app_remote";   // 1 = Bluetooth remotes/gamepads, 0 = off
    private static final String TAG = "XrealRemote";
    private static final int EV_KEY = 1, EV_ABS = 3;
    private static final Map<Integer, Integer> KEYS = new HashMap<>();
    static {
        int[][] map = {
            {103, 19}, {108, 20}, {105, 21}, {106, 22},          // arrows -> DPAD
            {28, 23}, {96, 23}, {352, 23}, {353, 23},           // ENTER, KPENTER, OK, SELECT -> center
            {1, 4}, {158, 4}, {14, 67},                         // ESC, BACK -> back; BACKSPACE -> del
            {172, 3}, {102, 3}, {139, 82}, {127, 82},           // HOMEPAGE, HOME -> home; MENU, COMPOSE
            {164, 85}, {57, 85}, {207, 126}, {119, 127}, {201, 127}, {166, 86},   // play/pause/stop
            {163, 87}, {165, 88}, {168, 89}, {208, 90},         // next, previous, rewind, forward
            {304, 23}, {305, 4}, {307, 85}, {308, 82},          // gamepad A, B, X, Y
            {310, 89}, {311, 90}, {314, 4}, {315, 85}, {316, 3}, {317, 23},
            {544, 19}, {545, 20}, {546, 21}, {547, 22},         // BTN_DPAD_*
        };
        for (int[] pair : map) KEYS.put(pair[0], pair[1]);
    }

    private final Context context;
    private final Keys keys;
    private Process process;
    private Thread reader, repeater;
    private volatile boolean closed;
    /** The key held down (D-pad style keys repeat while held), 0 = none */
    private volatile int held;
    private volatile long heldSince;
    private final Map<String, Integer> axisCenter = new HashMap<>(), axisSpan = new HashMap<>();
    private final Map<String, Integer> axisKey = new HashMap<>();

    RemoteInput(Context context, Keys keys) {
        this.context = context;
        this.keys = keys;
    }

    static boolean enabled(Context context) {
        return context.getSharedPreferences(StreamService.PREFS, Context.MODE_PRIVATE).getInt(MODE, 1) == 1;
    }

    void start() throws IOException {
        String apk = context.getApplicationInfo().sourceDir;
        process = new ProcessBuilder("su", "-c",
                "CLASSPATH='" + apk + "' exec app_process /system/bin org.xrealstream.InputGrabber").start();
        reader = new Thread(this::read, "xreal-remote");
        reader.setDaemon(true);
        reader.start();
        repeater = new Thread(this::repeat, "xreal-remote-repeat");
        repeater.setDaemon(true);
        repeater.start();
    }

    private void read() {
        try (BufferedReader lines = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while (!closed && (line = lines.readLine()) != null) {
                if (!line.startsWith("E ")) {
                    AppMirror.log("remote: " + line);
                    continue;
                }
                String[] f = line.split(" ");
                if (f.length != 5) continue;
                event(f[1], Integer.parseInt(f[2]), Integer.parseInt(f[3]), Integer.parseInt(f[4]));
            }
        } catch (IOException | NumberFormatException e) {
            if (!closed) AppMirror.log("remote input stopped: " + e);
        }
    }

    private void event(String device, int type, int code, int value) throws IOException {
        if (type == EV_KEY) {
            if (code == 115 || code == 114 || code == 113) {   // VOLUMEUP, VOLUMEDOWN, MUTE
                if (value != 0) volume(code);
                return;
            }
            Integer keycode = KEYS.get(code);
            if (keycode == null || value == 2) return;          // our own repeat replaces autorepeat
            press(keycode, value != 0);
        } else if (type == EV_ABS) {
            if (code == 16 || code == 17) {                      // HAT0X / HAT0Y: d-pad
                int key = code == 16 ? (value < 0 ? 21 : 22) : (value < 0 ? 19 : 20);
                stick(device + ":" + code, value == 0 ? 0 : key);
            } else if (code == 0 || code == 1) {                 // left stick -> d-pad
                String id = device + ":" + code;
                Integer center = axisCenter.get(id);
                if (center == null) { axisCenter.put(id, value); axisSpan.put(id, 0); return; }
                int span = Math.max(axisSpan.get(id), Math.abs(value - center));
                axisSpan.put(id, span);
                if (span < 100) return;                          // range not known yet
                double deflection = (value - center) / (double) span;
                int key = Math.abs(deflection) < 0.55 ? 0 : code == 0 ? (deflection < 0 ? 21 : 22)
                        : (deflection < 0 ? 19 : 20);
                stick(id, key);
            }
        }
    }

    private void stick(String axis, int key) throws IOException {
        Integer previous = axisKey.get(axis);
        if (previous != null && previous == key) return;
        axisKey.put(axis, key);
        if (previous != null && previous != 0) press(previous, false);
        if (key != 0) press(key, true);
    }

    private void press(int keycode, boolean down) throws IOException {
        keys.key(keycode, down ? 0 : 1);
        boolean repeats = keycode >= 19 && keycode <= 22 || keycode == 89 || keycode == 90;
        if (down && repeats) { held = keycode; heldSince = System.currentTimeMillis(); }
        else if (!down && held == keycode) held = 0;
    }

    private void repeat() {
        while (!closed) {
            try {
                Thread.sleep(110);
                int key = held;
                if (key != 0 && System.currentTimeMillis() - heldSince > 400) keys.key(key, 0);
            } catch (InterruptedException e) {
                return;
            } catch (IOException ignored) {
            }
        }
    }

    private void volume(int code) {
        AudioManager audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (audio == null) return;
        int direction = code == 115 ? AudioManager.ADJUST_RAISE : code == 114 ? AudioManager.ADJUST_LOWER
                : AudioManager.ADJUST_TOGGLE_MUTE;
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI);
    }

    void close() {
        closed = true;
        if (repeater != null) repeater.interrupt();
        if (process != null) {
            try { process.getOutputStream().close(); } catch (IOException ignored) {}   // grabber exits
            process.destroy();
        }
    }
}
