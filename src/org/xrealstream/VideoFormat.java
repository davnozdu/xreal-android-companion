package org.xrealstream;

import android.content.Context;
import android.net.Uri;
import androidx.media3.common.ColorInfo;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.exoplayer.MetadataRetriever;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil;
import androidx.media3.exoplayer.source.TrackGroupArray;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class VideoFormat {
    static final int MAX_WIDTH = 1920;
    static final int MAX_HEIGHT = 1080;
    final int width, height;
    final long durationMs;
    final boolean hdr, convertCodec;

    VideoFormat(int width, int height, long durationMs, boolean hdr, boolean convertCodec) {
        this.width = width;
        this.height = height;
        this.durationMs = durationMs;
        this.hdr = hdr;
        this.convertCodec = convertCodec;
    }

    boolean needsScaling() { return width > MAX_WIDTH || height > MAX_HEIGHT; }
    boolean needsTranscoding() { return needsScaling() || convertCodec && durationMs > 0; }
    int outputWidth() { return needsScaling() ? MAX_WIDTH : Math.max(width, height) & ~1; }
    int outputHeight() { return needsScaling() ? MAX_HEIGHT : height & ~1; }

    private static boolean hardwareDecoder(String mime) {
        if (mime == null) return false;
        try {
            return MediaCodecSelector.DEFAULT.getDecoderInfos(mime, false, false).stream()
                    .anyMatch(codec -> codec.hardwareAccelerated);
        } catch (MediaCodecUtil.DecoderQueryException error) { return false; }
    }

    static MediaItem item(Uri uri, String mime) {
        MediaItem.Builder item = new MediaItem.Builder().setUri(uri);
        String path = uri.getPath();
        if (path != null && path.toLowerCase(Locale.ROOT).contains(".m3u8")) item.setMimeType(MimeTypes.APPLICATION_M3U8);
        else if (MimeTypes.APPLICATION_M3U8.equals(mime) || "application/x-mpegURL".equalsIgnoreCase(mime))
            item.setMimeType(MimeTypes.APPLICATION_M3U8);
        return item.build();
    }

    static VideoFormat probe(Context context, MediaItem item) throws InterruptedException {
        try (MetadataRetriever retriever = new MetadataRetriever.Builder(context, item).build()) {
            TrackGroupArray tracks = retriever.retrieveTrackGroups().get(8, TimeUnit.SECONDS);
            Format largest = null;
            for (int i = 0; i < tracks.length; i++) {
                for (int j = 0; j < tracks.get(i).length; j++) {
                    Format candidate = tracks.get(i).getFormat(j);
                    if (candidate.width <= 0 || candidate.height <= 0) continue;
                    if (largest == null || (long)candidate.width * candidate.height > (long)largest.width * largest.height)
                        largest = candidate;
                }
            }
            if (largest == null) return null;
            int width = largest.width, height = largest.height;
            boolean rotate = largest.rotationDegrees == 90 || largest.rotationDegrees == 270;
            boolean hdr = ColorInfo.isTransferHdr(largest.colorInfo);
            boolean convert = (!MimeTypes.VIDEO_H264.equals(largest.sampleMimeType) || hdr) &&
                    hardwareDecoder(largest.sampleMimeType);
            VideoFormat result = new VideoFormat(rotate ? height : width, rotate ? width : height, 0, hdr, convert);
            if (!result.needsScaling() && !convert) return result;
            long durationUs;
            try { durationUs = retriever.retrieveDurationUs().get(5, TimeUnit.SECONDS); }
            catch (ExecutionException | TimeoutException error) { return result; }
            return new VideoFormat(result.width, result.height, Math.max(0, durationUs / 1000), hdr, convert);
        } catch (ExecutionException | TimeoutException | RuntimeException error) {
            return null;
        }
    }
}
