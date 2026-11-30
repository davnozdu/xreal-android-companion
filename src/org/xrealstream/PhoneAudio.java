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
    private long lastSeekAt, resumedAt;
    private float speed = 1f;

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
        player = new ExoPlayer.Builder(context, renderers).build();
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

    void sync(long position, long now, boolean seekable, boolean paused) {
        // position is the video position on the glasses as of this status (the launcher
        // extrapolates it to the reply time). A seek while paused is silent, so match
        // closely then; while playing, large offsets seek and small ones are pulled in
        // by playing the audio a few percent faster or slower, without a gap.
        boolean ready = trackReady && player.getPlaybackState() == Player.STATE_READY;
        if (paused || !ready || now - resumedAt < 900) setSpeed(1f);
        if (!ready || (!paused && now - resumedAt < 900)) return;
        long drift = player.getCurrentPosition() - position;
        long tolerance = paused ? 60 : 600;
        long seekInterval = paused ? 650 : 2000;
        if (seekable && player.isCurrentMediaItemSeekable() &&
                Math.abs(drift) > tolerance && now - lastSeekAt > seekInterval) {
            Log.i(TAG, "seek " + player.getCurrentPosition() + " -> " + position);
            player.seekTo(position);
            lastSeekAt = now;
            setSpeed(1f);
            return;
        }
        if (paused || now - lastSeekAt < 900) return;
        long magnitude = Math.abs(drift);
        if (magnitude <= 15) setSpeed(1f);
        else if (magnitude > 40 || speed != 1f) {
            // Audio behind the video (drift < 0) plays faster; 8% for large offsets.
            float step = magnitude > 250 ? 0.08f : 0.04f;
            setSpeed(drift < 0 ? 1f + step : 1f - step);
        }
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
    }

    private void updateReady() {
        readyToStart = !closed && trackReady && player.getPlaybackState() == Player.STATE_READY;
    }

    /** Any thread: the worker waits for this before letting the glasses start the video. */
    boolean isReadyToStart() {
        return readyToStart;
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
