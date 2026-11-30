package org.xrealstream;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class RemoteMedia implements MediaHttp.Media {
    private static final Pattern URI_ATTRIBUTE = Pattern.compile("(?<=[: ,])URI=\"([^\"]+)\"");
    private static final int PLAYLIST_LIMIT = 1024 * 1024;
    private static final String PLAYLIST_TYPE = "application/vnd.apple.mpegurl";
    private final URI origin;
    private final Map<String, URI> links = new LinkedHashMap<String, URI>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, URI> eldest) {
            return size() > 4096;
        }
    };
    private final Set<HttpURLConnection> requests = ConcurrentHashMap.newKeySet();
    /** Fragments the glasses already played or is about to: the next request hits memory
     *  instead of a fresh CDN round trip, which is what made playback stutter. */
    private static final int CACHE_ENTRIES = 96;
    private static final int CACHE_BYTES = 48 * 1024 * 1024;
    /** Seconds of video to hold downloaded ahead of the glasses: -1 auto, 0 off, N fixed. */
    private static volatile int sBufferSeconds = -1;
    private final Map<String, byte[]> cache = new LinkedHashMap<String, byte[]>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
            int total = 0;
            for (byte[] body : values()) total += body.length;
            return size() > CACHE_ENTRIES || total > CACHE_BYTES;
        }
    };
    /** Segment order of the last media playlist seen, so the prefetcher knows "next". */
    private final Map<String, List<String>> order = new HashMap<>();
    private final Map<String, List<Double>> timing = new HashMap<>();
    private final Map<String, Boolean> open_ended = new HashMap<>();
    private final Map<String, String> parents = new HashMap<>();
    private final ExecutorService prefetch = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "xreal-prefetch");
        thread.setDaemon(true);
        return thread;
    });
    private volatile boolean closed;

    RemoteMedia(URI origin) { this.origin = origin; }

    static void setBufferSeconds(int seconds) { sBufferSeconds = seconds; }

    public long length() { return 0; }
    public String type() { return "application/octet-stream"; }
    public InputStream open(long offset) throws IOException { throw new IOException("Remote response"); }

    @Override public boolean relay(String path, String suffix, String method, String range, OutputStream out)
            throws IOException {
        URI url;
        synchronized (links) { url = suffix.isEmpty() ? origin : links.get(suffix); }
        if (url == null) return false;
        if (!suffix.isEmpty() && "GET".equals(method) && fragment(url)) {
            // The glasses read fragments with Range requests; serve every slice from one
            // in-memory copy so a fragment is fetched from the CDN exactly once.
            byte[] body;
            synchronized (cache) { body = cache.get(suffix); }
            if (body == null) body = download(url);
            if (body != null) {
                synchronized (cache) { cache.put(suffix, body); }
                serve(body, range, out);
                schedulePrefetch(suffix);
                return true;
            }
        }
        HttpURLConnection connection = null;
        boolean sent = false;
        try {
            for (int redirect = 0; ; redirect++) {
                if (closed) throw new IOException("Session closed");
                connection = (HttpURLConnection)url.toURL().openConnection();
                requests.add(connection);
                if (closed) throw new IOException("Session closed");
                connection.setRequestMethod(method);
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(8000);
                connection.setReadTimeout(10000);
                connection.setRequestProperty("Accept-Encoding", "identity");
                if (range != null && !isPlaylist(url, null)) connection.setRequestProperty("Range", range);
                int code = connection.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String location = connection.getHeaderField("Location");
                    if (location == null || redirect == 5) throw new IOException("Redirect loop");
                    url = resolve(url, location);
                    disconnect(connection);
                    connection = null;
                    continue;
                }
                if (code != 200 && code != 206 && code != 416) throw new IOException("Origin HTTP " + code);
                if (code != 416 && isPlaylist(url, connection.getContentType())) {
                    byte[] playlist = new byte[0];
                    if (!method.equals("HEAD")) {
                        try (InputStream input = connection.getInputStream()) {
                            playlist = rewrite(path, url, input);
                        }
                    }
                    sent = true;
                    MediaHttp.reply(out, "200 OK", "Content-Type: " + PLAYLIST_TYPE +
                            "\r\nContent-Length: " + playlist.length + "\r\n");
                    out.write(playlist);
                } else {
                    StringBuilder headers = new StringBuilder();
                    for (String key : new String[]{"Content-Length", "Content-Type", "Content-Range", "Accept-Ranges"}) {
                        String value = connection.getHeaderField(key);
                        if (value != null && value.length() < 256 && value.indexOf('\r') < 0 && value.indexOf('\n') < 0)
                            headers.append(key).append(": ").append(value).append("\r\n");
                    }
                    sent = true;
                    MediaHttp.headers(out, code == 200 ? "200 OK" : code == 206 ? "206 Partial Content" :
                            "416 Range Not Satisfiable", headers.toString());
                    if (code != 416 && !method.equals("HEAD")) {
                        ByteArrayOutputStream tee = "GET".equals(method) && range == null && !suffix.isEmpty()
                                ? new ByteArrayOutputStream(1 << 20) : null;
                        try (InputStream input = connection.getInputStream()) {
                            byte[] buffer = new byte[65536];
                            int count;
                            while ((count = input.read(buffer)) != -1) {
                                out.write(buffer, 0, count);
                                if (tee != null) {
                                    if (tee.size() + count > CACHE_BYTES) tee = null;
                                    else tee.write(buffer, 0, count);
                                }
                            }
                        }
                        if (tee != null && tee.size() > 0) {
                            synchronized (cache) { cache.put(suffix, tee.toByteArray()); }
                            schedulePrefetch(suffix);
                        }
                    }
                }
                out.flush();
                return true;
            }
        } catch (IOException | IllegalArgumentException e) {
            if (!sent) MediaHttp.reply(out, "502 Bad Gateway", "");
            return true;
        } finally {
            if (connection != null) disconnect(connection);
        }
    }

    /** Only segmented media is worth caching whole; a 4 GB mkv must stream through. */
    private static boolean fragment(URI url) {
        String path = url.getPath().toLowerCase(Locale.ROOT);
        for (String extension : new String[]{".ts", ".m4s", ".aac", ".ac3", ".mp3", ".key", ".mp4"})
            if (path.endsWith(extension)) return true;
        return false;
    }

    private byte[] download(URI url) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection)url.toURL().openConnection();
            requests.add(connection);
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(10000);
            connection.setRequestProperty("Accept-Encoding", "identity");
            if (connection.getResponseCode() != 200) return null;
            int length = connection.getContentLength();
            if (length > CACHE_BYTES) return null;
            try (InputStream input = connection.getInputStream()) {
                ByteArrayOutputStream body = new ByteArrayOutputStream(Math.max(length, 1 << 16));
                byte[] buffer = new byte[65536];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (body.size() + count > CACHE_BYTES) return null;
                    body.write(buffer, 0, count);
                }
                return body.size() > 0 ? body.toByteArray() : null;
            }
        } catch (IOException | IllegalArgumentException e) {
            return null;
        } finally {
            if (connection != null) disconnect(connection);
        }
    }

    private static void serve(byte[] body, String range, OutputStream out) throws IOException {
        int start = 0, end = body.length - 1;
        boolean partial = false;
        if (range != null && range.startsWith("bytes=")) {
            String spec = range.substring(6).split(",")[0].trim();
            int dash = spec.indexOf('-');
            try {
                if (dash > 0) {
                    start = Integer.parseInt(spec.substring(0, dash));
                    if (dash + 1 < spec.length()) end = Integer.parseInt(spec.substring(dash + 1));
                } else if (dash == 0 && spec.length() > 1) {
                    start = Math.max(0, body.length - Integer.parseInt(spec.substring(1)));
                }
                partial = true;
            } catch (NumberFormatException ignored) {
                start = 0;
                end = body.length - 1;
                partial = false;
            }
            if (start > end || start >= body.length) {
                MediaHttp.reply(out, "416 Range Not Satisfiable", "Content-Range: bytes */" + body.length + "\r\n");
                return;
            }
            end = Math.min(end, body.length - 1);
        }
        int length = end - start + 1;
        if (partial) {
            MediaHttp.reply(out, "206 Partial Content", "Content-Type: application/octet-stream" +
                    "\r\nContent-Length: " + length +
                    "\r\nContent-Range: bytes " + start + "-" + end + "/" + body.length + "\r\n");
        } else {
            MediaHttp.reply(out, "200 OK", "Content-Type: application/octet-stream" +
                    "\r\nContent-Length: " + length + "\r\n");
        }
        out.write(body, start, length);
        out.flush();
    }

    /** Called after a fragment was served: pull the next one or two while the glasses play. */
    private void schedulePrefetch(String suffix) {
        if (closed) return;
        prefetch.execute(() -> {
            String parent;
            synchronized (parents) { parent = parents.get(suffix); }
            if (parent == null) return;
            List<String> segments;
            List<Double> lengths;
            boolean live;
            synchronized (order) {
                segments = order.get(parent);
                lengths = timing.get(parent);
                live = !Boolean.TRUE.equals(open_ended.get(parent));
            }
            if (segments == null) return;
            int index = segments.indexOf(suffix);
            if (index < 0) return;
            // auto: a live window runs close to the edge, a file can sit further ahead
            double target = sBufferSeconds > 0 ? sBufferSeconds : (live ? 12 : 20);
            double covered = 0;
            int fetched = 0;
            for (int step = 1; step <= 60 && index + step < segments.size() && covered < target; step++) {
                String next = segments.get(index + step);
                if (lengths != null && index + step < lengths.size()) covered += Math.max(0, lengths.get(index + step));
                boolean have;
                synchronized (cache) { have = cache.containsKey(next); }
                if (!have && fetched < 40) {
                    fill(next);
                    fetched++;
                }
                if (covered <= 0 && fetched >= 12) break;
            }
        });
    }

    private void fill(String suffix) {
        URI url;
        synchronized (links) { url = links.get(suffix); }
        if (url == null || closed) return;
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection)url.toURL().openConnection();
            requests.add(connection);
            connection.setConnectTimeout(8000);
            connection.setReadTimeout(10000);
            connection.setRequestProperty("Accept-Encoding", "identity");
            if (connection.getResponseCode() != 200) return;
            int length = connection.getContentLength();
            if (length > CACHE_BYTES) return;
            try (InputStream input = connection.getInputStream()) {
                ByteArrayOutputStream body = new ByteArrayOutputStream(Math.max(length, 1 << 16));
                byte[] buffer = new byte[65536];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (body.size() + count > CACHE_BYTES) return;
                    body.write(buffer, 0, count);
                }
                if (body.size() > 0) synchronized (cache) { cache.put(suffix, body.toByteArray()); }
            }
        } catch (IOException | IllegalArgumentException ignored) {
        } finally {
            if (connection != null) disconnect(connection);
        }
    }

    private static boolean isPlaylist(URI url, String contentType) {
        return url.getPath().toLowerCase(Locale.ROOT).endsWith(".m3u8") ||
                (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("mpegurl"));
    }

    private byte[] rewrite(String path, URI url, InputStream input) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (body.size() + count > PLAYLIST_LIMIT) throw new IOException("HLS playlist too large");
            body.write(buffer, 0, count);
        }
        StringBuilder rewritten = new StringBuilder();
        List<String> segments = new ArrayList<>();
        List<Double> lengths = new ArrayList<>();
        boolean nextPlaylist = false;
        boolean endList = false;
        double pending = 0;
        for (String line : new String(body.toByteArray(), StandardCharsets.UTF_8).split("\\r?\\n")) {
            String text = line.trim();
            if (!text.isEmpty() && !text.startsWith("#")) {
                String address = local(path, resolve(url, text), nextPlaylist ? ".m3u8" : ".ts");
                rewritten.append(address);
                if (!nextPlaylist) {
                    segments.add(address);
                    lengths.add(pending);
                    pending = 0;
                    synchronized (parents) { parents.put(address, path); }
                }
                nextPlaylist = false;
            } else {
                if (text.startsWith("#EXTINF:")) {
                    int comma = text.indexOf(',');
                    String value = text.substring(8, comma > 8 ? comma : text.length());
                    try { pending = Double.parseDouble(value.trim()); } catch (NumberFormatException ignored) {}
                } else if (text.startsWith("#EXT-X-ENDLIST")) {
                    endList = true;
                }
                Matcher matcher = URI_ATTRIBUTE.matcher(line);
                StringBuffer attributes = new StringBuffer();
                String extension = text.startsWith("#EXT-X-MAP:") ? ".mp4" :
                        text.startsWith("#EXT-X-KEY:") || text.startsWith("#EXT-X-SESSION-KEY:") ? ".key" : ".m3u8";
                while (matcher.find()) {
                    String address = local(path, resolve(url, matcher.group(1)), extension);
                    matcher.appendReplacement(attributes, Matcher.quoteReplacement("URI=\"" + address + "\""));
                }
                rewritten.append(matcher.appendTail(attributes));
                if (text.startsWith("#EXT-X-STREAM-INF:")) nextPlaylist = true;
            }
            rewritten.append('\n');
        }
        if (!segments.isEmpty()) {
            synchronized (order) {
                order.put(path, segments);
                timing.put(path, lengths);
                open_ended.put(path, endList);
            }
        }
        return rewritten.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static URI resolve(URI base, String url) throws IOException {
        URI resolved = base.resolve(url);
        String scheme = resolved.getScheme();
        if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) || resolved.getHost() == null)
            throw new IOException("Unsupported origin protocol");
        return resolved;
    }

    private String local(String root, URI uri, String fallback) {
        String extension = uri.getPath().replaceFirst("^.*(?=\\.[a-zA-Z0-9]{1,8}$)", "");
        if (!extension.matches("\\.(?:m3u8|ts|mp4|m4s|aac|ac3|ec3|mp3|vtt|webvtt|key)")) extension = fallback;
        byte[] digest;
        try {
            digest = MessageDigest.getInstance("SHA-256").digest(uri.toASCIIString().getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
        String suffix = "/" + Base64.getUrlEncoder().withoutPadding().encodeToString(digest) + extension;
        synchronized (links) { links.put(suffix, uri); }
        return root + suffix;
    }

    private void disconnect(HttpURLConnection connection) {
        requests.remove(connection);
        connection.disconnect();
    }

    @Override public void close() {
        closed = true;
        prefetch.shutdownNow();
        for (HttpURLConnection request : requests) disconnect(request);
    }
}
