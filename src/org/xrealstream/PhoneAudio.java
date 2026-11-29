package org.xrealstream;

import android.content.Context;
import android.media.audiofx.LoudnessEnhancer;
import android.util.Log;
import android.widget.Toast;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.exoplayer.ExoPlayer;

/** Continuous audio output through the Android audio system. Runs on the service's main thread. */
final class PhoneAudio implements Player.Listener {
    private final Context context;
    private final ExoPlayer player;
    private boolean closed;
    private final int track;
    private final Runnable onError;
    private LoudnessEnhancer enhancer;
    private int gain;
    private boolean trackReady, playing;
    private boolean boostReported;
    private long lastSeekAt;

    /**
     * Аудиовыход не выбирается вручную: маршрут решает Android.
     * Воткнуты очки — звук уходит в USB-гарнитуру (динамики очков), подключены
     * наушники — в них, иначе в динамик телефона. Раньше здесь выбиралось
     * BLE/A2DP/динамик вручную, и USB-гарнитура не попадала в список вовсе,
     * поэтому звук в очках не появлялся без отдельной кнопки.
     */
    private static final String TAG = "XSPA";

    PhoneAudio(Context context, MediaItem item, int track, long position, Runnable onError) {
        this.context = context;
        this.track = track;
        this.onError = onError;
        trackReady = false;
        player = new ExoPlayer.Builder(context).build();
        player.setAudioAttributes(AudioAttributes.DEFAULT, true);
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build());
        player.addListener(this);
        player.setMediaItem(item, Math.max(0, position));
        player.prepare();
        Log.i(TAG, "init track=" + track + " ready=" + trackReady + " position=" + position
                + " uri=" + item.localConfiguration.uri);
    }

    void play(boolean play) {
        playing = play;
        player.setPlayWhenReady(play && trackReady);
        Log.i(TAG, "play=" + play + " trackReady=" + trackReady + " state=" + player.getPlaybackState()
                + " pwrd=" + player.getPlayWhenReady() + " pos=" + player.getCurrentPosition());
    }

    void sync(long position, long now, boolean seekable) {
        if (seekable && player.isCurrentMediaItemSeekable() &&
                Math.abs(player.getCurrentPosition() - position) > 600 && now - lastSeekAt > 650) {
            Log.i(TAG, "seek " + player.getCurrentPosition() + " -> " + position);
            player.seekTo(position);
            lastSeekAt = now;
        }
    }

    void setGain(int gain) {
        if (this.gain == gain) return;
        this.gain = gain;
        applyGain(player.getAudioSessionId());
    }

    @Override public void onPlaybackStateChanged(int state) {
        Log.i(TAG, "state=" + state + " pos=" + player.getCurrentPosition());
    }

    @Override public void onTracksChanged(Tracks tracks) {
        for (Tracks.Group group : tracks.getGroups()) {
            for (int i = 0; i < group.length; i++) {
                Log.i(TAG, "track type=" + group.getType() + " fmt=" + group.getTrackFormat(i).sampleMimeType
                        + " ch=" + group.getTrackFormat(i).channelCount + " rate=" + group.getTrackFormat(i).sampleRate
                        + " supported=" + group.isTrackSupported(i) + " selected=" + group.isTrackSelected(i));
            }
        }
        if (tracks.isEmpty() || trackReady) return;
        Log.i(TAG, "tracks changed, want=" + track);
        if (track > 0) {
            int ordinal = 0;
            for (Tracks.Group group : tracks.getGroups()) {
                if (group.getType() != C.TRACK_TYPE_AUDIO) continue;
                ordinal++;
                if (ordinal != track) continue;
                for (int i = 0; i < group.length; i++) {
                    if (!group.isTrackSupported(i)) continue;
                    select(group, i);
                    return;
                }
                break;
            }
        }
        // По умолчанию (и если выбранной дорожки нет) играем первую доступную:
        // контейнерная «дорожка по умолчанию» иногда оказывается пустой.
        boolean anyAudio = false;
        for (Tracks.Group group : tracks.getGroups()) {
            if (group.getType() != C.TRACK_TYPE_AUDIO) continue;
            anyAudio = true;
            for (int i = 0; i < group.length; i++) {
                if (!group.isTrackSupported(i)) continue;
                Log.i(TAG, "first supported audio track, index " + i);
                select(group, i);
                return;
            }
        }
        if (!anyAudio) {
            // Видео без звука — играем молча, это не ошибка.
            Log.i(TAG, "no audio tracks in the stream");
            trackReady = true;
            play(playing);
            return;
        }
        Log.i(TAG, "no supported audio track at all");
        onError.run();
    }

    private void select(Tracks.Group group, int index) {
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                .setOverrideForType(new TrackSelectionOverride(group.getMediaTrackGroup(), index)).build());
        trackReady = true;
        Log.i(TAG, "selected audio track index=" + index);
        play(playing);
    }

    @Override public void onAudioSessionIdChanged(int id) {
        Log.i(TAG, "audio session " + id);
        applyGain(id);
    }

    private void applyGain(int id) {
        if (enhancer != null) {
            enhancer.release();
            enhancer = null;
        }
        if (gain == 0 || id == C.AUDIO_SESSION_ID_UNSET) return;
        try {
            enhancer = new LoudnessEnhancer(id);
            enhancer.setTargetGain(gain * 600);
            enhancer.setEnabled(true);
        } catch (RuntimeException e) {
            if (!boostReported) {
                boostReported = true;
                Toast.makeText(context, "Усиление недоступно на аудиовыходе Android",
                        Toast.LENGTH_SHORT).show();
            }
        }
    }

    @Override public void onPlayerError(PlaybackException error) {
        Log.i(TAG, "error " + error.getErrorCodeName() + ": " + error.getMessage());
        onError.run();
    }

    void close() {
        closed = true;
        player.removeListener(this);
        if (enhancer != null) enhancer.release();
        player.release();
    }
}
