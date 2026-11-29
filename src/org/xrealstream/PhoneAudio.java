package org.xrealstream;

import android.content.Context;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import java.util.ArrayList;
import java.util.List;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Format;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.audio.ForwardingAudioSink;
import androidx.media3.exoplayer.ExoPlayer;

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
    private int track;
    private final TracksListener tracksListener;
    private final Runnable onError;
    private boolean trackReady, playing, closed;
    private long lastSeekAt;

    private static final String TAG = "XSPA";

    interface TracksListener {
        void onTracks(List<StreamService.AudioTrack> tracks, int selected);
    }

    PhoneAudio(Context context, MediaItem item, int track, long position, TracksListener tracksListener, Runnable onError) {
        this.track = track;
        this.onError = onError;
        this.tracksListener = tracksListener;
        DefaultRenderersFactory renderers = new DefaultRenderersFactory(context) {
            @Override protected AudioSink buildAudioSink(Context context, boolean floatOutput, boolean playbackParams) {
                AudioSink sink = new DefaultAudioSink.Builder(context)
                        .setAudioProcessors(new AudioProcessor[]{gain})
                        .setEnableAudioTrackPlaybackParams(playbackParams)
                        .build();
                // Send decoded PCM through the gain stage on every output.
                return new ForwardingAudioSink(sink) {
                    @Override public boolean supportsFormat(Format format) {
                        return getFormatSupport(format) != SINK_FORMAT_UNSUPPORTED;
                    }

                    @Override public int getFormatSupport(Format format) {
                        return androidx.media3.common.MimeTypes.AUDIO_RAW.equals(format.sampleMimeType)
                                ? super.getFormatSupport(format) : SINK_FORMAT_UNSUPPORTED;
                    }
                };
            }
        };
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
        player.setPlayWhenReady(play && trackReady);
    }

    void sync(long position, long now, boolean seekable, boolean paused) {
        long tolerance = paused ? 50 : 600;
        if (seekable && player.isCurrentMediaItemSeekable() &&
                Math.abs(player.getCurrentPosition() - position) > tolerance && now - lastSeekAt > 650) {
            Log.i(TAG, "seek " + player.getCurrentPosition() + " -> " + position);
            player.seekTo(position);
            lastSeekAt = now;
        }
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
        int selected = 0;
        trackReady = !hasAudio || (target != null && target.isTrackSelected(targetIndex));
        if (trackReady && target != null) {
            selected = targetOrdinal;
        } else if (target != null) {
            player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                    .setOverrideForType(new TrackSelectionOverride(target.getMediaTrackGroup(), targetIndex))
                    .build());
        }
        // Keep the last confirmed label while Media3 applies the override.
        tracksListener.onTracks(available, trackReady ? selected : -1);
        play(playing);
        if (hasAudio && target == null) onError.run();
    }

    @Override public void onPlayerError(PlaybackException error) {
        Log.i(TAG, "error " + error.getErrorCodeName() + ": " + error.getMessage());
        onError.run();
    }

    void close() {
        closed = true;
        audioManager.unregisterAudioDeviceCallback(devices);
        player.removeListener(this);
        player.release();
    }
}
