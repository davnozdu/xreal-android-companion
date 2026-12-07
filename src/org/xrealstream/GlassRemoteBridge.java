package org.xrealstream;

import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.input.InputManager;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.provider.Settings;
import android.view.InputDevice;
import android.view.KeyEvent;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Rootless Bluetooth/HID remote forwarder from Android to XREAL One Pro glasses.
 * Sends 8-byte UDP packets ("XRC1" + code + value) to xreal_rc_glass (169.254.1.1:8769),
 * which injects them into /dev/input/event0 so the remote works globally in Files, Plex,
 * YouTube, IPTV, Torsher, Launcher, and xreal_miniplay.
 */
public final class GlassRemoteBridge {
    public static final String PREF_DEVICE = "bt_remote_device";      // "" = off, "*" = all external, or device name prefix
    public static final String PREF_SEEK_STEP = "bt_remote_seek_step"; // 10, 30, 60 seconds
    public static final String PREF_USE_ROOT = "bt_remote_use_root";   // true = run bundled root daemon (works with screen OFF)
    public static final String ALL_EXTERNAL = "*";
    public static final int[] SEEK_CHOICES = {
            10, 15, 20, 30, 45,
            60, 90, 120, 180, 240, 300,
            420, 600, 900, 1200
    };

    public static String formatSeekStep(int sec) {
        if (sec < 60) return sec + " с";
        int m = sec / 60, s = sec % 60;
        return s == 0 ? (m + " мин") : (m + " мин " + s + " с");
    }

    private static final String GLASS_IP = "169.254.1.1";
    private static final int RC_PORT = 8769;
    private static final int RC_MAGIC = 0x58524331; // "XRC1"

    private static final int GLASS_KEY_UP = 103;
    private static final int GLASS_KEY_DOWN = 108;
    private static final int GLASS_KEY_MODE = 373;
    private static final int GLASS_KEY_ALT = 431;
    private static final int RC_MACRO_2X_ALT = 0xFF01;
    private static final int RC_MACRO_4X_X = 0xFF02;
    private static final int RC_MACRO_SEEK_FWD = 0xFF03;
    private static final int RC_MACRO_SEEK_BACK = 0xFF04;
    private static final int RC_DPAD_UP = 0xFF05;
    private static final int RC_DPAD_DOWN = 0xFF06;
    private static final int RC_CMD_SET_SEEK_STEP = 0xFF10;

    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static DatagramSocket sharedSocket;
    private static InetAddress glassAddr;

    private static Context appCtx;

    private GlassRemoteBridge() {}

    public static String selectedDevice(Context ctx) {
        return ctx.getSharedPreferences(StreamService.PREFS, Context.MODE_PRIVATE)
                .getString(PREF_DEVICE, "");
    }

    public static void setSelectedDevice(Context ctx, String name) {
        if (ctx != null) appCtx = ctx.getApplicationContext();
        ctx.getSharedPreferences(StreamService.PREFS, Context.MODE_PRIVATE).edit()
                .putString(PREF_DEVICE, name == null ? "" : name).apply();
        if (name != null && !name.isEmpty()) {
            sendSeekStep(seekStep(ctx));
        }
        syncRootDaemon(ctx);
    }

    public static boolean useRoot(Context ctx) {
        return ctx.getSharedPreferences(StreamService.PREFS, Context.MODE_PRIVATE)
                .getBoolean(PREF_USE_ROOT, false);
    }

    public static void setUseRoot(Context ctx, boolean enabled) {
        ctx.getSharedPreferences(StreamService.PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(PREF_USE_ROOT, enabled).apply();
        syncRootDaemon(ctx);
    }

    /** Starts or stops the bundled root xreal_rc_phone daemon (works even with phone screen OFF). */
    public static void syncRootDaemon(Context ctx) {
        final Context app = ctx.getApplicationContext();
        final boolean rootOn = useRoot(app);
        final String dev = selectedDevice(app);
        IO.execute(() -> {
            try {
                if (!rootOn || dev.isEmpty()) {
                    runSu("killall xreal_rc_phone 2>/dev/null || true");
                    return;
                }
                File bin = new File(app.getFilesDir(), "xreal_rc_phone");
                try (InputStream in = app.getAssets().open("xreal_rc_phone");
                     FileOutputStream out = new FileOutputStream(bin)) {
                    byte[] buf = new byte[16384];
                    int r;
                    while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
                }
                String match = ALL_EXTERNAL.equals(dev) ? "" : dev.replace("'", "");
                String cmd = "chmod 755 '" + bin.getAbsolutePath() + "'; "
                        + "killall xreal_rc_phone 2>/dev/null || true; "
                        + "nohup '" + bin.getAbsolutePath() + "' --match '" + match
                        + "' --ip " + GLASS_IP + " --port " + RC_PORT
                        + " >/dev/null 2>&1 </dev/null &";
                runSu(cmd);
            } catch (Throwable ignored) {}
        });
    }

    private static void runSu(String cmd) {
        try {
            Process p = new ProcessBuilder("su", "-c", cmd).start();
            p.waitFor();
        } catch (Throwable ignored) {}
    }

    public static int seekStep(Context ctx) {
        return ctx.getSharedPreferences(StreamService.PREFS, Context.MODE_PRIVATE)
                .getInt(PREF_SEEK_STEP, 10);
    }

    public static void setSeekStep(Context ctx, int seconds) {
        if (ctx != null) appCtx = ctx.getApplicationContext();
        ctx.getSharedPreferences(StreamService.PREFS, Context.MODE_PRIVATE).edit()
                .putInt(PREF_SEEK_STEP, seconds).apply();
        sendSeekStep(seconds);
    }

    public static void sendSeekStep(int seconds) {
        sendPacket(RC_CMD_SET_SEEK_STEP, seconds);
    }

    /** Normalize names like "Xiaomi RC Consumer Control" / "Xiaomi RC Keyboard" -> "Xiaomi RC". */
    public static String normalizeDeviceName(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        String[] suffixes = {" Consumer Control", " Keyboard", " System Control", " Mouse"};
        for (String suf : suffixes) {
            if (s.length() > suf.length() && s.toLowerCase(Locale.ROOT).endsWith(suf.toLowerCase(Locale.ROOT))) {
                return s.substring(0, s.length() - suf.length()).trim();
            }
        }
        return s;
    }

    /** Lists connected external HID/Bluetooth key devices without needing Bluetooth runtime permissions. */
    public static List<String> listExternalInputDevices(Context ctx) {
        Set<String> names = new LinkedHashSet<>();
        InputManager im = (InputManager) ctx.getSystemService(Context.INPUT_SERVICE);
        if (im != null) {
            for (int id : im.getInputDeviceIds()) {
                InputDevice dev = im.getInputDevice(id);
                if (dev == null || dev.isVirtual()) continue;
                int src = dev.getSources();
                boolean hasKeys = (src & InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD
                        || (src & InputDevice.SOURCE_DPAD) == InputDevice.SOURCE_DPAD
                        || (src & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD;
                if (!hasKeys) continue;
                String raw = dev.getName();
                if (raw == null || raw.isEmpty()) continue;
                String low = raw.toLowerCase(Locale.ROOT);
                // Skip built-in phone keys and the glasses' own USB HID
                if (low.contains("gpio") || low.contains("pmic") || low.contains("touchpanel")
                        || low.contains("uinput") || low.contains("xreal") || low.contains("headset")
                        || low.contains("button jack") || low.contains("fp_input")) continue;
                names.add(normalizeDeviceName(raw));
            }
        }
        return new ArrayList<>(names);
    }

    public static boolean isAccessibilityEnabled(Context ctx) {
        try {
            int enabled = Settings.Secure.getInt(ctx.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 0);
            if (enabled != 1) return false;
            String services = Settings.Secure.getString(ctx.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (services == null) return false;
            String target = ctx.getPackageName() + "/" + RemoteAccessibilityService.class.getName();
            String shortTarget = ctx.getPackageName() + "/.RemoteAccessibilityService";
            return services.contains(target) || services.contains(shortTarget);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Returns true if the event matched the selected Bluetooth remote and was forwarded to the glasses. */
    public static boolean handleKeyEvent(Context ctx, KeyEvent event) {
        if (ctx != null) appCtx = ctx.getApplicationContext();
        if (event == null) return false;
        String filter = selectedDevice(ctx);
        if (filter.isEmpty()) return false;

        InputDevice dev = event.getDevice();
        if (dev == null || dev.isVirtual()) return false;
        String rawName = dev.getName();
        if (rawName == null) return false;
        String low = rawName.toLowerCase(Locale.ROOT);
        if (low.contains("gpio") || low.contains("pmic") || low.contains("xreal")) return false;

        if (!ALL_EXTERNAL.equals(filter)) {
            if (!low.contains(filter.toLowerCase(Locale.ROOT))) return false;
        }

        int mapped = mapKeyCode(event.getKeyCode());
        if (mapped == 0) return false;

        int action = event.getAction();
        int value;
        if (action == KeyEvent.ACTION_DOWN) {
            value = event.getRepeatCount() > 0 ? 2 : 1;
        } else if (action == KeyEvent.ACTION_UP) {
            value = 0;
        } else {
            return true;
        }

        // Macros fire only on initial press (or repeat for seek)
        if ((mapped == RC_MACRO_2X_ALT || mapped == RC_MACRO_4X_X) && value != 1) {
            return true;
        }
        if ((mapped == RC_MACRO_SEEK_FWD || mapped == RC_MACRO_SEEK_BACK) && value == 0) {
            // Still send UP when not in player (for menus), xreal_rc_glass ignores UP during player seek
            sendPacket(mapped, 0);
            return true;
        }
        sendPacket(mapped, value);
        return true;
    }

    private static int mapKeyCode(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_VOLUME_UP:
                return GLASS_KEY_UP;

            case KeyEvent.KEYCODE_VOLUME_DOWN:
                return GLASS_KEY_DOWN;

            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_PAGE_UP:
                return RC_DPAD_UP;

            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_PAGE_DOWN:
                return RC_DPAD_DOWN;

            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
            case KeyEvent.KEYCODE_MEDIA_NEXT:
                return RC_MACRO_SEEK_FWD;

            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                return RC_MACRO_SEEK_BACK;

            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
            case KeyEvent.KEYCODE_SPACE:
                return GLASS_KEY_MODE;

            case KeyEvent.KEYCODE_BACK:
            case KeyEvent.KEYCODE_ESCAPE:
            case KeyEvent.KEYCODE_MEDIA_STOP:
                return GLASS_KEY_ALT;

            case KeyEvent.KEYCODE_MENU:
            case KeyEvent.KEYCODE_INFO:
            case KeyEvent.KEYCODE_SEARCH:
            case KeyEvent.KEYCODE_SETTINGS:
                return RC_MACRO_2X_ALT;

            case KeyEvent.KEYCODE_HOME:
                return RC_MACRO_4X_X;

            default:
                return 0;
        }
    }

    private static void bindToGlassNetwork(DatagramSocket sock) {
        if (appCtx == null) return;
        try {
            ConnectivityManager cm = (ConnectivityManager) appCtx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            for (Network net : cm.getAllNetworks()) {
                LinkProperties lp = cm.getLinkProperties(net);
                if (lp == null) continue;
                for (LinkAddress la : lp.getLinkAddresses()) {
                    InetAddress a = la.getAddress();
                    if (a != null && a.getHostAddress() != null && a.getHostAddress().startsWith("169.254.")) {
                        net.bindSocket(sock);
                        return;
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void sendPacket(int code, int value) {
        IO.execute(() -> {
            try {
                if (sharedSocket == null || sharedSocket.isClosed()) {
                    sharedSocket = new DatagramSocket();
                    bindToGlassNetwork(sharedSocket);
                }
                if (glassAddr == null) {
                    glassAddr = InetAddress.getByName(GLASS_IP);
                }
                byte[] buf = ByteBuffer.allocate(8)
                        .putInt(RC_MAGIC)
                        .putShort((short) (code & 0xFFFF))
                        .putShort((short) (value & 0xFFFF))
                        .array();
                try {
                    sharedSocket.send(new DatagramPacket(buf, buf.length, glassAddr, RC_PORT));
                } catch (Throwable retry) {
                    bindToGlassNetwork(sharedSocket);
                    sharedSocket.send(new DatagramPacket(buf, buf.length, glassAddr, RC_PORT));
                }
            } catch (Throwable ignored) {}
        });
    }
}
