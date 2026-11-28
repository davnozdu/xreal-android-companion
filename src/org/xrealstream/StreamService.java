package org.xrealstream;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import androidx.media3.common.MediaItem;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;

public final class StreamService extends Service {
    static final String PLAY = "org.xrealstream.PLAY";
    static final String CONTROL = "org.xrealstream.CONTROL";
    static final int CONNECTING = 0, PLAYING = 1, PAUSED = 2, ENDED = 3, STOPPED = 4, ERROR = 5;
    private static final String CHANNEL = "xreal.playback";

    static final class State {
        final String id, title, detail;
        final int phase, volume, width, height;
        final int sourceWidth, sourceHeight;
        final long position, duration;
        final boolean seekable, scaled;

        State(String id, String title, String detail, int phase, long position, long duration,
              int volume, int width, int height, boolean seekable, int sourceWidth, int sourceHeight, boolean scaled) {
            this.id = id; this.title = title; this.detail = detail; this.phase = phase;
            this.position = position; this.duration = duration; this.volume = volume;
            this.width = width; this.height = height;
            this.seekable = seekable;
            this.sourceWidth = sourceWidth; this.sourceHeight = sourceHeight; this.scaled = scaled;
        }
    }

    static volatile State current;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private Session active;
    private PowerManager.WakeLock playbackWakeLock;

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;
        if (CONTROL.equals(intent.getAction())) {
            if (active == null) stopSelf();
            else if (intent.getStringExtra("id") == null || active.id.equals(intent.getStringExtra("id")))
                active.command(intent.getStringExtra("command"));
            return START_NOT_STICKY;
        }
        if (!PLAY.equals(intent.getAction()) || intent.getData() == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (active != null) active.cancel();
        Session session = new Session(intent);
        active = session;
        current = session.state(CONNECTING, "Открываю источник");
        Notification notification = notification(current);
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        else startForeground(1, notification);
        if (playbackWakeLock == null) {
            PowerManager power = getSystemService(PowerManager.class);
            playbackWakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "XREAL Stream:USB playback");
        }
        if (!playbackWakeLock.isHeld()) playbackWakeLock.acquire();
        worker.submit(session::run);
        return START_NOT_STICKY;
    }

    private Notification notification(State state) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "Видео в очках",
                NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 1, new Intent(this, PlayerActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Intent stop = new Intent(this, StreamService.class).setAction(CONTROL).putExtra("command", "STOP");
        PendingIntent stopAction = PendingIntent.getService(this, 2, stop,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_media_play).setContentTitle(state.title)
                .setContentText(state.detail).setContentIntent(open).setOnlyAlertOnce(true)
                .setOngoing(true).addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_menu_close_clear_cancel, "Стоп", stopAction).build()).build();
    }

    private void update(Session session, State state) {
        main.post(() -> {
            if (active != session) return;
            State old = current;
            current = state;
            if (state.phase >= ENDED) {
                stopForeground(STOP_FOREGROUND_REMOVE);
                active = null;
                stopSelf();
            } else if (old == null || !old.detail.equals(state.detail)) {
                getSystemService(NotificationManager.class).notify(1, notification(state));
            }
        });
    }

    @Override public void onDestroy() {
        if (active != null) active.cancel();
        worker.shutdownNow();
        if (playbackWakeLock != null && playbackWakeLock.isHeld()) playbackWakeLock.release();
        super.onDestroy();
    }

    private final class Session {
        final String id, title, mime;
        final Uri uri;
        final long startMs;
        final LinkedBlockingQueue<String> commands = new LinkedBlockingQueue<>(16);
        volatile boolean cancelled, stop;
        volatile Thread thread;
        volatile DatagramSocket discovery;
        volatile Socket control;
        volatile InetAddress glasses;
        InetAddress phone;
        Network directNetwork;
        long position, duration;
        int volume = 80, width, height;
        int sourceWidth, sourceHeight;
        boolean seekable, scaled, transcoding;

        Session(Intent intent) {
            id = intent.getStringExtra("id");
            title = intent.getStringExtra("title");
            mime = intent.getStringExtra("mime");
            uri = intent.getData();
            startMs = intent.getLongExtra("position", 0);
        }

        void command(String command) {
            if ("STOP".equals(command)) {
                stop = true;
                if (discovery != null) discovery.close();
                if (thread != null && glasses == null) thread.interrupt();
            } else if (command != null) commands.offer(command);
        }

        void cancel() {
            cancelled = true;
            command("STOP");
            Socket socket = control;
            if (socket != null) try { socket.close(); } catch (IOException ignored) {}
        }

        State state(int phase, String text) {
            return new State(id, title, text, phase, position, duration, volume, width, height, seekable,
                    sourceWidth, sourceHeight, scaled);
        }

        private MediaHttp.Media prepareMedia() throws IOException, InterruptedException {
            MediaItem item = VideoFormat.item(uri, mime);
            VideoFormat source = VideoFormat.probe(StreamService.this, item);
            if (stop) throw new InterruptedException();
            if (source == null) return AndroidMedia.open(StreamService.this, uri, mime);
            sourceWidth = source.width;
            sourceHeight = source.height;
            if (!source.needsTranscoding()) return AndroidMedia.open(StreamService.this, uri, mime);
            scaled = source.needsScaling();
            transcoding = true;
            update(this, state(CONNECTING, scaled ? "Готовлю видео в 1080p на телефоне" :
                    "Готовлю аппаратно совместимый H.264"));
            ScaledMedia output = new ScaledMedia(StreamService.this, main, item, source, id);
            try {
                output.prime();
                return output;
            } catch (IOException | InterruptedException | RuntimeException error) {
                output.close();
                if (!scaled && !stop && !(error instanceof InterruptedException)) {
                    transcoding = false;
                    return AndroidMedia.open(StreamService.this, uri, mime);
                }
                throw error;
            }
        }

        void run() {
            thread = Thread.currentThread();
            boolean launched = false;
            boolean terminal = false;
            String failure = "Не удалось открыть источник видео";
            try (MediaHttp.Media media = prepareMedia();
                 MediaHttp http = new MediaHttp(media, id)) {
                if (stop) return;
                update(this, state(CONNECTING, "Ожидаю очки по USB"));
                failure = "Очки не найдены. Проверьте USB-кабель";
                findGlasses();
                if (stop) return;
                http.allow(glasses);
                update(this, state(CONNECTING, "Запускаю видео на очках"));
                failure = "Очки не запустили плеер";
                long timeout = SystemClock.elapsedRealtime() + 8000;
                String reply;
                while ((reply = transact("START", " " + startMs)).equals("ERR busy")) {
                    if (stop || SystemClock.elapsedRealtime() >= timeout) throw new IOException("Очки заняты");
                    Thread.sleep(300);
                }
                if (!reply.startsWith("OK ")) throw new IOException("Очки не запустили плеер");
                launched = true;
                acceptStatus(reply);
                failure = "Связь с очками потеряна";
                long lastResponse = SystemClock.elapsedRealtime();
                while (!stop) {
                    String queued = commands.poll(550, java.util.concurrent.TimeUnit.MILLISECONDS);
                    String operation = "STATUS", argument = "";
                    if (queued != null) {
                        int space = queued.indexOf(' ');
                        operation = space < 0 ? queued : queued.substring(0, space);
                        if (space >= 0) argument = queued.substring(space);
                    }
                    try {
                        reply = transact(operation, argument);
                        lastResponse = SystemClock.elapsedRealtime();
                        if (!reply.startsWith("OK ")) continue;
                        int phase = acceptStatus(reply);
                        if (phase >= ENDED) {
                            terminal = true;
                            return;
                        }
                    } catch (IOException e) {
                        if (SystemClock.elapsedRealtime() - lastResponse >= 6000)
                            throw new IOException("Связь с очками потеряна");
                    }
                }
                if (launched) {
                    try { transact("STOP", ""); } catch (IOException ignored) {}
                    launched = false;
                }
            } catch (InterruptedException ignored) {
                Thread.interrupted();
            } catch (IOException | RuntimeException e) {
                if (!stop && !cancelled) {
                    update(this, state(ERROR, e instanceof SecurityException ?
                            "Android не разрешил чтение файла" : transcoding && glasses == null ?
                            "Телефон не смог подготовить поток H.264" : failure));
                    if (launched) {
                        try { transact("STOP", ""); } catch (IOException ignored) {}
                    }
                    terminal = true;
                }
            } finally {
                if (launched && !terminal) {
                    try { transact("STOP", ""); } catch (IOException ignored) {}
                }
                if (!cancelled && !terminal) update(this, state(STOPPED, "Воспроизведение остановлено"));
                thread = null;
            }
        }

        private void findGlasses() throws IOException {
            try (DatagramSocket socket = new DatagramSocket(8766)) {
                discovery = socket;
                socket.setSoTimeout(500);
                long timeout = SystemClock.elapsedRealtime() + 30000;
                byte[] buffer = new byte[40];
                while (!stop && SystemClock.elapsedRealtime() < timeout) {
                    DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                    try { socket.receive(packet); } catch (SocketTimeoutException e) { continue; }
                    String hello = new String(buffer, 0, packet.getLength(), StandardCharsets.US_ASCII);
                    boolean direct = hello.equals("XREAL-STREAM/1 direct");
                    if (!direct && !hello.equals("XREAL-STREAM/1")) continue;
                    InetAddress local = usbAddress(packet.getAddress());
                    if (local != null) {
                        if (direct) {
                            if (!local.isLinkLocalAddress() || !packet.getAddress().isLinkLocalAddress()) continue;
                            directNetwork = networkFor(local);
                            if (directNetwork == null) continue;
                        }
                        glasses = packet.getAddress();
                        phone = local;
                        return;
                    }
                }
                if (!stop) throw new IOException("Очки не найдены по USB");
            } finally {
                discovery = null;
            }
        }

        private Network networkFor(InetAddress local) {
            ConnectivityManager connectivity = getSystemService(ConnectivityManager.class);
            for (Network candidate : connectivity.getAllNetworks()) {
                LinkProperties link = connectivity.getLinkProperties(candidate);
                if (link != null && link.getLinkAddresses().stream().anyMatch(a -> a.getAddress().equals(local)))
                    return candidate;
            }
            return null;
        }

        private String transact(String operation, String argument) throws IOException {
            try (Socket socket = new Socket()) {
                control = socket;
                if (directNetwork != null) directNetwork.bindSocket(socket);
                socket.bind(new InetSocketAddress(phone, 0));
                socket.connect(new InetSocketAddress(glasses, 8764), 1500);
                socket.setSoTimeout(1500);
                String line = operation + " " + id + argument + "\n";
                socket.getOutputStream().write(line.getBytes(StandardCharsets.US_ASCII));
                BufferedReader in = new BufferedReader(new InputStreamReader(
                        socket.getInputStream(), StandardCharsets.US_ASCII));
                String response = in.readLine();
                if (response == null || response.length() > 100) throw new IOException("Control closed");
                return response;
            } finally {
                control = null;
            }
        }

        private int acceptStatus(String reply) throws IOException {
            String[] fields = reply.split(" ");
            if (fields.length != 7 && fields.length != 8) throw new IOException("Control version");
            try {
                int phase = Integer.parseInt(fields[1]);
                position = Long.parseLong(fields[2]);
                duration = Long.parseLong(fields[3]);
                volume = Integer.parseInt(fields[4]);
                width = Integer.parseInt(fields[5]);
                height = Integer.parseInt(fields[6]);
                seekable = fields.length == 8 ? "1".equals(fields[7]) : duration > 0;
                String[] labels = {"Запускаю видео на очках", "Воспроизводится в очках",
                        "Пауза", "Видео закончилось", "Воспроизведение остановлено",
                        "Не удалось воспроизвести видео"};
                if (phase < 0 || phase >= labels.length) throw new IOException("Control state");
                update(this, state(phase, labels[phase]));
                return phase;
            } catch (NumberFormatException e) {
                throw new IOException("Control response");
            }
        }
    }

    private static InetAddress usbAddress(InetAddress peer) throws IOException {
        if (!(peer instanceof Inet4Address)) return null;
        Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
        while (interfaces != null && interfaces.hasMoreElements()) {
            NetworkInterface network = interfaces.nextElement();
            String name = network.getName().toLowerCase(Locale.ROOT);
            if (!name.matches("(?:rndis|usb|ncm|eth)[0-9]+")) continue;
            for (InterfaceAddress candidate : network.getInterfaceAddresses()) {
                InetAddress address = candidate.getAddress();
                int prefix = candidate.getNetworkPrefixLength();
                if (address instanceof Inet4Address && prefix > 0 && prefix <= 32) {
                    int mask = -1 << (32 - prefix);
                    if ((ipv4(address) & mask) == (ipv4(peer) & mask)) return address;
                }
            }
        }
        return null;
    }

    private static int ipv4(InetAddress address) {
        byte[] bytes = address.getAddress();
        int value = 0;
        for (byte b : bytes) value = (value << 8) | (b & 255);
        return value;
    }
}
