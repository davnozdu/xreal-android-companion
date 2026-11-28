package org.xrealstream;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.Context;
import android.content.pm.ServiceInfo;
import android.media.MediaMetadata;
import android.media.VolumeProvider;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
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
import androidx.media3.common.Format;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;

public final class StreamService extends Service {
    static final String PLAY = "org.xrealstream.PLAY";
    static final String CONTROL = "org.xrealstream.CONTROL";
    static final String PREFS = "controls", PHONE_BUTTONS_SEEK = "phone_buttons_seek";
    static final int CONNECTING = 0, PLAYING = 1, PAUSED = 2, ENDED = 3, STOPPED = 4, ERROR = 5;
    private static final String CHANNEL = "xreal.playback";

    static final class AudioTrack {
        final int ordinal;
        final String label;

        AudioTrack(int ordinal, String language, String title) {
            this.ordinal = ordinal;
            String name = language.isEmpty() || "und".equals(language) ? "" :
                    Locale.forLanguageTag(language).getDisplayLanguage();
            label = name.isEmpty() && title.isEmpty() ? "Дорожка " + ordinal :
                    (name.isEmpty() ? title : title.isEmpty() ? name : name + " · " + title) +
                            " (" + ordinal + ")";
        }
    }

    static final class State {
        final String id, title, detail;
        final int phase, volume, width, height;
        final int sourceWidth, sourceHeight;
        final long position, duration;
        final boolean seekable;
        final List<AudioTrack> audioTracks;
        final int audioTrack;

        State(String id, String title, String detail, int phase, long position, long duration,
              int volume, int width, int height, boolean seekable, List<AudioTrack> audioTracks, int audioTrack,
              int sourceWidth, int sourceHeight) {
            this.id = id; this.title = title; this.detail = detail; this.phase = phase;
            this.position = position; this.duration = duration; this.volume = volume;
            this.width = width; this.height = height;
            this.seekable = seekable;
            this.audioTracks = audioTracks;
            this.audioTrack = audioTrack;
            this.sourceWidth = sourceWidth; this.sourceHeight = sourceHeight;
        }
    }

    static volatile State current;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private Session active;
    private PowerManager.WakeLock playbackWakeLock;
    private MediaSession mediaSession;
    private VolumeProvider remoteVolume;

    static boolean phoneButtonsSeek(Context context) {
        return context.getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(PHONE_BUTTONS_SEEK, false);
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;
        if (CONTROL.equals(intent.getAction())) {
            if (active == null) stopSelf();
            else if (intent.getStringExtra("id") == null || active.id.equals(intent.getStringExtra("id"))) {
                int track = intent.getIntExtra("audioTrack", -1);
                int volumeKey = intent.getIntExtra("volumeKey", 0);
                if (volumeKey != 0) adjustPhoneButton(volumeKey);
                else if (track >= 0) {
                    State state = current;
                    if ((state.phase == PLAYING || state.phase == PAUSED) && state.seekable &&
                            track != state.audioTrack &&
                            (track == 0 || state.audioTracks.stream().anyMatch(audio -> audio.ordinal == track))) {
                        launch(new Session(active, state, track));
                    }
                } else {
                    controlPlayback(intent.getStringExtra("command"));
                }
            }
            return START_NOT_STICKY;
        }
        if (!PLAY.equals(intent.getAction()) || intent.getData() == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        launch(new Session(intent));
        return START_NOT_STICKY;
    }

    private void launch(Session session) {
        if (active != null) active.cancel();
        active = session;
        current = session.state(CONNECTING, "Открываю источник");
        if (mediaSession != null) mediaSession.setActive(false);
        Notification notification = notification(current);
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        else startForeground(1, notification);
        if (playbackWakeLock == null) {
            PowerManager power = getSystemService(PowerManager.class);
            playbackWakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "XREAL Stream:USB playback");
        }
        keepCpuAwake(true);
        worker.submit(session::run);
    }

    private void controlPlayback(String command) {
        if (active == null || command == null) return;
        if ("RESUME".equals(command)) keepCpuAwake(true);
        if (command.startsWith("VOLUME ")) {
            int level = Math.max(0, Math.min(100, Integer.parseInt(command.substring(7))));
            active.requestedVolume = level;
            active.volumeRequestUntil = SystemClock.elapsedRealtime() + 1200;
            if (remoteVolume != null) remoteVolume.setCurrentVolume(level);
        } else if (command.startsWith("SEEK ")) {
            active.requestedPosition = Long.parseLong(command.substring(5));
            active.seekRequestUntil = SystemClock.elapsedRealtime() + 1500;
        }
        active.command(command);
    }

    private void adjustPhoneButton(int direction) {
        State state = current;
        if (active == null || state == null || (state.phase != PLAYING && state.phase != PAUSED) ||
                (direction != -1 && direction != 1)) return;
        long now = SystemClock.elapsedRealtime();
        if (phoneButtonsSeek(this)) {
            if (!state.seekable) return;
            long position = active.seekRequestUntil > now ? active.requestedPosition : state.position;
            long target = Math.min(Math.min(Integer.MAX_VALUE, state.duration),
                    Math.max(0, position + direction * 10000L));
            controlPlayback("SEEK " + target);
        } else {
            int level = active.volumeRequestUntil > now ? active.requestedVolume : state.volume;
            controlPlayback("VOLUME " + Math.max(0, Math.min(100, level + direction * 5)));
        }
    }

    private void publishMediaSession(State state, State old) {
        if (state.phase != PLAYING && state.phase != PAUSED) return;
        if (mediaSession == null) {
            mediaSession = new MediaSession(this, "XREAL Stream");
            remoteVolume = new VolumeProvider(VolumeProvider.VOLUME_CONTROL_ABSOLUTE, 100, state.volume) {
                @Override public void onAdjustVolume(int direction) {
                    main.post(() -> adjustPhoneButton(direction));
                }
                @Override public void onSetVolumeTo(int volume) {
                    main.post(() -> controlPlayback("VOLUME " + volume));
                }
            };
            mediaSession.setPlaybackToRemote(remoteVolume);
            mediaSession.setCallback(new MediaSession.Callback() {
                @Override public void onPlay() { controlPlayback("RESUME"); }
                @Override public void onPause() { controlPlayback("PAUSE"); }
                @Override public void onStop() { controlPlayback("STOP"); }
                @Override public void onSeekTo(long position) {
                    if (current != null && current.seekable)
                        controlPlayback("SEEK " + Math.max(0, Math.min(current.duration, position)));
                }
            }, main);
        }
        if (active.requestedVolume == state.volume) active.volumeRequestUntil = 0;
        if (active.volumeRequestUntil <= SystemClock.elapsedRealtime() &&
                remoteVolume.getCurrentVolume() != state.volume) remoteVolume.setCurrentVolume(state.volume);
        if (!mediaSession.isActive() || old == null || old.duration != state.duration ||
                !old.title.equals(state.title)) {
            mediaSession.setMetadata(new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, state.title)
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, state.duration).build());
        }
        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_STOP;
        if (state.seekable) actions |= PlaybackState.ACTION_SEEK_TO;
        mediaSession.setPlaybackState(new PlaybackState.Builder().setActions(actions)
                .setState(state.phase == PAUSED ? PlaybackState.STATE_PAUSED : PlaybackState.STATE_PLAYING,
                        state.position, state.phase == PAUSED ? 0f : 1f).build());
        if (!mediaSession.isActive()) mediaSession.setActive(true);
    }

    private void keepCpuAwake(boolean awake) {
        if (playbackWakeLock == null || playbackWakeLock.isHeld() == awake) return;
        if (awake) playbackWakeLock.acquire();
        else playbackWakeLock.release();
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
            keepCpuAwake(state.phase < ENDED && state.phase != PAUSED);
            publishMediaSession(state, old);
            if (state.phase >= ENDED) {
                if (mediaSession != null) mediaSession.setActive(false);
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
        if (mediaSession != null) mediaSession.release();
        worker.shutdownNow();
        if (playbackWakeLock != null && playbackWakeLock.isHeld()) playbackWakeLock.release();
        super.onDestroy();
    }

    private final class Session {
        final String id, title, mime;
        String wireId;
        final Uri uri;
        final long startMs;
        final int audioTrack;
        final boolean startPaused;
        final LinkedBlockingQueue<String> commands = new LinkedBlockingQueue<>(16);
        volatile boolean cancelled, stop;
        volatile Thread thread;
        volatile DatagramSocket discovery;
        volatile Socket control;
        volatile InetAddress glasses;
        InetAddress phone;
        Network directNetwork;
        long position, duration;
        long volumeRequestUntil, seekRequestUntil, requestedPosition;
        int requestedVolume;
        int volume = 80, width, height;
        int sourceWidth, sourceHeight;
        String conversion;
        boolean seekable, audioTracksLoaded;
        List<AudioTrack> audioTracks = Collections.emptyList();

        Session(Intent intent) {
            id = intent.getStringExtra("id");
            title = intent.getStringExtra("title");
            mime = intent.getStringExtra("mime");
            uri = intent.getData();
            startMs = intent.getLongExtra("position", 0);
            position = startMs;
            audioTrack = 0;
            startPaused = false;
        }

        Session(Session previous, State state, int track) {
            id = previous.id;
            title = previous.title;
            mime = previous.mime;
            uri = previous.uri;
            position = startMs = state.position;
            duration = state.duration;
            volume = state.volume;
            width = state.width;
            height = state.height;
            sourceWidth = state.sourceWidth;
            sourceHeight = state.sourceHeight;
            conversion = previous.conversion;
            audioTracks = state.audioTracks;
            audioTrack = track;
            startPaused = state.phase == PAUSED;
        }

        void command(String command) {
            if ("STOP".equals(command)) {
                stop = true;
                if (discovery != null) discovery.close();
                if (thread != null && glasses == null) thread.interrupt();
            } else if (command != null) {
                if (command.startsWith("VOLUME ")) commands.removeIf(queued -> queued.startsWith("VOLUME "));
                if (command.startsWith("SEEK ")) commands.removeIf(queued -> queued.startsWith("SEEK "));
                commands.offer(command);
            }
        }

        void cancel() {
            cancelled = true;
            command("STOP");
            Socket socket = control;
            if (socket != null) try { socket.close(); } catch (IOException ignored) {}
        }

        State state(int phase, String text) {
            return new State(id, title, text, phase, position, duration, volume, width, height, seekable,
                    audioTracks, audioTrack, sourceWidth, sourceHeight);
        }

        private void loadAudioTracks() throws IOException {
            List<AudioTrack> tracks = new ArrayList<>();
            for (int i = 0; i <= 32 && !stop; i++) {
                String reply = transact("TRACKS", " " + i);
                if ("TRACKS WAIT".equals(reply)) return;
                if ("TRACKS END".equals(reply) || reply.startsWith("ERR ")) {
                    audioTracks = Collections.unmodifiableList(tracks);
                    audioTracksLoaded = true;
                    return;
                }
                String[] fields = reply.split(" ", -1);
                if (fields.length != 4 || !"TRACKS".equals(fields[0])) throw new IOException("Audio tracks");
                try {
                    tracks.add(new AudioTrack(Integer.parseInt(fields[1]), decodeLabel(fields[2]),
                            decodeLabel(fields[3])));
                } catch (IllegalArgumentException e) {
                    throw new IOException("Audio tracks", e);
                }
            }
        }

        private MediaHttp.Media prepareMedia() throws IOException, InterruptedException {
            if (conversion == null) return AndroidMedia.open(StreamService.this, uri, mime);
            update(this, state(CONNECTING, "SCALE".equals(conversion)
                    ? "Готовлю видео в 1080p на телефоне" : "Преобразую кодек в H.264"));
            MediaItem item = VideoFormat.item(uri, mime);
            VideoFormat format = VideoFormat.probe(StreamService.this, item);
            if (stop) throw new InterruptedException();
            if (format == null || audioTrack > format.audioTracks.size()) throw new IOException("Video format");
            sourceWidth = format.width;
            sourceHeight = format.height;
            List<AudioTrack> tracks = new ArrayList<>();
            for (int i = 0; i < format.audioTracks.size(); i++) {
                Format audio = format.audioTracks.get(i).getFormat(0);
                tracks.add(new AudioTrack(i + 1, audio.language == null ? "" : audio.language,
                        audio.label == null ? "" : audio.label));
            }
            audioTracks = Collections.unmodifiableList(tracks);
            audioTracksLoaded = true;
            ScaledMedia media = new ScaledMedia(StreamService.this, main, item, format, wireId, audioTrack);
            try {
                media.prime();
                return media;
            } catch (IOException | InterruptedException | RuntimeException error) {
                media.close();
                throw error;
            }
        }

        void run() {
            thread = Thread.currentThread();
            try {
                while (!stop) {
                    wireId = UUID.randomUUID().toString().replace("-", "");
                    String retry = runAttempt();
                    if (retry == null) break;
                    conversion = retry;
                }
            } finally {
                thread = null;
            }
        }

        private String runAttempt() {
            boolean launched = false;
            boolean terminal = false;
            String failure = conversion == null
                    ? "Не удалось открыть источник видео" : "Телефон не смог подготовить поток H.264";
            try (MediaHttp.Media media = prepareMedia();
                 MediaHttp http = new MediaHttp(media, wireId)) {
                if (stop) return null;
                update(this, state(CONNECTING, "Ожидаю очки по USB"));
                failure = "Очки не найдены. Проверьте USB-кабель";
                findGlasses();
                if (stop) return null;
                http.allow(glasses);
                update(this, state(CONNECTING, "Запускаю видео на очках"));
                failure = "Очки не запустили плеер";
                long timeout = SystemClock.elapsedRealtime() + 8000;
                String reply;
                String start = " " + startMs;
                int nativeTrack = conversion == null ? audioTrack : 0;
                if (nativeTrack != 0 || startPaused) start += " " + nativeTrack + (startPaused ? " 1" : " 0");
                while ((reply = transact("START", start)).equals("ERR busy")) {
                    if (stop || SystemClock.elapsedRealtime() >= timeout) throw new IOException("Очки заняты");
                    Thread.sleep(300);
                }
                if (!reply.startsWith("OK ")) throw new IOException("Очки не запустили плеер");
                launched = true;
                acceptStatus(reply);
                failure = "Связь с очками потеряна";
                long lastResponse = SystemClock.elapsedRealtime();
                int phase = CONNECTING;
                while (!stop) {
                    String queued = commands.poll(phase == PAUSED ? 1500 : 550,
                            java.util.concurrent.TimeUnit.MILLISECONDS);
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
                        if (conversion == null && reply.startsWith("OK " + ERROR + " ")) {
                            String retry = transact("RETRY", "");
                            if ("RETRY SCALE".equals(retry) || "RETRY CODEC".equals(retry)) {
                                terminal = true;
                                return retry.substring("RETRY ".length());
                            }
                        }
                        phase = acceptStatus(reply);
                        if (media instanceof ScaledMedia) ((ScaledMedia) media).setPaused(phase == PAUSED);
                        if (phase >= ENDED) {
                            terminal = true;
                            return null;
                        }
                        if (!audioTracksLoaded && phase != CONNECTING) {
                            loadAudioTracks();
                            if (audioTracksLoaded) acceptStatus(reply);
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
                            "Android не разрешил чтение файла" : failure));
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
            }
            return null;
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
                String line = operation + " " + wireId + argument + "\n";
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

    private static String decodeLabel(String hex) {
        if ("-".equals(hex)) return "";
        if (hex.length() % 2 != 0) throw new IllegalArgumentException("Audio label");
        byte[] bytes = new byte[hex.length() / 2];
        for (int i = 0; i < bytes.length; i++)
            bytes[i] = (byte)Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        return new String(bytes, StandardCharsets.UTF_8).replace("\uFFFD", "").trim();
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
