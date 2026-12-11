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
import android.os.Bundle;
import android.os.ResultReceiver;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.widget.Toast;
import android.util.Log;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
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
    private static final long PHASE_REQUEST_TIMEOUT_MS = 2200;
    // A released audio player has to load from scratch on resume (5+ s for YouTube through
    // the relay), so keep it prepared through ordinary pauses.
    private static final long RELEASE_PAUSED_AUDIO_MS = 20 * 60_000;
    /** A resume after this long may find the glasses' player gone: allow reopening it */
    private static final long REOPEN_AFTER_PAUSE_MS = 30_000;
    /** Paused: poll the glasses often at first (a temple resume is caught quickly), then rarely */
    private static final long PAUSED_FAST_POLL_MS = 2 * 60_000;
    private static final long AUDIO_HOLD_MS = 4000;
    /** Longest a resume or a resync waits for the audio before the video goes on anyway */
    private static final long RESYNC_HOLD_MS = 6000;
    private static final long AUDIO_RETRY_WINDOW_MS = 30_000;
    private static final long RESUME_RECOVERY_WINDOW_MS = 15_000;
    private static final String REOPEN_AFTER_PAUSE = "REOPEN_AFTER_PAUSE";
    static final int CONNECTING = 0, PLAYING = 1, PAUSED = 2, ENDED = 3, STOPPED = 4, ERROR = 5;
    static final String VIDEO_LIST = "video_list";
    // Ключ переименован: сохранённый в прежних версиях режим 0 («звук в очках»
    // через WAV-клипы) больше не должен перебивать нативный вывод через Android.
    static final String AUDIO_MODE = "audio_mode_native";

    static final String PREFER_PHONE_OUTPUT = "prefer_phone_output";
    /** Paused-poll setting: 0 auto, 1 250 ms, 2 1 s, 3 3 s, 4 10 s, 5 off */
    static final String PAUSED_POLL = "paused_poll";
    static final String[] PAUSED_POLL_LABELS = {"Авто", "250 мс", "1 с", "3 с", "10 с", "Выкл."};

    static int pausedPoll(Context context) {
        int value = context.getSharedPreferences(PREFS, MODE_PRIVATE).getInt(PAUSED_POLL, 0);
        return value < 0 || value >= PAUSED_POLL_LABELS.length ? 0 : value;
    }
    // Бит 0 — звук воспроизводит телефон (и отдаёт его в USB-гарнитуру очков),
    // биты 1-2 — усиление.
    static final int AUDIO_MODE_PHONE = 1;
    private static final String CHANNEL = "xreal.playback";

    static final class AudioTrack {
        final int ordinal;
        final String label;
        AudioTrack(int ordinal, String language, String title) {
            this.ordinal = ordinal;
            language = language == null ? "" : language;
            title = title == null ? "" : title;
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

        State withAudioTracks(List<AudioTrack> tracks, int selected) {
            return new State(id, title, detail, phase, position, duration, volume, width, height,
                    seekable, tracks, selected, sourceWidth, sourceHeight, audioFlags, playlist, episode, mime);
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
    private volatile PhoneAudio phoneAudio;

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
                if (intent.getBooleanExtra("audioSettings", false)) applyPhoneAudioSettings();
                else if (volumeKey != 0) adjustPhoneButton(volumeKey);
                else if (track >= 0) {
                    State state = current;
                    if (state != null && active.episode == intent.getIntExtra("episode", -1)
                            && (state.phase == PLAYING || state.phase == PAUSED)
                            && state.audioTracks.stream().anyMatch(audio -> audio.ordinal == track)) {
                        active.requestedAudioTrack = track;
                        active.phoneAudioRetryAt = 0;
                        active.phoneAudioRetryWindow = 0;
                        if (phoneAudio == null) {
                            active.phoneAudioFailed = false;
                            syncPhoneAudio(active, state, state);
                        } else {
                            phoneAudio.selectTrack(track);
                        }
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
        session.sendStatus(current);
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
        if ("RESUME".equals(command) && !resumingFromHold && current != null && current.phoneOutput
                && current.phase == PAUSED && (phoneAudio == null || !phoneAudio.isAlignedReady())) {
            // The phone's audio is not ready at the paused position (released after a long
            // pause, or still seeking): keep the video paused until it is, then start both.
            Log.i("XrealStream", "resume held until the audio is aligned");
            active.audioPausedAt = 0;
            active.holdOwn = true;
            active.holdUntil = SystemClock.elapsedRealtime() + RESYNC_HOLD_MS;
            active.holdForAudio = true;
            return;
        }
        if ("PAUSE".equals(command) || "RESUME".equals(command)) {
            active.requestedPhase = "PAUSE".equals(command) ? PAUSED : PLAYING;
            active.phaseRequestUntil = SystemClock.elapsedRealtime() + PHASE_REQUEST_TIMEOUT_MS;
            if (phoneAudio != null) phoneAudio.play(active.requestedPhase == PLAYING);
        } else if ("STOP".equals(command)) {
            closePhoneAudio();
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

    private boolean resumingFromHold;

    /**
     * How long the worker waits between status requests while paused (the user's setting).
     * Auto: 250 ms for the first 2 min of a pause, then 1 s, and 3 s once the audio is
     * released. Off: no requests while paused (the launcher has no timeout for a paused
     * player); a resume must then come from the phone.
     */
    private long pausedPollMs(long pausedSince) {
        switch (pausedPoll(this)) {
            case 1: return 250;
            case 2: return 1000;
            case 3: return 3000;
            case 4: return 10_000;
            case 5: return 24L * 3600_000;
            default:
                long paused = pausedSince == 0 ? 0 : SystemClock.elapsedRealtime() - pausedSince;
                return paused < PAUSED_FAST_POLL_MS ? 250 : paused < RELEASE_PAUSED_AUDIO_MS ? 1000 : 3000;
        }
    }

    private void resumeNow() {
        resumingFromHold = true;
        try {
            controlPlayback("RESUME");
        } finally {
            resumingFromHold = false;
        }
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

    private void applyPhoneAudioSettings() {
        if (phoneAudio == null) return;
        phoneAudio.setGain((audioMode(this) & 6) >> 1);
        phoneAudio.setPreferPhone(getSharedPreferences(PREFS, MODE_PRIVATE)
                .getBoolean(PREFER_PHONE_OUTPUT, false));
    }

    private void syncPhoneAudio(Session session, State state, State old) {
        MediaItem item = session.phoneMedia;
        long now = SystemClock.elapsedRealtime();
        if (!state.phoneOutput || state.phase < PLAYING || state.phase >= ENDED || item == null || session.stop) {
            closePhoneAudio();
            return;
        }
        boolean pendingResume = now < session.phaseRequestUntil && session.requestedPhase == PLAYING;
        // Resumed on the glasses' temple (not by us) while the audio is not ready at the paused
        // position: pause the video again at once and start both when the audio is aligned,
        // instead of letting the video run until the drift is large.
        PhoneAudio before = phoneAudio;
        boolean resumedUnaligned = old != null && old.phase == PAUSED && state.phase == PLAYING
                && !pendingResume && !session.holdForAudio && (before == null || !before.isAlignedReady());
        if (state.phase == PAUSED && !pendingResume) {
            if (session.audioPausedAt == 0) session.audioPausedAt = now;
            if (!session.holdForAudio && now - session.audioPausedAt >= RELEASE_PAUSED_AUDIO_MS) {
                closePhoneAudio();
                session.phoneAudioFailed = false;
                session.phoneAudioRetryAt = 0;
                session.phoneAudioRetryWindow = 0;
                return;
            }
        } else if (state.phase == PLAYING) {
            session.audioPausedAt = 0;
        }
        if (session.phoneAudioFailed || now < session.phoneAudioRetryAt) return;
        if (phoneAudio == null) {
            phoneAudio = new PhoneAudio(this, item, session.requestedAudioTrack, state.position,
                    (tracks, selected) -> {
                        if (active != session || current == null) return;
                        session.audioTracks = tracks.isEmpty() ? session.reportedTracks
                                : Collections.unmodifiableList(tracks);
                        if (selected >= 0) session.selectedAudioTrack = selected;
                        current = current.withAudioTracks(session.audioTracks, session.selectedAudioTrack);
                    }, (source, error) -> main.post(() -> recoverPhoneAudio(session, source, error)));
            applyPhoneAudioSettings();
        }
        if (session.phaseRequestUntil != 0 && session.requestedPhase == state.phase) {
            Log.d("XrealStream", (state.phase == PAUSED ? "PAUSE" : "RESUME") + " confirmed in "
                    + (now - session.phaseRequestUntil + PHASE_REQUEST_TIMEOUT_MS) + " ms");
            session.phaseRequestUntil = 0;
        }
        boolean pendingPause = now < session.phaseRequestUntil && session.requestedPhase == PAUSED;
        if (old != null && Math.abs(state.position - old.position) > 1200) session.seekRequestUntil = 0;
        if (Math.abs(state.position - session.requestedPosition) < 350) session.seekRequestUntil = 0;
        boolean pendingSeek = now < session.seekRequestUntil;
        // A resume is started on the phone when it is sent, not when the glasses confirm it.
        boolean shouldPlay = (state.phase == PLAYING || pendingResume) && !pendingPause && !pendingSeek;
        phoneAudio.play(shouldPlay && !resumedUnaligned);
        if (resumedUnaligned || (!pendingPause && !pendingSeek && !(pendingResume && state.phase == PAUSED)
                && phoneAudio.sync(state.position, now, state.seekable, state.phase == PAUSED)
                && !session.holdForAudio)) {
            // Far out of sync while playing: pause the glasses, align the audio, start both.
            Log.i("XrealStream", "resync: pausing the video until the audio is aligned");
            session.holdOwn = true;
            session.holdUntil = now + RESYNC_HOLD_MS;
            session.holdForAudio = true;
            session.requestedPhase = PAUSED;
            session.phaseRequestUntil = now + PHASE_REQUEST_TIMEOUT_MS;
            phoneAudio.play(false);
            session.command("PAUSE");
        }
    }

    private void recoverPhoneAudio(Session session, PhoneAudio source, PlaybackException error) {
        if (active != session || current == null || !current.phoneOutput || phoneAudio != source) return;
        closePhoneAudio();
        long now = SystemClock.elapsedRealtime();
        if (now >= session.phoneAudioRetryWindow) {
            session.phoneAudioRetryWindow = now + AUDIO_RETRY_WINDOW_MS;
            session.phoneAudioRetries = 0;
        }
        switch (error.errorCode) {
            case PlaybackException.ERROR_CODE_IO_UNSPECIFIED:
            case PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED:
            case PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT:
            case PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED:
            case PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED:
                if (session.phoneAudioRetries < 2) {
                    session.phoneAudioRetryAt = now + 400L * ++session.phoneAudioRetries;
                    Log.i("XrealStream", "Reopening audio after " + error.getErrorCodeName());
                    return;
                }
                break;
        }
        session.phoneAudioFailed = true;
        Toast.makeText(this, "Android не смог воспроизвести аудиодорожку", Toast.LENGTH_LONG).show();
    }

    private void keepCpuAwake(boolean awake) {
        if (playbackWakeLock == null || playbackWakeLock.isHeld() == awake) return;
        if (awake) playbackWakeLock.acquire();
        else playbackWakeLock.release();
    }

    /**
     * A live session polls the glasses, and that polling has to run while the phone sleeps, so the
     * worker keeps the CPU awake. The exception is a paused session with the paused poll switched
     * off ("Выкл."): there is nothing to poll, and a PARTIAL_WAKE_LOCK then only keeps the phone out
     * of deep sleep until the user comes back. Resume in that mode comes from the phone, as the
     * setting says.
     */
    private boolean needsCpuAwake(int phase) {
        if (phase == PAUSED) return pausedPoll(this) != 5;
        return phase < ENDED;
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

    private void update(Session session, State incoming) {
        main.post(() -> {
            if (active != session) return;
            State state = incoming.withAudioTracks(session.audioTracks, session.selectedAudioTrack);
            if (state.phase == ENDED && moveEpisode(1)) return;
            State old = current;
            current = state;
            // A resume pressed on the glasses still needs status polling while the phone screen is off.
            keepCpuAwake(needsCpuAwake(state.phase));
            syncPhoneAudio(session, state, old);
            session.sendStatus(state);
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
        final Uri audioUri;
        final List<Uri> playlist;
        final int episode;
        final long startMs;
        long restartPosition = -1;
        boolean resumedByReopening;
        final ResultReceiver statusReceiver;
        int requestedAudioTrack, selectedAudioTrack;
        volatile MediaItem phoneMedia;
        final LinkedBlockingQueue<String> commands = new LinkedBlockingQueue<>(16);
        volatile boolean cancelled, stop;
        /** Started paused; resume once the phone's audio is ready (or after AUDIO_HOLD_MS) */
        volatile boolean holdForAudio;
        /** The hold was started by us (resume or resync), not the start of the session */
        volatile boolean holdOwn;
        volatile long holdUntil;
        volatile Thread thread;
        volatile DatagramSocket discovery;
        volatile Socket control;
        BufferedReader controlInput;
        boolean persistentControl;
        volatile InetAddress glasses;
        InetAddress phone;
        Network directNetwork;
        int controlPort = 8764;   // the glasses' launcher; a local port when the USB Tunnel carries it
        long position, duration;
        long volumeRequestUntil, seekRequestUntil, requestedPosition, phaseRequestUntil;
        int requestedPhase;
        volatile int audioFlags;
        boolean phoneAudioFailed;
        long audioPausedAt, phoneAudioRetryAt, phoneAudioRetryWindow;
        int phoneAudioRetries;
        int requestedVolume;
        int volume = 80, width, height;
        int sourceWidth, sourceHeight;
        String conversion;
        boolean seekable;
        List<AudioTrack> audioTracks = Collections.emptyList();
        List<AudioTrack> reportedTracks = Collections.emptyList();
        boolean reportedTracksLoaded;
        /** App mirroring: the last attempt broke (not stopped by the user), start it again */
        volatile boolean appReconnect;

        Session(Intent intent) {
            id = intent.getStringExtra("id");
            statusReceiver = intent.getParcelableExtra("status");
            title = intent.getStringExtra("title");
            mime = intent.getStringExtra("mime");
            uri = intent.getData();
            // Separate sound for a video-only source (YouTube adaptive streams): the glasses
            // get the video, the phone plays this.
            android.os.Parcelable audio = intent.getParcelableExtra("audio");
            audioUri = audio instanceof Uri ? (Uri)audio : null;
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
            // -1 auto, 0 off, N seconds ahead; sent by the Kodi add-on, stored for later sessions
            int buffer = intent.getIntExtra("buffer", Integer.MIN_VALUE);
            if (buffer != Integer.MIN_VALUE) RemoteMedia.setBufferSeconds(buffer);
        }

        Session(Session previous, int episode) {
            id = previous.id;
            statusReceiver = previous.statusReceiver;
            playlist = previous.playlist;
            this.episode = episode;
            uri = playlist.get(episode);
            title = AndroidMedia.displayName(StreamService.this, uri);
            mime = previous.mime;
            audioUri = null;
            startMs = 0;
        }

        void sendStatus(State state) {
            if (statusReceiver == null) return;
            Bundle status = new Bundle();
            status.putLong("position", state.position);
            status.putInt("phase", state.phase);
            statusReceiver.send(state.phase, status);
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
                    Collections.emptyList(), 0, sourceWidth, sourceHeight, audioFlags, playlist, episode, mime);
        }

        private void loadReportedTracks() throws IOException {
            List<AudioTrack> tracks = new ArrayList<>();
            for (int index = 0; index <= 32 && !stop && commands.isEmpty(); index++) {
                String reply = transact("TRACKS", " " + index);
                if ("TRACKS WAIT".equals(reply)) return;
                if ("TRACKS END".equals(reply) || reply.startsWith("ERR ")) {
                    reportedTracksLoaded = true;
                    main.post(() -> {
                        if (active != this || current == null) return;
                        reportedTracks = Collections.unmodifiableList(tracks);
                        if (audioTracks.isEmpty()) {
                            audioTracks = reportedTracks;
                            current = current.withAudioTracks(audioTracks, selectedAudioTrack);
                        }
                    });
                    return;
                }
                String[] fields = reply.split(" ", -1);
                if (fields.length != 4 || !"TRACKS".equals(fields[0])) {
                    reportedTracksLoaded = true;
                    return;
                }
                try {
                    tracks.add(new AudioTrack(Integer.parseInt(fields[1]), decodeLabel(fields[2]),
                            decodeLabel(fields[3])));
                } catch (IllegalArgumentException e) {
                    reportedTracksLoaded = true;
                    return;
                }
            }
        }

        private MediaHttp.Media prepareMedia() throws IOException, InterruptedException {
            String app = AppMirror.packageOf(uri);
            if (app != null) {
                update(this, state(CONNECTING, "Запускаю приложение на виртуальном экране"));
                return new AppMirror(StreamService.this, app);
            }
            if (conversion == null) return AndroidMedia.open(StreamService.this, uri, mime);
            update(this, state(CONNECTING, "SCALE".equals(conversion)
                    ? "Готовлю видео в 1080p на телефоне" : "Преобразую кодек в H.264"));
            MediaItem item = VideoFormat.item(uri, mime);
            VideoFormat format = VideoFormat.probe(StreamService.this, item);
            if (stop) throw new InterruptedException();
            if (format == null) throw new IOException("Video format");
            sourceWidth = format.width;
            sourceHeight = format.height;
            ScaledMedia media = new ScaledMedia(StreamService.this, main, item, format, wireId, 0);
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
            boolean app = AppMirror.packageOf(uri) != null;
            int reconnects = 0;
            try {
                while (!stop) {
                    parkControl();
                    persistentControl = true;
                    wireId = UUID.randomUUID().toString().replace("-", "");
                    appReconnect = false;
                    long attemptStart = SystemClock.elapsedRealtime();
                    String retry = runAttempt();
                    if (retry == null && app && appReconnect && !stop && !cancelled) {
                        // A mirrored app should not just vanish from the glasses: start it again,
                        // a few times in a row at most (a session that ran 30 s resets the count).
                        if (SystemClock.elapsedRealtime() - attemptStart > 30000) reconnects = 0;
                        if (++reconnects <= 5) {
                            Log.i("XrealStream", "app stream lost, reconnecting (" + reconnects + ")");
                            update(this, state(CONNECTING, "Связь прервалась, переподключаю…"));
                            for (int i = 0; i < 15 && !stop; i++) Thread.sleep(100);
                            continue;
                        }
                    }
                    if (retry == null) break;
                    if (!REOPEN_AFTER_PAUSE.equals(retry)) conversion = retry;
                }
            } catch (InterruptedException ignored) {
                Thread.interrupted();
            } finally {
                parkControl();
                thread = null;
            }
        }

        private String runAttempt() {
            boolean launched = false;
            boolean terminal = false;
            long pausedSince = 0, recoverUntil = 0;
            Future<?> locating = locator.submit(() -> {
                findGlasses();
                return null;
            });
            String failure = conversion == null
                    ? "Не удалось открыть источник видео" : "Телефон не смог подготовить поток H.264";
            try (MediaHttp.Media media = prepareMedia();
                 MediaHttp http = new MediaHttp(media, wireId)) {
                if (stop) return null;
                boolean app = media instanceof AppMirror;
                MediaItem item = VideoFormat.item(uri, mime);
                // An app plays its own sound on the phone; the glasses get only its picture.
                phoneMedia = app ? null : audioUri != null ? MediaItem.fromUri(audioUri)
                        : conversion != null ? item : item.buildUpon().setUri(http.localUrl()).build();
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
                // Start paused: the glasses show the first frame and wait until the phone's
                // audio is prepared at the same position, then both start together. Starting
                // the video at once left the audio ~0.5-1 s behind and the sync then seeked it
                // twice (two audible hiccups at every start).
                String start = app ? " 0 0 0 LIVE"
                        : " " + (restartPosition >= 0 ? restartPosition : startMs) + " 0 1";
                holdForAudio = !app;
                do {
                    try {
                        reply = transact("START", start);
                    } catch (IOException e) {
                        if (stop) throw e;
                        reply = transact("START", start);
                    }
                    if (persistentControl && "ERR invalid".equals(reply)) {
                        closeControl();
                        persistentControl = false;
                        reply = transact("START", start);
                    }
                    if (!"ERR busy".equals(reply)) break;
                    if (stop || SystemClock.elapsedRealtime() >= timeout) throw new IOException("Очки заняты");
                    Thread.sleep(150);
                } while (true);
                Log.i("XrealStream", "START" + start + " -> " + reply);
                if (app && reply.startsWith("ERR invalid"))
                    throw new IOException("Обновите XREAL Launcher на очках: он не знает режим приложения");
                if (!reply.startsWith("OK ")) throw new IOException("Очки не запустили плеер");
                if (reply.split(" ").length < 9) {
                    // The legacy launcher answers once and then closes the socket.
                    persistentControl = false;
                    closeControl();
                }
                launched = true;
                acceptStatus(reply);
                failure = "Связь с очками потеряна";
                long lastResponse = SystemClock.elapsedRealtime();
                int phase = CONNECTING;
                boolean firstFrame = true;
                String retryCommand = null;
                int fastPolls = 0;
                int expectedPhase = -1;
                long phasePollUntil = 0;
                while (!stop) {
                    String queued = commands.poll(SystemClock.elapsedRealtime() < phasePollUntil ? 30 :
                            retryCommand != null || fastPolls > 0 ? 100 :
                            phase == CONNECTING ? 180 : phase == PAUSED ? pausedPollMs(pausedSince) : (audioFlags & 1) != 0 ? 320 : 550,
                            java.util.concurrent.TimeUnit.MILLISECONDS);
                    if (stop) break;
                    if (queued == null) queued = retryCommand;
                    retryCommand = null;
                    if (fastPolls > 0) fastPolls--;
                    String operation = "STATUS", argument = "";
                    if (queued != null) {
                        int space = queued.indexOf(' ');
                        operation = space < 0 ? queued : queued.substring(0, space);
                        if ("PAUSE".equals(operation) || "RESUME".equals(operation)) {
                            expectedPhase = "PAUSE".equals(operation) ? PAUSED : PLAYING;
                            if (expectedPhase == PLAYING && pausedSince != 0 &&
                                    SystemClock.elapsedRealtime() - pausedSince >= REOPEN_AFTER_PAUSE_MS) {
                                recoverUntil = SystemClock.elapsedRealtime() + RESUME_RECOVERY_WINDOW_MS;
                            }
                            phasePollUntil = SystemClock.elapsedRealtime() + 450;
                        } else if ("SEEK".equals(operation)) {
                            fastPolls = 4;
                        }
                        if (space >= 0) argument = queued.substring(space);
                    }
                    try {
                        reply = transact(operation, argument);
                        lastResponse = SystemClock.elapsedRealtime();
                        if (!reply.startsWith("OK ")) continue;
                        boolean playingReply = reply.startsWith("OK " + PLAYING + " ");
                        if (phase == PAUSED && pausedSince != 0 && playingReply &&
                                lastResponse - pausedSince >= REOPEN_AFTER_PAUSE_MS) {
                            recoverUntil = lastResponse + RESUME_RECOVERY_WINDOW_MS;
                        }
                        if ((reply.startsWith("OK " + ERROR + " ") || reply.startsWith("OK " + ENDED + " ")) &&
                                canReopenAfterPause(recoverUntil)) {
                            terminal = true;
                            return reopenAfterPause();
                        }
                        if (conversion == null && reply.startsWith("OK " + ERROR + " ")) {
                            String retry = transact("RETRY", "");
                            if ("RETRY SCALE".equals(retry) || "RETRY CODEC".equals(retry)) {
                                terminal = true;
                                return retry.substring("RETRY ".length());
                            }
                        }
                        int previousPhase = phase;
                        phase = acceptStatus(reply);
                        if (phase == PAUSED && previousPhase != PAUSED) pausedSince = lastResponse;
                        else if (phase == PLAYING) pausedSince = 0;
                        if (phase == expectedPhase) phasePollUntil = 0;
                        if (firstFrame && (phase == PLAYING || phase == PAUSED) && width > 0 && height > 0) {
                            firstFrame = false;
                            holdUntil = SystemClock.elapsedRealtime() + AUDIO_HOLD_MS;
                            Log.i("XrealStream", "First frame: " + width + "x" + height);
                        }
                        if (holdForAudio && !firstFrame && phase == PAUSED) {
                            PhoneAudio audio = phoneAudio;
                            boolean userPaused = !holdOwn && SystemClock.elapsedRealtime() < phaseRequestUntil
                                    && requestedPhase == PAUSED;
                            boolean aligned = audio != null && audio.isAlignedReady();
                            if (userPaused) {
                                holdForAudio = false;
                            } else if (aligned || SystemClock.elapsedRealtime() >= holdUntil) {
                                holdForAudio = false;
                                Log.i("XrealStream", "audio " + (aligned ? "aligned" : "not ready in time")
                                        + ": starting the video");
                                main.post(() -> {
                                    if (active != this) return;
                                    holdOwn = false;
                                    resumeNow();
                                });
                            }
                        } else if (phase == PLAYING && !holdOwn) {
                            holdForAudio = false;
                        }
                        if (media instanceof ScaledMedia) ((ScaledMedia) media).setPaused(phase == PAUSED);
                        if (phase >= ENDED) {
                            // The player quitting on its own (long press) is the user's choice;
                            // an error or the phone's stream running dry is not.
                            if (media instanceof AppMirror &&
                                    (phase == ERROR || ((AppMirror) media).streamEnded())) appReconnect = true;
                            terminal = true;
                            return null;
                        }
                        if (!reportedTracksLoaded && phase != CONNECTING && commands.isEmpty()) {
                            loadReportedTracks();
                        }
                    } catch (IOException e) {
                        retryCommand = queued;
                        if (SystemClock.elapsedRealtime() - lastResponse >= 6000) {
                            if (canReopenAfterPause(recoverUntil)) {
                                terminal = true;
                                try { transact("STOP", ""); } catch (IOException ignored) {}
                                return reopenAfterPause();
                            }
                            throw new IOException("Связь с очками потеряна");
                        }
                    }
                }
                if (launched) {
                    try { transact("STOP", ""); } catch (IOException ignored) {}
                    launched = false;
                }
            } catch (InterruptedException ignored) {
                Thread.interrupted();
            } catch (IOException | RuntimeException e) {
                Log.i("XrealStream", "attempt failed: " + failure + " / "
                        + e.getClass().getSimpleName() + ": " + e.getMessage());
                // Root refused or the launcher is too old will not fix itself; anything else may.
                if (AppMirror.packageOf(uri) != null && !(e.getMessage() != null &&
                        (e.getMessage().contains("root") || e.getMessage().contains("Обновите")))) appReconnect = true;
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

        private boolean canReopenAfterPause(long recoverUntil) {
            return !stop && !resumedByReopening && seekable && position > 0 && duration - position > 5000 &&
                    SystemClock.elapsedRealtime() < recoverUntil;
        }

        private String reopenAfterPause() {
            resumedByReopening = true;
            restartPosition = position;
            reportedTracksLoaded = false;
            Log.i("XrealStream", "Reopening video after a long pause at " + restartPosition + " ms");
            return REOPEN_AFTER_PAUSE;
        }

        private void findGlasses() throws IOException {
            directNetwork = null;
            controlPort = 8764;
            // USB Tunnel (glasses setting, off by default): use it when the glasses offer it;
            // anything else keeps the USB network path below.
            int tunnelSource = XBulk.mode(StreamService.this);
            // "Installed and listening" — a bind probe on the daemon's control port: no packets,
            // no stream to the glasses, works while the glasses have their tunnel switched off.
            boolean daemon = tunnelSource != XBulk.MODE_APP && XBulk.daemonRunning();
            XBulk.applyMode(StreamService.this, daemon);
            if (daemon && XBulk.launcherAnswers(XBulk.DAEMON_CONTROL_PORT, 2000)) {
                // rooted phone: the cast-cancel module's daemon already holds the tunnel
                phone = glasses = XBulk.LOOPBACK4;
                controlPort = XBulk.DAEMON_CONTROL_PORT;
                Log.i("XrealStream", "Using the USB tunnel (phone daemon)");
                return;
            }
            if (tunnelSource == XBulk.MODE_MODULE) {
                // Chosen by hand and not linked right now (glasses' tunnel off or the daemon
                // starting): go over the USB network, never claim the interface — that is the
                // daemon's job and two owners would only take it from each other.
                Log.i("XrealStream", "USB tunnel: the root module is not linked, using the USB network");
            } else {
                // With the daemon installed the app never touches USB itself (no permission dialog).
                XBulk tunnel = daemon ? null : XBulk.link(StreamService.this);
                if (tunnel != null && tunnel.waitForLauncher(2000)) {
                    phone = glasses = InetAddress.getLoopbackAddress();
                    controlPort = tunnel.controlPort();
                    Log.i("XrealStream", "Using the USB tunnel");
                    return;
                }
            }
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
                    socket.connect(new InetSocketAddress(glasses, controlPort), 1500);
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
                audioFlags = AUDIO_MODE_PHONE;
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
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte)Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        }
        return new String(bytes, StandardCharsets.UTF_8).replace("\uFFFD", "").trim();
    }

    static InetAddress usbAddress(InetAddress peer) throws IOException {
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
