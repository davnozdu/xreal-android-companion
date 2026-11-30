package org.xrealstream;

import android.content.Context;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import java.util.ArrayList;
import java.util.List;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.Format;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider;
import androidx.media3.exoplayer.audio.ForwardingAudioSink;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;

/** Continuous audio output through the Android audio system. Runs on the service's main thread. */
final class PhoneAudio implements Player.Listener {
    private final ExoPlayer player;
    private final PcmGain gain = new PcmGain();
    private final AudioManager audioManager;
    private boolean preferPhone;
    private final AudioDeviceCallback devices = new AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(AudioDeviceInfo[] added) { updateOutput(); }
        @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) { updateOutput(); }
    };
    private int track, lastReportedTrack = -1;
    private final TracksListener tracksListener;
    private final java.util.function.BiConsumer<PhoneAudio, PlaybackException> onError;
    private boolean trackReady, playing, closed;
    /** Prepared at the requested position with the track chosen: starting now is immediate */
    private volatile boolean readyToStart;
    /** Paused, prepared and within 150 ms of the glasses' position: a resume starts in sync */
    private volatile boolean alignedReady;
    private long lastSeekAt, resumedAt;
    private float speed = 1f;
    private boolean seekPending, seekWhilePlaying;
    private long settledAt, seekLatency = 300;

    private static final String TAG = "XSPA";

    interface TracksListener {
        void onTracks(List<StreamService.AudioTrack> tracks, int selected);
    }

    PhoneAudio(Context context, MediaItem item, int track, long position, TracksListener tracksListener,
               java.util.function.BiConsumer<PhoneAudio, PlaybackException> onError) {
        this.track = track;
        this.onError = onError;
        this.tracksListener = tracksListener;
        DefaultRenderersFactory renderers = new DefaultRenderersFactory(context) {
            @Override protected AudioSink buildAudioSink(Context context, boolean floatOutput, boolean playbackParams) {
                AudioSink sink = new DefaultAudioSink.Builder(context)
                        .setAudioProcessors(new AudioProcessor[]{gain})
                        .setAudioTrackBufferSizeProvider(new DefaultAudioTrackBufferSizeProvider.Builder()
                                .setMinPcmBufferDurationUs(120_000)
                                .setMaxPcmBufferDurationUs(300_000)
                                .build())
                        .setEnableAudioTrackPlaybackParams(playbackParams)
                        .build();
                return new ForwardingAudioSink(sink) {
                    @Override public boolean supportsFormat(Format format) {
                        return getFormatSupport(format) != SINK_FORMAT_UNSUPPORTED;
                    }

                    @Override public int getFormatSupport(Format format) {
                        // Decoded PCM runs through the gain stage on every Android output.
                        return MimeTypes.AUDIO_RAW.equals(format.sampleMimeType)
                                ? super.getFormatSupport(format) : SINK_FORMAT_UNSUPPORTED;
                    }
                };
            }
        }.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON);
        // Start on a quarter second of sound (0.5 s after a rebuffer) instead of ExoPlayer's
        // 2.5 s: network sources (YouTube) otherwise took ~3.7 s to sound after every seek.
        player = new ExoPlayer.Builder(context, renderers)
                .setLoadControl(new DefaultLoadControl.Builder()
                        .setBufferDurationsMs(2000, 30_000, 250, 500)
                        .build())
                .build();
        audioManager = context.getSystemService(AudioManager.class);
        audioManager.registerAudioDeviceCallback(devices, new Handler(Looper.getMainLooper()));
        player.setAudioAttributes(AudioAttributes.DEFAULT, true);
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build());
        player.addListener(this);
        player.setMediaItem(item, Math.max(0, position));
        player.prepare();
    }

    void play(boolean play) {
        playing = play;
        boolean ready = play && trackReady;
        if (ready && !player.getPlayWhenReady()) resumedAt = SystemClock.elapsedRealtime();
        player.setPlayWhenReady(ready);
    }

    /**
     * position: the glasses' video position as of this status (the launcher extrapolates
     * it to the reply time). Paused: the audio is moved to it exactly (a seek then is
     * silent). Playing: small offsets are pulled in by playing a few percent faster or
     * slower; a large one returns true and the caller pauses the glasses until the audio
     * is aligned, because seeking a network source while the video runs takes 2-3 s and
     * never caught up (sound in bursts for ~10 s).
     */
    boolean sync(long position, long now, boolean seekable, boolean paused) {
        boolean ready = trackReady && player.getPlaybackState() == Player.STATE_READY;
        if (seekPending && now - lastSeekAt > 10_000) seekPending = false;
        if (!paused) alignedReady = false;
        if (seekPending || paused || !ready || now - resumedAt < 900) setSpeed(1f);
        if (seekPending || !ready) return false;
        long drift = player.getCurrentPosition() - position;
        if (paused) {
            if (Math.abs(drift) > 60 && seekable && player.isCurrentMediaItemSeekable() && now - lastSeekAt > 300) {
                Log.i(TAG, "align " + player.getCurrentPosition() + " -> " + position);
                player.seekTo(position);
                lastSeekAt = now;
                seekPending = true;
                alignedReady = false;
                return false;
            }
            alignedReady = Math.abs(drift) <= 150 || !seekable;
            return false;
        }
        if (now - resumedAt < 900 || now - settledAt < 900) return false;
        long magnitude = Math.abs(drift);
        if (magnitude > 600) return seekable && player.isCurrentMediaItemSeekable();
        if (magnitude <= 15) setSpeed(1f);
        else if (magnitude > 40 || speed != 1f) {
            // Audio behind the video (drift < 0) plays faster; 8% for large offsets.
            float step = magnitude > 250 ? 0.08f : 0.04f;
            setSpeed(drift < 0 ? 1f + step : 1f - step);
        }
        return false;
    }

    private void setSpeed(float value) {
        if (speed == value) return;
        speed = value;
        player.setPlaybackParameters(new PlaybackParameters(value));
    }

    void setGain(int level) {
        gain.setLevel(level);
    }

    void setPreferPhone(boolean preferred) {
        if (preferPhone == preferred) return;
        preferPhone = preferred;
        updateOutput();
    }

    private void updateOutput() {
        if (closed || !preferPhone) {
            if (!closed) player.setPreferredAudioDevice(null);
            return;
        }
        AudioDeviceInfo speaker = null;
        for (AudioDeviceInfo device : audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            int type = device.getType();
            if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    type == AudioDeviceInfo.TYPE_BLE_SPEAKER || type == AudioDeviceInfo.TYPE_HEARING_AID) {
                player.setPreferredAudioDevice(device);
                return;
            }
            if (type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) speaker = device;
        }
        player.setPreferredAudioDevice(speaker);
    }

    void selectTrack(int ordinal) {
        if (ordinal == track) return;
        track = ordinal;
        onTracksChanged(player.getCurrentTracks());
    }

    @Override public void onPlaybackStateChanged(int state) {
        updateReady();
        if (state == Player.STATE_READY && seekPending) {
            long now = SystemClock.elapsedRealtime();
            seekPending = false;
            settledAt = now;
            if (seekWhilePlaying) {
                // How long a seek takes to play again on this source (network or local file).
                long took = Math.min(3000, now - lastSeekAt);
                seekLatency = (seekLatency * 2 + took) / 3;
                Log.i(TAG, "seek ready in " + took + " ms, lead now " + seekLatency + " ms");
            }
        }
    }

    private void updateReady() {
        readyToStart = !closed && trackReady && player.getPlaybackState() == Player.STATE_READY;
    }

    /** Any thread: the worker waits for this before letting the glasses start the video. */
    boolean isReadyToStart() {
        return readyToStart;
    }

    /** Any thread: prepared at the glasses' paused position (updated by sync while paused). */
    boolean isAlignedReady() {
        return alignedReady;
    }

    @Override public void onTracksChanged(Tracks tracks) {
        if (tracks.isEmpty()) return;
        List<StreamService.AudioTrack> available = new ArrayList<>();
        Tracks.Group target = null;
        int targetIndex = 0, targetOrdinal = 0, ordinal = 0;
        boolean hasAudio = false;
        for (Tracks.Group group : tracks.getGroups()) {
            if (group.getType() != C.TRACK_TYPE_AUDIO) continue;
            hasAudio = true;
            for (int index = 0; index < group.length; index++) {
                ordinal++;
                if (!group.isTrackSupported(index)) continue;
                Format format = group.getTrackFormat(index);
                available.add(new StreamService.AudioTrack(ordinal, format.language, format.label));
                if (target == null || ordinal == track) {
                    target = group;
                    targetIndex = index;
                    targetOrdinal = ordinal;
                }
            }
        }
        if (target != null) {
            player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                    .setOverrideForType(new TrackSelectionOverride(target.getMediaTrackGroup(), targetIndex))
                    .build());
        }
        trackReady = !hasAudio || target != null;
        updateReady();
        int selected = target == null || target.isTrackSelected(targetIndex) ? targetOrdinal : -1;
        if (selected >= 0 && lastReportedTrack != selected) {
            Log.i(TAG, "Audio tracks available=" + available.size() + ", selected=" + selected);
            lastReportedTrack = selected;
        }
        tracksListener.onTracks(available, selected);
        play(playing);
        if (hasAudio && target == null) Log.w(TAG, "No supported decoded audio tracks");
    }

    @Override public void onPlayerError(PlaybackException error) {
        Log.i(TAG, "error " + error.getErrorCodeName() + ": " + error.getMessage());
        onError.accept(this, error);
    }

    void close() {
        closed = true;
        audioManager.unregisterAudioDeviceCallback(devices);
        player.removeListener(this);
        player.release();
    }
}
