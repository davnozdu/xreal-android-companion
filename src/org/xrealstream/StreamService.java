package org.xrealstream;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.Context;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioManager;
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
import android.widget.Toast;
import android.util.Log;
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
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;

public final class StreamService extends Service {
    static final String PLAY = "org.xrealstream.PLAY";
    static final String CONTROL = "org.xrealstream.CONTROL";
    static final String PREFS = "controls", PHONE_BUTTONS_SEEK = "phone_buttons_seek";
    static final int CONNECTING = 0, PLAYING = 1, PAUSED = 2, ENDED = 3, STOPPED = 4, ERROR = 5;
    static final String VIDEO_LIST = "video_list";
    // Ключ переименован: сохранённый в прежних версиях режим 0 («звук в очках»
    // через WAV-клипы) больше не должен перебивать нативный вывод через Android.
    static final String AUDIO_MODE = "audio_mode_native";
    static final String AUDIO_LANG = "audio_lang";
    // "ru" (по умолчанию) | "system" | "en"
    static final String AUDIO_LANG_POLICY = "audio_lang_policy";
    static final int AUDIO_MODE_SUPPORTED = 0x100, WAITING_OLED = 0x200;
    // Бит 0 — звук воспроизводит телефон (и отдаёт его в USB-гарнитуру очков),
    // биты 1-2 — усиление.
    static final int AUDIO_MODE_PHONE = 1;
    private static final String CHANNEL = "xreal.playback";

    static final class AudioTrack {
        final int ordinal;
        final String label;
        final String language;

        AudioTrack(int ordinal, String language, String title) {
            this.ordinal = ordinal;
            this.language = language == null || language.isEmpty() ? "und" : language;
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
        final int audioTrack, audioFlags;
        final boolean phoneOutput;
        final List<Uri> playlist;
        final int episode;
        final String mime;

        State(String id, String title, String detail, int phase, long position, long duration,
              int volume, int width, int height, boolean seekable, List<AudioTrack> audioTracks, int audioTrack,
              int sourceWidth, int sourceHeight, int audioFlags, List<Uri> playlist, int episode, String mime) {
            this.id = id; this.title = title; this.detail = detail; this.phase = phase;
            this.position = position; this.duration = duration; this.volume = volume;
            this.width = width; this.height = height;
            this.seekable = seekable;
            this.audioTracks = audioTracks;
            this.audioTrack = audioTrack;
            this.audioFlags = audioFlags;
            phoneOutput = (audioFlags & 1) != 0;
            this.sourceWidth = sourceWidth; this.sourceHeight = sourceHeight;
            this.playlist = playlist;
            this.episode = episode;
            this.mime = mime;
        }
    }

    static volatile State current;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService locator = Executors.newSingleThreadExecutor();
    private static ControlLink idleControl;

    private static final class ControlLink {
        final Socket socket;
        final BufferedReader input;
        final InetAddress phone, glasses;
        final Network network;

        ControlLink(Socket socket, BufferedReader input, InetAddress phone, InetAddress glasses, Network network) {
            this.socket = socket;
            this.input = input;
            this.phone = phone;
            this.glasses = glasses;
            this.network = network;
        }

        void close() {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    private static synchronized void parkControl(ControlLink link) {
        if (idleControl != null) idleControl.close();
        idleControl = link;
    }

    private static synchronized ControlLink getIdleControl() {
        return idleControl;
    }

    private static synchronized ControlLink takeControl(InetAddress phone, InetAddress glasses, Network network) {
        ControlLink link = idleControl;
        idleControl = null;
        if (link == null) return null;
        if (link.phone.equals(phone) && link.glasses.equals(glasses) && Objects.equals(link.network, network))
            return link;
        link.close();
        return null;
    }
    private Session active;
    private PowerManager.WakeLock playbackWakeLock;
    private MediaSession mediaSession;
    private VolumeProvider remoteVolume;
    private PhoneAudio phoneAudio;

    /** Языки аудиодорожек в порядке предпочтения: выбранный вручную, затем системные. */
    static String[] audioLanguages(Context context) {
        java.util.LinkedHashSet<String> languages = new java.util.LinkedHashSet<>();
        String policy = context.getSharedPreferences(PREFS, MODE_PRIVATE)
                .getString(AUDIO_LANG_POLICY, "ru");
        if ("en".equals(policy)) {
            languages.add("en");
            languages.add("ru");
        } else if (!"system".equals(policy)) {
            languages.add("ru");
            languages.add("en");
        }
        String saved = context.getSharedPreferences(PREFS, MODE_PRIVATE).getString(AUDIO_LANG, null);
        if (saved != null && !saved.isEmpty() && !"und".equals(saved)) languages.add(saved);
        for (String tag : context.getResources().getConfiguration().getLocales().toLanguageTags().split(",")) {
            if (!tag.isEmpty()) languages.add(tag);
        }
        languages.add("und");
        return languages.toArray(new String[0]);
    }

    static int audioMode(Context context) {
        return context.getSharedPreferences(PREFS, MODE_PRIVATE).getInt(AUDIO_MODE, 1);
    }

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
                    int episode = intent.getIntExtra("episode", active.episode);
                    if (active.episode == episode) controlPlayback(intent.getStringExtra("command"));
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
        closePhoneAudio();
        active = session;
        current = session.state(CONNECTING, "Открываю источник");
        if (mediaSession != null) mediaSession.setActive(false);
        Notification notification = notification(current);
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE |
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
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
        if ("NEXT".equals(command) || "PREVIOUS".equals(command)) {
            moveEpisode("NEXT".equals(command) ? 1 : -1);
            return;
        }
        if ("RESUME".equals(command)) keepCpuAwake(true);
        if ("PAUSE".equals(command) || "RESUME".equals(command)) {
            active.requestedPhase = "PAUSE".equals(command) ? PAUSED : PLAYING;
            active.phaseRequestUntil = SystemClock.elapsedRealtime() + 2200;
            if (phoneAudio != null && active.requestedPhase == PAUSED) phoneAudio.play(false);
        } else if ("STOP".equals(command)) {
            closePhoneAudio();
        } else if (command.startsWith("AUDIO ")) {
            active.requestedAudioMode = Integer.parseInt(command.substring(6));
            active.audioModeRequestUntil = SystemClock.elapsedRealtime() + 2200;
            if ((active.requestedAudioMode & 1) == 0) closePhoneAudio();
        } else if (command.startsWith("VOLUME ")) {
            int level = Math.max(0, Math.min(100, Integer.parseInt(command.substring(7))));
            if (current != null && current.phoneOutput) {
                AudioManager audio = getSystemService(AudioManager.class);
                audio.setStreamVolume(AudioManager.STREAM_MUSIC,
                        Math.round(audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) * level / 100f), 0);
                return;
            }
            active.requestedVolume = level;
            active.volumeRequestUntil = SystemClock.elapsedRealtime() + 1200;
            if (remoteVolume != null) remoteVolume.setCurrentVolume(level);
        } else if (command.startsWith("SEEK ")) {
            active.requestedPosition = Long.parseLong(command.substring(5));
            active.seekRequestUntil = SystemClock.elapsedRealtime() + 2500;
            if (phoneAudio != null) phoneAudio.play(false);
        }
        active.command(command);
    }

    private boolean moveEpisode(int delta) {
        Session previous = active;
        if (previous == null || previous.stop) return false;
        int episode = previous.episode + delta;
        if (episode < 0 || episode >= previous.playlist.size()) return false;
        launch(new Session(previous, episode));
        return true;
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
        } else if (state.phoneOutput) {
            getSystemService(AudioManager.class).adjustStreamVolume(
                    AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI);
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
            mediaSession.setCallback(new MediaSession.Callback() {
                @Override public void onPlay() { controlPlayback("RESUME"); }
                @Override public void onPause() { controlPlayback("PAUSE"); }
                @Override public void onStop() { controlPlayback("STOP"); }
                @Override public void onSkipToNext() { moveEpisode(1); }
                @Override public void onSkipToPrevious() { moveEpisode(-1); }
                @Override public void onSeekTo(long position) {
                    if (current != null && current.seekable)
                        controlPlayback("SEEK " + Math.max(0, Math.min(current.duration, position)));
                }
            }, main);
        }
        if (!mediaSession.isActive() || old == null || old.phoneOutput != state.phoneOutput) {
            if (state.phoneOutput) mediaSession.setPlaybackToLocal(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA).build());
            else mediaSession.setPlaybackToRemote(remoteVolume);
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
        if (state.episode > 0) actions |= PlaybackState.ACTION_SKIP_TO_PREVIOUS;
        if (state.episode + 1 < state.playlist.size()) actions |= PlaybackState.ACTION_SKIP_TO_NEXT;
        mediaSession.setPlaybackState(new PlaybackState.Builder().setActions(actions)
                .setState(state.phase == PAUSED ? PlaybackState.STATE_PAUSED : PlaybackState.STATE_PLAYING,
                        state.position, state.phase == PAUSED ? 0f : 1f).build());
        if (!mediaSession.isActive()) mediaSession.setActive(true);
    }

    private void closePhoneAudio() {
        if (phoneAudio != null) {
            phoneAudio.close();
            phoneAudio = null;
        }
    }

    private void syncPhoneAudio(Session session, State state, State old) {
        MediaItem item = session.phoneMedia;
        long now = SystemClock.elapsedRealtime();
        if ((state.audioFlags & 7) == session.requestedAudioMode) session.audioModeRequestUntil = 0;
        boolean leavingPhone = now < session.audioModeRequestUntil && (session.requestedAudioMode & 1) == 0;
        if (leavingPhone || !state.phoneOutput || state.phase < PLAYING || state.phase >= ENDED || item == null || session.stop) {
            closePhoneAudio();
            return;
        }
        if (session.phoneAudioFailed) return;
        if (phoneAudio == null) {
            phoneAudio = new PhoneAudio(this, item, state.audioTrack, state.position,
                    audioLanguages(this), () -> main.post(() -> {
                if (active != session || current == null || !current.phoneOutput || session.phoneAudioFailed)
                    return;
                session.phoneAudioFailed = true;
                Toast.makeText(this, "Телефон не смог воспроизвести дорожку. Переключаю на очки",
                        Toast.LENGTH_LONG).show();
                controlPlayback("AUDIO " + (current.audioFlags & 6));
            }));
        }
        if (session.requestedPhase == state.phase) session.phaseRequestUntil = 0;
        boolean pendingPause = now < session.phaseRequestUntil && session.requestedPhase == PAUSED;
        if (old != null && Math.abs(state.position - old.position) > 1200) session.seekRequestUntil = 0;
        if (Math.abs(state.position - session.requestedPosition) < 350) session.seekRequestUntil = 0;
        boolean pendingSeek = now < session.seekRequestUntil;
        phoneAudio.setGain((state.audioFlags & 6) >> 1);
        if (!pendingSeek) phoneAudio.sync(state.position, now, state.seekable);
        phoneAudio.play(state.phase == PLAYING && !pendingPause && !pendingSeek);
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
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_media_play).setContentTitle(state.title)
                .setContentText(state.detail).setContentIntent(open).setOnlyAlertOnce(true)
                .setOngoing(true).addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_menu_close_clear_cancel, "Стоп", stopAction).build());
        if (state.phase == PLAYING || state.phase == PAUSED) {
            builder.setStyle(new Notification.MediaStyle().setMediaSession(mediaSession.getSessionToken()));
        }
        return builder.build();
    }

    private void update(Session session, State state) {
        main.post(() -> {
            if (active != session) return;
            if (state.phase == ENDED && moveEpisode(1)) return;
            State old = current;
            current = state;
            keepCpuAwake(state.phase < ENDED && state.phase != PAUSED);
            syncPhoneAudio(session, state, old);
            publishMediaSession(state, old);
            if (state.phase >= ENDED) {
                if (mediaSession != null) mediaSession.setActive(false);
                stopForeground(STOP_FOREGROUND_REMOVE);
                active = null;
                stopSelf();
            } else if (old == null || !old.detail.equals(state.detail) || old.phoneOutput != state.phoneOutput) {
                getSystemService(NotificationManager.class).notify(1, notification(state));
            }
        });
    }

    @Override public void onDestroy() {
        if (active != null) active.cancel();
        closePhoneAudio();
        if (mediaSession != null) mediaSession.release();
        worker.shutdownNow();
        locator.shutdownNow();
        if (playbackWakeLock != null && playbackWakeLock.isHeld()) playbackWakeLock.release();
        super.onDestroy();
    }

    private final class Session {
        final String id, title, mime;
        String wireId;
        final Uri uri;
        final List<Uri> playlist;
        final int episode;
        final long startMs;
        final int audioTrack;
        final boolean startPaused;
        final int startAudioMode;
        volatile MediaItem phoneMedia;
        final LinkedBlockingQueue<String> commands = new LinkedBlockingQueue<>(16);
        volatile boolean cancelled, stop;
        volatile Thread thread;
        volatile DatagramSocket discovery;
        volatile Socket control;
        BufferedReader controlInput;
        boolean persistentControl;
        volatile InetAddress glasses;
        InetAddress phone;
        Network directNetwork;
        long position, duration;
        long volumeRequestUntil, seekRequestUntil, requestedPosition, phaseRequestUntil, audioModeRequestUntil;
        int requestedPhase, requestedAudioMode;
        volatile int audioFlags;
        boolean phoneAudioFailed;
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
            android.os.Parcelable[] supplied = intent.getParcelableArrayExtra(VIDEO_LIST);
            List<Uri> sources = new ArrayList<>();
            if (supplied != null) {
                for (android.os.Parcelable value : supplied) if (value instanceof Uri) sources.add((Uri)value);
            }
            if (!sources.contains(uri)) {
                sources.clear();
                sources.add(uri);
            }
            playlist = Collections.unmodifiableList(sources);
            episode = playlist.indexOf(uri);
            startMs = intent.getLongExtra("position", 0);
            position = startMs;
            audioTrack = 0;
            startPaused = false;
            startAudioMode = audioMode(StreamService.this);
        }

        Session(Session previous, int episode) {
            id = previous.id;
            playlist = previous.playlist;
            this.episode = episode;
            uri = playlist.get(episode);
            title = AndroidMedia.displayName(StreamService.this, uri);
            mime = previous.mime;
            startMs = 0;
            audioTrack = 0;
            startPaused = false;
            startAudioMode = current.audioFlags == 0 ? audioMode(StreamService.this) : current.audioFlags & 7;
        }

        Session(Session previous, State state, int track) {
            id = previous.id;
            title = previous.title;
            mime = previous.mime;
            uri = previous.uri;
            playlist = previous.playlist;
            episode = previous.episode;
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
            if (track > 0 && track <= state.audioTracks.size()) {
                // Запоминаем язык выбранной дорожки: по умолчанию контейнер отдаёт
                // первую, и она часто без звука или на чужом языке.
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putString(AUDIO_LANG, state.audioTracks.get(track - 1).language).apply();
            }
            startPaused = state.phase == PAUSED;
            startAudioMode = state.audioFlags & 7;
        }

        void command(String command) {
            if ("STOP".equals(command)) {
                stop = true;
                commands.offer("STOP");
                if (discovery != null) discovery.close();
                if (thread != null && glasses == null) thread.interrupt();
            } else if (command != null) {
                if (command.startsWith("VOLUME ")) commands.removeIf(queued -> queued.startsWith("VOLUME "));
                if (command.startsWith("SEEK ")) commands.removeIf(queued -> queued.startsWith("SEEK "));
                if (command.startsWith("AUDIO ")) {
                    commands.removeIf(queued -> queued.startsWith("AUDIO "));
                    if ((Integer.parseInt(command.substring(6)) & 1) != 0 &&
                            (audioFlags & 1) == 0) phoneAudioFailed = false;
                }
                if ("PAUSE".equals(command) || "RESUME".equals(command))
                    commands.removeIf(queued -> "PAUSE".equals(queued) || "RESUME".equals(queued));
                commands.offer(command);
            }
        }

        void cancel() {
            cancelled = true;
            command("STOP");
        }

        State state(int phase, String text) {
            return new State(id, title, text, phase, position, duration, volume, width, height, seekable,
                    audioTracks, audioTrack, sourceWidth, sourceHeight, audioFlags, playlist, episode, mime);
        }

        private void loadAudioTracks() throws IOException {
            List<AudioTrack> tracks = new ArrayList<>();
            for (int i = 0; i <= 32 && !stop && commands.isEmpty(); i++) {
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
                    parkControl();
                    persistentControl = true;
                    wireId = UUID.randomUUID().toString().replace("-", "");
                    String retry = runAttempt();
                    if (retry == null) break;
                    conversion = retry;
                }
            } finally {
                parkControl();
                thread = null;
            }
        }

        private String runAttempt() {
            boolean launched = false;
            boolean terminal = false;
            Future<?> locating = locator.submit(() -> {
                findGlasses();
                return null;
            });
            String failure = conversion == null
                    ? "Не удалось открыть источник видео" : "Телефон не смог подготовить поток H.264";
            try (MediaHttp.Media media = prepareMedia();
                 MediaHttp http = new MediaHttp(media, wireId)) {
                if (stop) return null;
                MediaItem item = VideoFormat.item(uri, mime);
                phoneMedia = conversion != null ? item : item.buildUpon().setUri(http.localUrl()).build();
                update(this, state(CONNECTING, "Ожидаю очки по USB"));
                failure = "Очки не найдены. Проверьте USB-кабель";
                try {
                    locating.get();
                } catch (ExecutionException e) {
                    throw new IOException("Не удалось найти очки по USB", e.getCause());
                }
                if (stop) return null;
                http.allow(glasses);
                update(this, state(CONNECTING, "Запускаю видео на очках"));
                Log.i("XrealStream", "USB peer ready; sending START");
                failure = "Очки не запустили плеер";
                long timeout = SystemClock.elapsedRealtime() + 8000;
                String reply;
                String start = " " + startMs;
                int nativeTrack = conversion == null ? audioTrack : 0;
                if (nativeTrack != 0 || startPaused) start += " " + nativeTrack + (startPaused ? " 1" : " 0");
                String extendedStart = " " + startMs + " " + nativeTrack +
                        (startPaused ? " 1 " : " 0 ") + startAudioMode;
                do {
                    try {
                        reply = transact("START", extendedStart);
                    } catch (IOException e) {
                        if (stop) throw e;
                        reply = transact("START", extendedStart);
                    }
                    if (persistentControl && "ERR invalid".equals(reply)) {
                        closeControl();
                        persistentControl = false;
                        extendedStart = start;
                        reply = transact("START", start);
                    }
                    if (!"ERR busy".equals(reply)) break;
                    if (stop || SystemClock.elapsedRealtime() >= timeout) throw new IOException("Очки заняты");
                    Thread.sleep(150);
                } while (true);
                if (!reply.startsWith("OK ")) throw new IOException("Очки не запустили плеер");
                launched = true;
                acceptStatus(reply);
                failure = "Связь с очками потеряна";
                long lastResponse = SystemClock.elapsedRealtime();
                int phase = CONNECTING;
                boolean firstFrame = true;
                String retryCommand = null;
                int fastPolls = 0;
                while (!stop) {
                    String queued = commands.poll(retryCommand != null || fastPolls > 0 ? 100 :
                            phase == CONNECTING ? 180 : phase == PAUSED ? 750 : (audioFlags & 1) != 0 ? 320 : 550,
                            java.util.concurrent.TimeUnit.MILLISECONDS);
                    if (stop) break;
                    if (queued == null) queued = retryCommand;
                    retryCommand = null;
                    if (fastPolls > 0) fastPolls--;
                    String operation = "STATUS", argument = "";
                    if (queued != null) {
                        int space = queued.indexOf(' ');
                        operation = space < 0 ? queued : queued.substring(0, space);
                        if ("PAUSE".equals(operation) || "RESUME".equals(operation) ||
                                "SEEK".equals(operation) || "AUDIO".equals(operation)) fastPolls = 4;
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
                        if (firstFrame && (phase == PLAYING || phase == PAUSED) && width > 0 && height > 0) {
                            firstFrame = false;
                            Log.i("XrealStream", "First frame: " + width + "x" + height);
                        }
                        if (media instanceof ScaledMedia) ((ScaledMedia) media).setPaused(phase == PAUSED);
                        if (phase >= ENDED) {
                            terminal = true;
                            return null;
                        }
                        if (!audioTracksLoaded && phase != CONNECTING && commands.isEmpty()) {
                            loadAudioTracks();
                            if (audioTracksLoaded) acceptStatus(reply);
                        }
                    } catch (IOException e) {
                        retryCommand = queued;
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
                if (!locating.isDone()) {
                    locating.cancel(true);
                    DatagramSocket socket = discovery;
                    if (socket != null) socket.close();
                }
                if (launched && !terminal) {
                    try { transact("STOP", ""); } catch (IOException ignored) {}
                }
                if (!cancelled && !terminal) update(this, state(STOPPED, "Воспроизведение остановлено"));
            }
            return null;
        }

        private void findGlasses() throws IOException {
            directNetwork = null;
            ControlLink link = getIdleControl();
            if (link != null && link.network != null && Objects.equals(networkFor(link.phone), link.network)) {
                phone = link.phone;
                glasses = link.glasses;
                directNetwork = link.network;
                return;
            }
            if (findDirectEthernet()) return;
            try (DatagramSocket socket = new DatagramSocket(8766)) {
                discovery = socket;
                socket.setSoTimeout(500);
                long timeout = SystemClock.elapsedRealtime() + 30000;
                byte[] buffer = new byte[40];
                while (!stop && !Thread.currentThread().isInterrupted() && SystemClock.elapsedRealtime() < timeout) {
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

        private boolean findDirectEthernet() throws IOException {
            InetAddress local = InetAddress.getByAddress(new byte[]{(byte)169, (byte)254, 1, 10});
            Network network = networkFor(local);
            if (network == null) return false;
            phone = local;
            glasses = InetAddress.getByAddress(new byte[]{(byte)169, (byte)254, 1, 1});
            directNetwork = network;
            return true;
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

        private void parkControl() {
            Socket socket = control;
            BufferedReader input = controlInput;
            if (socket == null) return;
            if (!persistentControl || socket.isClosed() || input == null) {
                closeControl();
                return;
            }
            control = null;
            controlInput = null;
            StreamService.parkControl(new ControlLink(socket, input, phone, glasses, directNetwork));
        }

        private void closeControl() {
            Socket socket = control;
            control = null;
            controlInput = null;
            if (socket != null) try { socket.close(); } catch (IOException ignored) {}
        }

        private String transact(String operation, String argument) throws IOException {
            try {
                Socket socket = control;
                if (socket == null && persistentControl) {
                    ControlLink link = takeControl(phone, glasses, directNetwork);
                    if (link != null) {
                        socket = control = link.socket;
                        controlInput = link.input;
                    }
                }
                if (socket == null || socket.isClosed()) {
                    socket = new Socket();
                    control = socket;
                    if (directNetwork != null) directNetwork.bindSocket(socket);
                    socket.bind(new InetSocketAddress(phone, 0));
                    socket.connect(new InetSocketAddress(glasses, 8764), 1500);
                    socket.setTcpNoDelay(true);
                    socket.setSoTimeout(1500);
                    controlInput = new BufferedReader(new InputStreamReader(
                            socket.getInputStream(), StandardCharsets.US_ASCII));
                }
                String line = operation + " " + wireId + argument + "\n";
                socket.getOutputStream().write(line.getBytes(StandardCharsets.US_ASCII));
                String response = controlInput.readLine();
                if (response == null || response.length() > 100) throw new IOException("Control closed");
                return response;
            } catch (IOException e) {
                closeControl();
                throw e;
            } finally {
                if (!persistentControl) closeControl();
            }
        }

        private int acceptStatus(String reply) throws IOException {
            String[] fields = reply.split(" ");
            if (fields.length < 7 || fields.length > 9) throw new IOException("Control version");
            try {
                int phase = Integer.parseInt(fields[1]);
                position = Long.parseLong(fields[2]);
                duration = Long.parseLong(fields[3]);
                volume = Integer.parseInt(fields[4]);
                width = Integer.parseInt(fields[5]);
                height = Integer.parseInt(fields[6]);
                seekable = fields.length >= 8 ? "1".equals(fields[7]) : duration > 0;
                // Девятое поле статуса очков — это не флаги звука, а счётчик
                // повторов (в структуре плеера поле называется reserved), и бит
                // «звук через телефон» очки не выставляют никогда; команду AUDIO
                // их плеер тоже не разбирает. Поэтому режим задаёт приложение:
                // звук всегда идёт через телефон в USB-гарнитуру очков.
                // Бит 0 — звук через телефон (решает приложение), биты 1-2 —
                // усиление тихих дорожек из настроек.
                audioFlags = AUDIO_MODE_PHONE | (audioMode(StreamService.this) & 6);
                String[] labels = {"Запускаю видео на очках", "Воспроизводится в очках",
                        "Пауза", "Видео закончилось", "Воспроизведение остановлено",
                        "Не удалось воспроизвести видео"};
                if (phase < 0 || phase >= labels.length) throw new IOException("Control state");
                String detail = phase == CONNECTING && (audioFlags & WAITING_OLED) != 0 ?
                        "Очки ещё запускают экран" : labels[phase];
                update(this, state(phase, detail));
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
