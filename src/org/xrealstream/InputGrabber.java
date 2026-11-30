package org.xrealstream;

import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;

/**
 * Root helper, started by AppMirror as
 *   su -c "CLASSPATH=<this apk> app_process /system/bin org.xrealstream.InputGrabber"
 * It watches /proc/bus/input/devices for Bluetooth input devices (remotes, gamepads,
 * keyboards), opens each one, takes it away from Android with EVIOCGRAB, and prints its key
 * and axis events on stdout:
 *   D <id> <name>              device opened
 *   E <id> <type> <code> <value>
 *   X <id>                     device gone
 * The app maps them to key events on the glasses' virtual display. Plain Java with no Android
 * context: app_process runs it without an application.
 */
public final class InputGrabber {
    private static final int EVIOCGRAB = 0x40044590;   // _IOW('E', 0x90, int)
    private static final Map<String, Thread> open = new HashMap<>();
    private static final Object out = new Object();
    private static int nextId;

    public static void main(String[] args) throws Exception {
        // Exit with the app: stdin is the app's pipe, EOF means it closed or died.
        Thread watchdog = new Thread(() -> {
            try { while (System.in.read() != -1) {} } catch (IOException ignored) {}
            System.exit(0);
        });
        watchdog.setDaemon(true);
        watchdog.start();
        while (true) {
            scan();
            Thread.sleep(2000);   // pick up a remote that connects later
        }
    }

    private static void scan() {
        String text;
        try {
            text = new String(Files.readAllBytes(Paths.get("/proc/bus/input/devices")), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return;
        }
        for (String block : text.split("\n\n")) {
            String name = "", handler = null;
            boolean bluetooth = false, keys = false;
            for (String line : block.split("\n")) {
                if (line.startsWith("I:")) bluetooth = line.contains("Bus=0005");
                else if (line.startsWith("N: Name=")) name = line.substring(8).replace("\"", "");
                else if (line.startsWith("B: EV=")) {
                    try { keys = (Long.parseLong(line.substring(6).trim(), 16) & 0x2) != 0; }
                    catch (NumberFormatException ignored) {}
                } else if (line.startsWith("H: Handlers=")) {
                    for (String h : line.substring(12).trim().split(" ")) if (h.startsWith("event")) handler = h;
                }
            }
            if (!bluetooth || !keys || handler == null) continue;
            String path = "/dev/input/" + handler;
            synchronized (open) {
                Thread running = open.get(path);
                if (running != null && running.isAlive()) continue;
                int id = nextId++;
                String label = name;
                Thread reader = new Thread(() -> read(id, path, label), "grab-" + handler);
                reader.setDaemon(true);
                open.put(path, reader);
                reader.start();
            }
        }
    }

    private static void read(int id, String path, String name) {
        try (FileInputStream in = new FileInputStream(path)) {
            boolean grabbed = grab(in.getFD());
            say("D " + id + " " + (grabbed ? "" : "(not grabbed) ") + name);
            byte[] event = new byte[24];   // struct input_event on arm64
            while (fill(in, event)) {
                int type = (event[16] & 0xff) | (event[17] & 0xff) << 8;
                int code = (event[18] & 0xff) | (event[19] & 0xff) << 8;
                int value = (event[20] & 0xff) | (event[21] & 0xff) << 8 | (event[22] & 0xff) << 16 | event[23] << 24;
                if (type == 1 || type == 3) say("E " + id + " " + type + " " + code + " " + value);
            }
        } catch (IOException ignored) {
        } finally {
            say("X " + id);
        }
    }

    private static boolean fill(InputStream in, byte[] buffer) throws IOException {
        int done = 0;
        while (done < buffer.length) {
            int count = in.read(buffer, done, buffer.length - done);
            if (count < 0) return false;
            done += count;
        }
        return true;
    }

    /** ioctl(fd, EVIOCGRAB, nonzero): evdev only checks that the argument is not 0. */
    private static boolean grab(FileDescriptor fd) {
        try {
            Class<?> libcore = Class.forName("libcore.io.Libcore");
            Object os = libcore.getField("os").get(null);
            for (Method method : os.getClass().getMethods()) {
                if (!method.getName().equals("ioctlInt")) continue;
                Class<?>[] types = method.getParameterTypes();
                if (types.length == 2) {
                    method.invoke(os, fd, EVIOCGRAB);
                    return true;
                }
                if (types.length == 3) {
                    Object ref = types[2].getConstructor(int.class).newInstance(1);
                    method.invoke(os, fd, EVIOCGRAB, ref);
                    return true;
                }
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
        return false;
    }

    private static void say(String line) {
        synchronized (out) {
            System.out.println(line);
            System.out.flush();
        }
    }
}
