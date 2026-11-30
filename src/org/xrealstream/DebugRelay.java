package org.xrealstream;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.os.IBinder;
import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * Debug relay: forwards 127.0.0.1:2222 on the phone to the glasses' SSH (169.254.1.1:22)
 * over the USB network, so the glasses can be debugged while they are plugged into the phone.
 *
 * Android routes a non-root process (adb shell included) to 169.254.0.0/16 over Wi-Fi, so the
 * glasses are unreachable from adb directly. This app already binds its sockets to the USB
 * network, and the relay reuses that.
 *
 *   adb shell am start-foreground-service -n org.xrealstream/.DebugRelay
 *   adb forward tcp:2222 tcp:2222
 *   ssh -p 2222 root@127.0.0.1
 *   adb shell am start-foreground-service -n org.xrealstream/.DebugRelay -a stop
 *
 * Only adb can start it (the service requires android.permission.DUMP, which shell holds and
 * apps do not), it listens on loopback only and it stops itself after three hours.
 */
public class DebugRelay extends Service {
    private static final String TAG = "XrealRelay";
    private static final int LOCAL_PORT = 2222;
    private static final long LIFETIME_MS = 3 * 60 * 60 * 1000L;
    private static final byte[] PHONE = {(byte)169, (byte)254, 1, 10};
    private static final byte[] GLASSES = {(byte)169, (byte)254, 1, 1};

    private volatile ServerSocket server;
    private Thread acceptor;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "stop".equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(
                "relay", "Отладка очков", NotificationManager.IMPORTANCE_LOW));
        Notification notification = new Notification.Builder(this, "relay")
                .setSmallIcon(R.drawable.ic_stream)
                .setContentTitle("Отладка очков")
                .setContentText("SSH к очкам на 127.0.0.1:" + LOCAL_PORT)
                .build();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            startForeground(2, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        else startForeground(2, notification);
        if (acceptor == null) {
            acceptor = new Thread(this::accept, "relay-accept");
            acceptor.start();
            new Thread(() -> {
                try { Thread.sleep(LIFETIME_MS); } catch (InterruptedException ignored) { return; }
                stopSelf();
            }, "relay-timeout").start();
        }
        return START_NOT_STICKY;
    }

    private void accept() {
        try (ServerSocket listener = new ServerSocket()) {
            server = listener;
            listener.setReuseAddress(true);
            listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), LOCAL_PORT));
            Log.i(TAG, "listening on 127.0.0.1:" + LOCAL_PORT);
            while (!listener.isClosed()) {
                Socket client = listener.accept();
                new Thread(() -> connect(client), "relay-session").start();
            }
        } catch (IOException e) {
            if (server != null) Log.w(TAG, "relay stopped: " + e);
        }
    }

    private void connect(Socket client) {
        try (Socket local = client; Socket remote = new Socket()) {
            Network usb = usbNetwork();
            if (usb == null) {
                Log.w(TAG, "no USB network to the glasses");
                return;
            }
            usb.bindSocket(remote);
            remote.connect(new InetSocketAddress(InetAddress.getByAddress(GLASSES), 22), 5000);
            Log.i(TAG, "session open");
            Thread upstream = new Thread(() -> pump(local, remote), "relay-up");
            upstream.start();
            pump(remote, local);
            upstream.join();
            Log.i(TAG, "session closed");
        } catch (IOException | InterruptedException e) {
            Log.w(TAG, "session failed: " + e);
        }
    }

    private static void pump(Socket from, Socket to) {
        byte[] buffer = new byte[16384];
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            for (int n; (n = in.read(buffer)) > 0; ) out.write(buffer, 0, n);
        } catch (IOException ignored) {
        } finally {
            try { to.shutdownOutput(); } catch (IOException ignored) {}
        }
    }

    private Network usbNetwork() throws IOException {
        InetAddress phone = InetAddress.getByAddress(PHONE);
        ConnectivityManager connectivity = getSystemService(ConnectivityManager.class);
        for (Network candidate : connectivity.getAllNetworks()) {
            LinkProperties link = connectivity.getLinkProperties(candidate);
            if (link != null && link.getLinkAddresses().stream().anyMatch(a -> a.getAddress().equals(phone)))
                return candidate;
        }
        return null;
    }

    @Override
    public void onDestroy() {
        ServerSocket listener = server;
        server = null;
        if (listener != null) try { listener.close(); } catch (IOException ignored) {}
        if (acceptor != null) acceptor.interrupt();
        Log.i(TAG, "relay off");
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
