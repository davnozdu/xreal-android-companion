package org.xrealstream;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * USB Tunnel (xreal-xbulk, PROTOCOL.md): TCP streams to the glasses over their raw USB bulk
 * interface instead of the USB network. The glasses expose the interface only when "USB Tunnel"
 * is on in their settings; without it, without permission or on any failure the caller keeps the
 * network path. One link per process; it is reused across sessions while the glasses stay
 * attached and reopened after a drop.
 *
 * Glasses -> phone streams (port 8765) go to this phone's 127.0.0.1:8765 (MediaHttp).
 * Phone -> glasses: connect to 127.0.0.1:{@link #controlPort()} here to reach the glasses' 8764.
 */
final class XBulk {
    private static final String TAG = "XrealStream";
    static final int VID = 0x3318, CLASS = 0xff, SUBCLASS = 0x58, PROTOCOL = 0x01;
    private static final int T_HELLO = 1, T_OPEN = 2, T_DATA = 5, T_CLOSE = 6, T_CREDIT = 7, T_RESET = 8,
            T_PAD = 9, T_PING = 10;
    private static final int HDR = 8, WINDOW = 1 << 20;
    private static final String ACTION_PERMISSION = "org.xrealstream.USB_PERMISSION";

    /**
     * Who owns the glasses' tunnel interface. The interface takes one owner at a time (usbfs
     * claim), so exactly one side must claim it: the cast-cancel root module's daemon or this app.
     */
    static final int MODE_AUTO = 0, MODE_MODULE = 1, MODE_APP = 2;
    static final String PREF_TUNNEL = "tunnel_source";
    static final String[] MODE_LABELS = {"Авто", "Root-модуль", "Приложение"};

    static int mode(Context context) {
        int value = context.getSharedPreferences(StreamService.PREFS, Context.MODE_PRIVATE)
                .getInt(PREF_TUNNEL, MODE_AUTO);
        return value < MODE_AUTO || value > MODE_APP ? MODE_AUTO : value;
    }

    /**
     * Nothing to ask for when the tunnel is not ours: the USB attach handler only exists to
     * get a permission grant, and a disabled component is not started on every attach (no
     * dialog, no wakeup). Re-enabling is the same call with the default state.
     */
    static void applyMode(Context context, boolean daemonPresent) {
        int mode = mode(context);
        // MODE_APP needs the attach handler even with the module installed: the app asks for USB.
        boolean attach = mode == MODE_APP || (mode == MODE_AUTO && !daemonPresent);
        // The root module disables the same component with pm; the app must not turn it back on.
        int state = attach ? PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                : PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
        try {
            context.getPackageManager().setComponentEnabledSetting(
                    new ComponentName(context, UsbAttachActivity.class), state,
                    PackageManager.DONT_KILL_APP);
        } catch (RuntimeException ignored) {
        }
    }

    private static XBulk current;
    private static long permissionAskedFor = -1;

    private final UsbDeviceConnection conn;
    private final UsbInterface intf;
    private final UsbEndpoint out, in;
    private volatile int xferMax;
    private static final int READ_MAX = 16 * 1024;   // a multiple of 512; larger reads failed on a OnePlus
    private final Map<Integer, Stream> streams = new ConcurrentHashMap<>();
    private final Object writeLock = new Object();
    private final Object helloLock = new Object();
    private volatile boolean dead, linked;
    private volatile long lastRx, lastTx;
    private volatile int peerWindow = 256 * 1024;
    private int nextSid = 0x8001;
    private ServerSocket control, files;
    private final String deviceName;

    /** A working link to the glasses' tunnel, or null (use the USB network). Never blocks > ~1.5 s. */
    static synchronized XBulk link(Context context) {
        if (current != null && !current.dead) return current;
        current = null;
        if (mode(context) == MODE_MODULE) {
            // The root module's daemon owns the interface; claiming it here would only make the
            // two fight for it (usbfs gives it to one, the other sees EBUSY and the link drops).
            Log.i(TAG, "USB tunnel: the root module owns it, the app keeps off USB");
            return null;
        }
        UsbManager usb = context.getSystemService(UsbManager.class);
        if (usb == null) return null;
        for (UsbDevice device : usb.getDeviceList().values()) {
            if (device.getVendorId() != VID) continue;
            UsbInterface found = null;
            for (int i = 0; i < device.getInterfaceCount(); i++) {
                UsbInterface f = device.getInterface(i);
                if (f.getInterfaceClass() == CLASS && f.getInterfaceSubclass() == SUBCLASS
                        && f.getInterfaceProtocol() == PROTOCOL) found = f;
            }
            if (found == null) continue;
            if (!usb.hasPermission(device)) {
                // Ask once per attach; this session goes over the network meanwhile.
                if (permissionAskedFor != device.getDeviceId()) {
                    permissionAskedFor = device.getDeviceId();
                    Intent intent = new Intent(ACTION_PERMISSION).setPackage(context.getPackageName());
                    int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
                    usb.requestPermission(device, PendingIntent.getBroadcast(context, 0, intent, flags));
                    Log.i(TAG, "USB tunnel: asked for permission");
                }
                return null;
            }
            try {
                XBulk x = new XBulk(usb, device, found);
                if (x.handshake()) {
                    current = x;
                    Log.i(TAG, "USB tunnel: linked, control port " + x.controlPort());
                    return x;
                }
                Log.i(TAG, "USB tunnel: no HELLO from the glasses");
                x.close();
            } catch (IOException | RuntimeException e) {
                Log.i(TAG, "USB tunnel: " + e);
            }
        }
        return null;
    }

    private XBulk(UsbManager usb, UsbDevice device, UsbInterface f) throws IOException {
        deviceName = device.getDeviceName();
        UsbEndpoint o = null, i = null;
        for (int k = 0; k < f.getEndpointCount(); k++) {
            UsbEndpoint e = f.getEndpoint(k);
            if (e.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
            if (e.getDirection() == UsbConstants.USB_DIR_OUT) o = e; else i = e;
        }
        if (o == null || i == null) throw new IOException("no bulk endpoints");
        UsbDeviceConnection c = usb.openDevice(device);
        if (c == null) throw new IOException("openDevice failed");
        if (!c.claimInterface(f, true)) {
            c.close();
            throw new IOException("claimInterface failed");
        }
        conn = c;
        intf = f;
        out = o;
        in = i;
        // Before Android 9 a single bulk transfer is capped at 16 KB.
        xferMax = Build.VERSION.SDK_INT >= 28 ? 256 * 1024 : 16 * 1024;
        Thread r = new Thread(this::reader, "xbulk-rx");
        r.setDaemon(true);
        r.start();
    }

    private boolean handshake() throws IOException {
        ByteBuffer h = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(1).putInt(WINDOW);
        send(T_HELLO, 0, h.array(), 0, 8);
        synchronized (helloLock) {
            long until = SystemClock.elapsedRealtime() + 1000;
            while (!linked && !dead) {
                long left = until - SystemClock.elapsedRealtime();
                if (left <= 0) break;
                try { helloLock.wait(left); } catch (InterruptedException e) { return false; }
            }
        }
        if (!linked) return false;
        control = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
        files = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
        forward(control, 8764);
        forward(files, GlassFiles.PORT);
        Thread p = new Thread(this::keepalive, "xbulk-ping");
        p.setDaemon(true);
        p.start();
        return true;
    }

    int controlPort() { return control.getLocalPort(); }

    /** The glasses' web portal (needs a tunnel daemon there that lets the phone open 8080). */
    int filesPort() { return files.getLocalPort(); }

    private void forward(ServerSocket from, int glassesPort) {
        Thread a = new Thread(() -> accept(from, glassesPort), "xbulk-" + glassesPort);
        a.setDaemon(true);
        a.start();
    }

    /** The link this app already holds, without trying to make one. */
    static synchronized XBulk currentLink() { return current != null && !current.dead ? current : null; }

    boolean alive() { return !dead; }

    /** The launcher opens its tunnel listener up to ~1 s after the session starts: wait for it. */
    boolean waitForLauncher(long timeoutMs) {
        return !dead && launcherAnswers(controlPort(), timeoutMs);
    }

    /** Port of the rooted phone's xbulk-phone daemon (cast-cancel module), which owns the USB
     *  interface when installed; it forwards here to the glasses' launcher. */
    static final int DAEMON_CONTROL_PORT = 18764;

    /** True when 127.0.0.1:port leads to a listening launcher on the glasses. A refused local
     *  connect (no daemon) returns at once. */
    /** 127.0.0.1, not InetAddress.getLoopbackAddress(): that is ::1 on Android, and the
     *  daemon listens on IPv4 only. */
    static final InetAddress LOOPBACK4 = loopback4();

    private static InetAddress loopback4() {
        try { return InetAddress.getByAddress("localhost", new byte[]{127, 0, 0, 1}); }
        catch (java.net.UnknownHostException e) { return InetAddress.getLoopbackAddress(); }
    }

    /** Set by launcherAnswers(DAEMON_CONTROL_PORT) and daemonRunning(): the rooted phone's daemon
     *  is installed and running (it owns the glasses' USB interface), whether or not it is linked
     *  now. What the app needs to know before it even thinks about claiming USB itself. */
    static volatile boolean daemonPresent;

    /**
     * True when something listens on the daemon's local control port. This is a bind probe, not a
     * connection: the daemon binds 127.0.0.1:18764 at start (before any glasses), so a successful
     * bind means nobody is there and costs no packets — connecting instead would make the daemon
     * open a stream to the glasses' launcher just to answer "I exist".
     */
    static boolean daemonRunning() {
        boolean running;
        try (ServerSocket probe = new ServerSocket()) {
            probe.setReuseAddress(true);
            probe.bind(new InetSocketAddress(LOOPBACK4, DAEMON_CONTROL_PORT), 1);
            running = false;
        } catch (IOException e) {
            running = true;
        }
        daemonPresent = running;
        return running;
    }

    static boolean launcherAnswers(int port, long timeoutMs) {
        long until = SystemClock.elapsedRealtime() + timeoutMs;
        if (port == DAEMON_CONTROL_PORT) daemonPresent = false;
        while (SystemClock.elapsedRealtime() < until) {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(LOOPBACK4, port), 500);
                if (port == DAEMON_CONTROL_PORT) daemonPresent = true;
                s.setSoTimeout(300);
                // Refused on the glasses = RESET = EOF here. Accepted = the launcher waits for a line.
                if (s.getInputStream().read() < 0) {
                    SystemClock.sleep(150);
                    continue;
                }
                return true;
            } catch (SocketTimeoutException e) {
                return true;
            } catch (java.net.ConnectException e) {
                return false;   // nothing listens here
            } catch (java.net.SocketException e) {
                // the daemon resets at once while the glasses have no tunnel session
                if (String.valueOf(e.getMessage()).toLowerCase(java.util.Locale.ROOT).contains("reset")) return false;
                SystemClock.sleep(150);
            } catch (IOException e) {
                SystemClock.sleep(150);
            }
        }
        return false;
    }

    synchronized void close() {
        if (dead) return;
        dead = true;
        for (Stream s : streams.values()) s.kill();
        streams.clear();
        try { if (control != null) control.close(); } catch (IOException ignored) {}
        try { if (files != null) files.close(); } catch (IOException ignored) {}
        try { conn.releaseInterface(intf); } catch (RuntimeException ignored) {}
        conn.close();
        synchronized (helloLock) { helloLock.notifyAll(); }
        Log.i(TAG, "USB tunnel: closed (" + deviceName + ")");
    }

    // ---- framing ----

    private void send(int type, int sid, byte[] pay, int off, int len) throws IOException {
        int total = HDR + len;
        boolean pad = total % 512 == 0;
        byte[] buf = new byte[total + (pad ? HDR + 1 : 0)];
        ByteBuffer b = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
        b.put((byte) type).put((byte) 0).putShort((short) sid).putInt(len);
        if (len > 0) b.put(pay, off, len);
        if (pad) b.put((byte) T_PAD).put((byte) 0).putShort((short) 0).putInt(1).put((byte) 0);
        synchronized (writeLock) {
            if (dead) throw new IOException("tunnel closed");
            for (int pos = 0; pos < buf.length; ) {
                int n = Math.min(xferMax, buf.length - pos);
                int w = conn.bulkTransfer(out, buf, pos, n, 5000);
                if (w <= 0 && xferMax > READ_MAX) {
                    // Some kernels refuse large usbfs transfers: fall back to 16 KB pieces.
                    xferMax = READ_MAX;
                    Log.i(TAG, "USB tunnel: large writes refused, using 16 KB");
                    continue;
                }
                if (w <= 0) {
                    close();
                    throw new IOException("USB write failed");
                }
                pos += w;
            }
            lastTx = SystemClock.elapsedRealtime();
        }
    }

    private void sendQuiet(int type, int sid, byte[] pay) {
        try { send(type, sid, pay, 0, pay == null ? 0 : pay.length); } catch (IOException ignored) {}
    }

    private static byte[] u32(int v) {
        return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array();
    }

    private void reader() {
        byte[] rb = new byte[256 * 1024];
        byte[] acc = new byte[HDR + WINDOW + rb.length];
        int have = 0;
        while (!dead) {
            int n = conn.bulkTransfer(in, rb, READ_MAX, 1000);
            if (n < 0) {
                // timeout or error: PINGs arrive every second, so a long silence is handled below
                if (SystemClock.elapsedRealtime() - lastRx > 3000 && linked) {
                    Log.i(TAG, "USB tunnel: glasses silent for 3 s");
                    close();
                }
                continue;
            }
            if (have + n > acc.length) { close(); return; }
            System.arraycopy(rb, 0, acc, have, n);
            have += n;
            int off = 0;
            while (have - off >= HDR) {
                ByteBuffer b = ByteBuffer.wrap(acc, off, HDR).order(ByteOrder.LITTLE_ENDIAN);
                int type = b.get() & 0xff;
                b.get();
                int sid = b.getShort() & 0xffff;
                int len = b.getInt();
                if (len < 0 || len > WINDOW) { close(); return; }
                if (have - off < HDR + len) break;
                handle(type, sid, acc, off + HDR, len);
                off += HDR + len;
            }
            if (off > 0) {
                System.arraycopy(acc, off, acc, 0, have - off);
                have -= off;
            }
        }
    }

    private void handle(int type, int sid, byte[] buf, int off, int len) {
        lastRx = SystemClock.elapsedRealtime();
        ByteBuffer p = ByteBuffer.wrap(buf, off, len).order(ByteOrder.LITTLE_ENDIAN);
        if (type == T_HELLO) {
            if (len >= 8 && p.getInt() == 1) {
                peerWindow = p.getInt();
                synchronized (helloLock) {
                    linked = true;
                    helloLock.notifyAll();
                }
            }
            return;
        }
        if (!linked) return;  // anything before our HELLO answer belongs to an older session
        Stream s = streams.get(sid);
        switch (type) {
            case T_OPEN:
                openFromGlasses(sid, len >= 2 ? p.getShort() & 0xffff : 0);
                break;
            case T_DATA:
                if (s == null) { sendQuiet(T_RESET, sid, null); break; }
                try {
                    s.socket.getOutputStream().write(buf, off, len);
                    send(T_CREDIT, sid, u32(len), 0, 4);
                } catch (IOException e) {
                    sendQuiet(T_RESET, sid, null);
                    s.kill();
                }
                break;
            case T_CLOSE:
                if (s != null) s.peerClosed();
                break;
            case T_CREDIT:
                if (s != null && len >= 4) s.addCredit(p.getInt());
                break;
            case T_RESET:
                if (s != null) s.kill();
                break;
            default:
                break;
        }
    }

    private void openFromGlasses(int sid, int port) {
        if (port != MediaHttp.PORT || (sid & 0x8000) != 0) { sendQuiet(T_RESET, sid, null); return; }
        // Connect right here on the reader thread: the glasses send the player's request
        // right behind OPEN, and it must find the stream registered. A loopback connect to a
        // listening (or absent) server completes or fails at once.
        try {
            Socket c = new Socket();
            c.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 500);
            new Stream(sid, c).start();
        } catch (IOException e) {
            sendQuiet(T_RESET, sid, null);
        }
    }

    private void accept(ServerSocket from, int glassesPort) {
        while (!dead) {
            Socket c;
            try { c = from.accept(); } catch (IOException e) { return; }
            int sid;
            synchronized (this) {
                sid = nextSid;
                nextSid = nextSid >= 0xffff ? 0x8001 : nextSid + 1;
            }
            try {
                Stream s = new Stream(sid, c);
                ByteBuffer port = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort((short) glassesPort);
                send(T_OPEN, sid, port.array(), 0, 2);
                s.start();
            } catch (IOException e) {
                try { c.close(); } catch (IOException ignored) {}
            }
        }
    }

    private void keepalive() {
        while (!dead) {
            SystemClock.sleep(500);
            if (SystemClock.elapsedRealtime() - lastTx >= 1000) sendQuiet(T_PING, 0, null);
        }
    }

    /** One TCP connection carried by the tunnel; pumps socket -> DATA within the peer's window. */
    private final class Stream {
        final int sid;
        final Socket socket;
        private int credit = peerWindow;
        private boolean gone, sentClose, gotClose;

        Stream(int sid, Socket socket) throws IOException {
            this.sid = sid;
            this.socket = socket;
            socket.setTcpNoDelay(true);
            streams.put(sid, this);
        }

        void start() {
            Thread t = new Thread(this::pump, "xbulk-" + Integer.toHexString(sid));
            t.setDaemon(true);
            t.start();
        }

        synchronized void addCredit(int n) {
            credit += n;
            notifyAll();
        }

        private void pump() {
            byte[] buf = new byte[256 * 1024 - 64];
            try {
                InputStream input = socket.getInputStream();
                while (true) {
                    int n;
                    synchronized (this) {
                        while (credit <= 0 && !gone) wait();
                        if (gone) return;
                        n = Math.min(credit, buf.length);
                    }
                    int r = input.read(buf, 0, n);
                    if (r < 0) {
                        send(T_CLOSE, sid, null, 0, 0);
                        synchronized (this) { sentClose = true; }
                        maybeDone();
                        return;
                    }
                    synchronized (this) { credit -= r; }
                    send(T_DATA, sid, buf, 0, r);
                }
            } catch (IOException | InterruptedException e) {
                if (!gone) {
                    sendQuiet(T_RESET, sid, null);
                    kill();
                }
            }
        }

        void peerClosed() {
            try { socket.shutdownOutput(); } catch (IOException ignored) {}
            synchronized (this) { gotClose = true; }
            maybeDone();
        }

        private void maybeDone() {
            boolean done;
            synchronized (this) { done = sentClose && gotClose; }
            if (done) kill();
        }

        void kill() {
            synchronized (this) {
                gone = true;
                notifyAll();
            }
            streams.remove(sid, this);
            try { socket.close(); } catch (IOException ignored) {}
        }
    }
}
