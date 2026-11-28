package org.xrealstream;

import android.content.Context;
import android.net.Uri;
import androidx.media3.common.ColorInfo;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.exoplayer.MetadataRetriever;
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
    final boolean hdr;

    VideoFormat(int width, int height, long durationMs, boolean hdr) {
        this.width = width;
        this.height = height;
        this.durationMs = durationMs;
        this.hdr = hdr;
    }

    boolean needsScaling() { return width > MAX_WIDTH || height > MAX_HEIGHT; }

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
            VideoFormat result = new VideoFormat(rotate ? height : width, rotate ? width : height, 0,
                    ColorInfo.isTransferHdr(largest.colorInfo));
            if (!result.needsScaling()) return result;
            long durationUs;
            try { durationUs = retriever.retrieveDurationUs().get(5, TimeUnit.SECONDS); }
            catch (ExecutionException | TimeoutException error) { return result; }
            return new VideoFormat(result.width, result.height, Math.max(0, durationUs / 1000), result.hdr);
        } catch (ExecutionException | TimeoutException | RuntimeException error) {
            return null;
        }
    }
}
