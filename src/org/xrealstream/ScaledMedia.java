package org.xrealstream;

import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.util.Log;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.util.Clock;
import androidx.media3.effect.FrameDropEffect;
import androidx.media3.effect.Presentation;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.transformer.Composition;
import androidx.media3.transformer.DefaultAssetLoaderFactory;
import androidx.media3.transformer.DefaultDecoderFactory;
import androidx.media3.transformer.DefaultEncoderFactory;
import androidx.media3.transformer.EditedMediaItem;
import androidx.media3.transformer.EditedMediaItemSequence;
import androidx.media3.transformer.Effects;
import androidx.media3.transformer.EncoderSelector;
import androidx.media3.transformer.ExportException;
import androidx.media3.transformer.ExportResult;
import androidx.media3.transformer.InAppFragmentedMp4Muxer;
import androidx.media3.transformer.Transformer;
import androidx.media3.transformer.VideoEncoderSettings;
import com.google.common.collect.ImmutableList;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class ScaledMedia implements MediaHttp.Media {
    private static final int PART_MS = 6000, CACHE_PARTS = 8, MAX_OUTPUT_FPS = 30;
    private static final Pattern PART_PATH = Pattern.compile("/(init|part)-(\\d{1,8})\\.(?:mp4|m4s)");
    private final Context context;
    private final Handler main;
    private final MediaItem item;
    private final VideoFormat format;
    private final TrackGroup audioTrack;
    private final File directory;
    private final int parts;
    private final byte[] playlist;
    private final ExecutorService encoder = Executors.newSingleThreadExecutor();
    private final Map<Integer, CompletableFuture<Part>> cache = new LinkedHashMap<>(16, 0.75f, true);
    private volatile boolean closed;
    private volatile boolean paused;
    private Transformer current;

    ScaledMedia(Context context, Handler main, MediaItem item, VideoFormat format, String id, int track)
            throws IOException {
        if (format.durationMs <= 0 || format.durationMs > Integer.MAX_VALUE)
            throw new IOException("Duration unavailable");
        this.context = context;
        this.main = main;
        this.item = item;
        this.format = format;
        audioTrack = track > 0 ? format.audioTracks.get(track - 1) : null;
        directory = Files.createTempDirectory(context.getCacheDir().toPath(), "xreal-transcode-").toFile();
        parts = (int)((format.durationMs + PART_MS - 1) / PART_MS);
        String root = "/media/" + id;
        StringBuilder hls = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-PLAYLIST-TYPE:VOD\n"
                + "#EXT-X-INDEPENDENT-SEGMENTS\n#EXT-X-TARGETDURATION:6\n");
        for (int index = 0; index < parts; index++) {
            if (index != 0) hls.append("#EXT-X-DISCONTINUITY\n");
            hls.append("#EXT-X-MAP:URI=\"").append(root).append("/init-").append(index).append(".mp4\"\n");
            hls.append(String.format(Locale.ROOT, "#EXTINF:%.3f,\n", partDuration(index) / 1000.0));
            hls.append(root).append("/part-").append(index).append(".m4s\n");
        }
        playlist = hls.append("#EXT-X-ENDLIST\n").toString().getBytes(StandardCharsets.US_ASCII);
    }

    void prime() throws InterruptedException, IOException {
        await(prepare(0));
    }

    void setPaused(boolean paused) { this.paused = paused; }

    private long partDuration(int index) { return Math.min(PART_MS, format.durationMs - (long)index * PART_MS); }

    public long length() { return playlist.length; }
    public String type() { return "application/vnd.apple.mpegurl"; }
    public InputStream open(long offset) {
        return new ByteArrayInputStream(playlist, (int)offset, playlist.length - (int)offset);
    }

    @Override public MediaHttp.Media resource(String suffix) throws IOException {
        if (suffix.isEmpty()) return this;
        Matcher match = PART_PATH.matcher(suffix);
        if (!match.matches()) return null;
        int index = Integer.parseInt(match.group(2));
        if (index >= parts) return null;
        try {
            Part part = await(prepare(index));
            boolean init = match.group(1).equals("init");
            if (!paused && !init && index + 1 < parts) prepare(index + 1);
            return part.bytes(init);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IOException("Session stopped", error);
        } catch (IOException error) {
            if (!closed) Log.w("XrealStream", "Could not serve segment " + index, error);
            throw error;
        }
    }

    private static Part await(CompletableFuture<Part> future) throws IOException, InterruptedException {
        try { return future.get(45, TimeUnit.SECONDS); }
        catch (ExecutionException | TimeoutException | java.util.concurrent.CancellationException error) {
            throw new IOException("Transcoding failed", error);
        }
    }

    private synchronized CompletableFuture<Part> prepare(int index) throws IOException {
        if (closed) throw new IOException("Session stopped");
        CompletableFuture<Part> existing = cache.get(index);
        if (existing != null) return existing;
        CompletableFuture<Part> result = new CompletableFuture<>();
        cache.put(index, result);
        encoder.execute(() -> encode(index, result));
        return result;
    }

    private void encode(int index, CompletableFuture<Part> result) {
        File file = new File(directory, "part-" + index + ".mp4");
        CompletableFuture<ExportResult> export = new CompletableFuture<>();
        main.post(() -> startExport(index, file, export));
        try {
            ExportResult encoded = export.get();
            if (!MimeTypes.VIDEO_H264.equals(encoded.videoMimeType) || encoded.width != format.outputWidth() ||
                    encoded.height != format.outputHeight())
                throw new IOException("Unexpected transcoder output");
            long initSize = FragmentTimeline.writeHlsFragments(file, (long)index * PART_MS);
            Log.i("XrealStream", "Prepared H.264 segment " + index + " at " + encoded.width + "x" + encoded.height);
            result.complete(new Part(file, initSize));
            trimCache();
        } catch (IOException | InterruptedException | ExecutionException error) {
            if (!closed) Log.w("XrealStream", "H.264 export failed for part " + index, error);
            file.delete();
            result.completeExceptionally(error);
            synchronized (this) { cache.remove(index, result); }
        }
    }

    private void startExport(int index, File file, CompletableFuture<ExportResult> export) {
        if (closed) { export.cancel(false); return; }
        try {
            long start = (long)index * PART_MS;
            MediaItem clip = item.buildUpon().setClippingConfiguration(new MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(start).setEndPositionMs(start + partDuration(index)).build()).build();
            EditedMediaItem edited = new EditedMediaItem.Builder(clip).setEffects(new Effects(Collections.emptyList(),
                    Arrays.asList(FrameDropEffect.createDefaultFrameDropEffect(MAX_OUTPUT_FPS),
                            Presentation.createForWidthAndHeight(format.outputWidth(), format.outputHeight(),
                                    Presentation.LAYOUT_SCALE_TO_FIT)))).build();
            Composition.Builder composition = new Composition.Builder(new EditedMediaItemSequence.Builder(edited).build());
            if (format.hdr) composition.setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL);
            DefaultEncoderFactory encoders = new DefaultEncoderFactory.Builder(context).setEnableFallback(false)
                    .setVideoEncoderSelector(mime -> EncoderSelector.DEFAULT.selectEncoderInfos(mime).stream()
                            .filter(codec -> Build.VERSION.SDK_INT < 29 || codec.isHardwareAccelerated())
                            .collect(ImmutableList.toImmutableList()))
                    .setRequestedVideoEncoderSettings(new VideoEncoderSettings.Builder().setBitrate(8_000_000)
                            .setiFrameIntervalSeconds(1f).setMaxBFrames(0).build()).build();
            DefaultDecoderFactory decoders = new DefaultDecoderFactory.Builder(context)
                    .setMediaCodecSelector((mime, secure, tunneling) -> {
                        java.util.List<androidx.media3.exoplayer.mediacodec.MediaCodecInfo> available =
                                MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling);
                        if (!MimeTypes.isVideo(mime)) return available;
                        return available.stream().filter(codec -> codec.hardwareAccelerated)
                                .collect(ImmutableList.toImmutableList());
                    }).build();
            DefaultAssetLoaderFactory assets = new DefaultAssetLoaderFactory(context, decoders, Clock.DEFAULT,
                    new androidx.media3.exoplayer.source.DefaultMediaSourceFactory(context),
                    new androidx.media3.datasource.DataSourceBitmapLoader(context), selectorContext -> {
                        DefaultTrackSelector selector = new DefaultTrackSelector(selectorContext);
                        if (audioTrack != null) selector.setParameters(selector.buildUponParameters()
                                .setOverrideForType(new TrackSelectionOverride(audioTrack, 0)));
                        return selector;
                    });
            current = new Transformer.Builder(context).setVideoMimeType(MimeTypes.VIDEO_H264)
                    .setAudioMimeType(MimeTypes.AUDIO_AAC).setEncoderFactory(encoders)
                    .setAssetLoaderFactory(assets)
                    .setMuxerFactory(new InAppFragmentedMp4Muxer.Factory(2000)).addListener(new Transformer.Listener() {
                        @Override public void onCompleted(Composition composition, ExportResult result) {
                            current = null;
                            export.complete(result);
                        }
                        @Override public void onError(Composition composition, ExportResult result, ExportException error) {
                            current = null;
                            export.completeExceptionally(error);
                        }
                    }).build();
            current.start(composition.build(), file.getAbsolutePath());
        } catch (RuntimeException error) {
            current = null;
            export.completeExceptionally(error);
        }
    }

    private synchronized void trimCache() {
        java.util.Iterator<CompletableFuture<Part>> entries = cache.values().iterator();
        while (cache.size() > CACHE_PARTS && entries.hasNext()) {
            CompletableFuture<Part> candidate = entries.next();
            if (!candidate.isDone() || candidate.isCompletedExceptionally()) continue;
            entries.remove();
            Part part = candidate.getNow(null);
            if (part != null) part.file.delete();
        }
    }

    @Override public synchronized void close() {
        closed = true;
        for (CompletableFuture<Part> future : cache.values()) future.cancel(false);
        cache.clear();
        encoder.shutdownNow();
        main.post(() -> {
            if (current != null) current.cancel();
            current = null;
            File[] files = directory.listFiles();
            if (files != null) for (File file : files) file.delete();
            directory.delete();
        });
    }

    private static final class Part {
        final File file;
        final long init;

        Part(File file, long init) { this.file = file; this.init = init; }

        MediaHttp.Media bytes(boolean initialization) {
            long start = initialization ? 0 : init;
            long size = initialization ? init : file.length() - start;
            return new MediaHttp.Media() {
                public long length() { return size; }
                public String type() { return initialization ? "video/mp4" : "video/iso.segment"; }
                public InputStream open(long offset) throws IOException {
                    FileInputStream input = new FileInputStream(file);
                    try {
                        input.getChannel().position(start + offset);
                        return input;
                    } catch (IOException error) {
                        input.close();
                        throw error;
                    }
                }
            };
        }
    }
}
