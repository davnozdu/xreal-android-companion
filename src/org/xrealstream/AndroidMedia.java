package org.xrealstream;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.provider.OpenableColumns;
import android.net.Uri;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;

final class AndroidMedia {
    static String displayName(Context context, Uri uri) {
        if ("content".equals(uri.getScheme())) {
            try (Cursor cursor = context.getContentResolver().query(uri,
                    new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) return cursor.getString(0);
            } catch (RuntimeException ignored) {}
        } else if (uri.getLastPathSegment() != null) {
            return uri.getLastPathSegment();
        }
        return "Выбранное видео";
    }

    static MediaHttp.Media open(Context context, Uri uri, String mime) throws IOException {
        String scheme = uri.getScheme();
        if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
            URI remote;
            try { remote = URI.create(uri.toString()); }
            catch (IllegalArgumentException e) { throw new IOException("Некорректный URL"); }
            if (remote.getHost() == null) throw new IOException("Некорректный URL");
            return new RemoteMedia(remote);
        }
        if (!"content".equals(scheme) && !"file".equals(scheme))
            throw new IOException("Неподдерживаемый источник");

        ContentResolver resolver = context.getContentResolver();
        String detected = resolver.getType(uri);
        String type = cleanType(detected != null ? detected : mime);
        try (AssetFileDescriptor afd = descriptor(resolver, uri);
             FileInputStream input = afd.createInputStream()) {
            input.getChannel().position(afd.getStartOffset());
            long length = afd.getLength();
            if (length < 0) length = input.getChannel().size() - afd.getStartOffset();
            if (length > 0) return new Local(resolver, uri, null, length, type);
        } catch (IOException e) {
            // Some content providers expose a pipe. Spool those on the phone for seek support.
        }

        File temp = File.createTempFile("xreal-media-", ".cache", context.getCacheDir());
        boolean complete = false;
        try (AssetFileDescriptor afd = descriptor(resolver, uri);
             InputStream in = afd.createInputStream(); FileOutputStream out = new FileOutputStream(temp)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                if (Thread.currentThread().isInterrupted()) throw new IOException("Передача отменена");
                if (read > 0) out.write(buffer, 0, read);
            }
            if (temp.length() == 0) throw new IOException("Пустой файл");
            complete = true;
        } finally {
            if (!complete) temp.delete();
        }
        return new Local(resolver, uri, temp, temp.length(), type);
    }

    private static String cleanType(String mime) {
        return mime != null && mime.matches("[A-Za-z0-9.+_-]+/[A-Za-z0-9.+_-]+") ?
                mime : "application/octet-stream";
    }

    private static AssetFileDescriptor descriptor(ContentResolver resolver, Uri uri) throws IOException {
        AssetFileDescriptor afd = resolver.openAssetFileDescriptor(uri, "r");
        if (afd == null) throw new IOException("Файл недоступен");
        return afd;
    }

    private static final class Local implements MediaHttp.Media {
        private final ContentResolver resolver;
        private final Uri uri;
        private final File cache;
        private final long size;
        private final String type;

        Local(ContentResolver resolver, Uri uri, File cache, long size, String type) {
            this.resolver = resolver;
            this.uri = uri;
            this.cache = cache;
            this.size = size;
            this.type = type;
        }

        public long length() { return size; }
        public String type() { return type; }

        public InputStream open(long offset) throws IOException {
            AssetFileDescriptor afd = cache == null ? descriptor(resolver, uri) : null;
            FileInputStream in = null;
            try {
                in = afd == null ? new FileInputStream(cache) : afd.createInputStream();
                in.getChannel().position((afd == null ? 0 : afd.getStartOffset()) + offset);
                return in;
            } catch (IOException | RuntimeException e) {
                if (in != null) in.close();
                else if (afd != null) afd.close();
                throw e;
            }
        }

        public void close() {
            if (cache != null) cache.delete();
        }
    }
}
