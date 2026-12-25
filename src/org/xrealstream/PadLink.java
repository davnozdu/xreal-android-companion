package org.xrealstream;

import android.content.Context;
import android.net.Network;
import android.os.SystemClock;
import android.util.Log;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketAddress;
import java.util.Arrays;

/**
 * Gamepads of the phone for games on the glasses. The glasses say "XPADHELLO" once a second to UDP
 * 27197 (through the USB tunnel or the USB network); the answers are {@link PadPacket}s, sent on
 * every change and repeated while something is held, so that a lost packet does no harm.
 */
final class PadLink implements AutoCloseable {
    static final int PORT = 27197, PLAYERS = 2;
    private static final int REPEAT_MS = 50, LAST_REPEATS = 3;

    private final Context context;
    private final DatagramSocket socket;
    private final byte[][] packets = new byte[PLAYERS][];
    private final int[] left = new int[PLAYERS];
    private boolean dirty;
    private volatile SocketAddress peer;
    private volatile long heard;
    private volatile boolean closed;

    PadLink(Context context) throws IOException {
        this.context = context.getApplicationContext();
        socket = new DatagramSocket(null);
        socket.setReuseAddress(true);
        socket.bind(new InetSocketAddress(PORT));
        start(this::listen, "pad-listen");
        start(this::send, "pad-send");
    }

    private static void start(Runnable work, String name) {
        Thread t = new Thread(work, name);
        t.setDaemon(true);
        t.start();
    }

    boolean linked() { return heard != 0 && SystemClock.elapsedRealtime() - heard < 3000; }

    synchronized void set(int player, byte[] packet) {
        if (Arrays.equals(packet, packets[player])) return;
        if (packets[player] == null && PadPacket.idle(packet)) return;   // this player has not touched anything yet
        packets[player] = packet;
        left[player] = LAST_REPEATS;
        dirty = true;
        notifyAll();
    }

    private void send() {
        while (true) {
            byte[][] now = new byte[PLAYERS][];
            synchronized (this) {
                boolean held = false;
                for (int i = 0; i < PLAYERS; i++)
                    held |= packets[i] != null && (left[i] > 0 || !PadPacket.idle(packets[i]));
                try {
                    if (!dirty && !closed) { if (held) wait(REPEAT_MS); else wait(); }
                } catch (InterruptedException e) { return; }
                if (closed) return;
                dirty = false;
                for (int i = 0; i < PLAYERS; i++) {
                    if (packets[i] == null || (left[i] <= 0 && PadPacket.idle(packets[i]))) continue;
                    now[i] = packets[i];
                    left[i]--;
                }
            }
            SocketAddress to = peer;
            for (byte[] p : now) {
                if (p == null || to == null) continue;
                try { socket.send(new DatagramPacket(p, p.length, to)); } catch (IOException ignored) {}
            }
        }
    }

    private void listen() {
        byte[] buffer = new byte[64];
        DatagramPacket p = new DatagramPacket(buffer, buffer.length);
        SocketAddress bound = null;
        while (!closed) {
            try {
                p.setLength(buffer.length);
                socket.receive(p);
            } catch (IOException e) {
                if (!closed) SystemClock.sleep(200);
                continue;
            }
            if (p.getLength() != 9 || buffer[0] != 'X' || buffer[4] != 'H' || !near(p.getAddress())) continue;
            SocketAddress from = p.getSocketAddress();
            if (p.getAddress().isLinkLocalAddress() && !from.equals(bound)) {
                // Android sends an app's 169.254.* packets over Wi-Fi unless told otherwise
                try {
                    Network usb = GlassFiles.usbNetwork(context);
                    if (usb != null) usb.bindSocket(socket);
                    bound = from;
                } catch (IOException e) { Log.i("XrealStream", "pad: " + e); }
            }
            peer = from;
            heard = SystemClock.elapsedRealtime();
            answer();
        }
    }

    /** The first player's state, even if idle: the glasses learn that the phone is there and keep their socket. */
    private synchronized void answer() {
        if (packets[0] == null) packets[0] = PadPacket.build(new PadPacket.State(), 0, false);
        left[0] = Math.max(left[0], 1);
        dirty = true;
        notifyAll();
    }

    /** The glasses come from USB or through the tunnel on this phone, never from the Wi-Fi network. */
    private static boolean near(InetAddress a) {
        if (a.isLoopbackAddress() || a.isLinkLocalAddress()) return true;
        try { return NetworkInterface.getByInetAddress(a) != null; } catch (IOException e) { return false; }
    }

    @Override
    public void close() {
        synchronized (this) { closed = true; notifyAll(); }
        socket.close();
    }
}
