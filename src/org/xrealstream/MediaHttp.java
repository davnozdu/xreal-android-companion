package org.xrealstream;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

final class MediaHttp implements AutoCloseable {
    static final int PORT = 8765;

    interface Media extends AutoCloseable {
        long length();
        String type();
        InputStream open(long offset) throws IOException;
        default Media resource(String suffix) throws IOException { return suffix.isEmpty() ? this : null; }
        default boolean relay(String path, String suffix, String method, String range, OutputStream out)
                throws IOException { return false; }
        @Override default void close() throws IOException {}
    }

    private final ServerSocket server;
    private final Media media;
    private final String path;
    private final ThreadPoolExecutor readers = new ThreadPoolExecutor(
            4, 4, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(4));
    private volatile InetAddress peer;
    private final java.util.Set<Socket> sockets = java.util.concurrent.ConcurrentHashMap.newKeySet();

    MediaHttp(Media media, String id) throws IOException {
        this(media, id, PORT);
    }

    MediaHttp(Media media, String id, int port) throws IOException {
        this.media = media;
        path = "/media/" + id;
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new java.net.InetSocketAddress(port));
        new Thread(this::accept, "xreal-http").start();
    }

    int port() { return server.getLocalPort(); }
    String localUrl() { return "http://localhost:" + port() + path; }
    void allow(InetAddress address) { peer = address; }

    private void accept() {
        while (!server.isClosed()) {
            Socket socket;
            try {
                socket = server.accept();
            } catch (IOException e) {
                return;
            }
            if (!socket.getInetAddress().equals(peer) && !socket.getInetAddress().isLoopbackAddress()) {
                closeSocket(socket);
                continue;
            }
            sockets.add(socket);
            try {
                readers.execute(() -> serve(socket));
            } catch (java.util.concurrent.RejectedExecutionException e) {
                sockets.remove(socket);
                closeSocket(socket);
            }
        }
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder s = new StringBuilder();
        while (s.length() < 4096) {
            int c = in.read();
            if (c < 0) throw new IOException("Truncated request");
            if (c == '\n') return s.toString();
            if (c != '\r') s.append((char)c);
        }
        throw new IOException("Header too large");
    }

    private void serve(Socket socket) {
        try (Socket connection = socket) {
            connection.setSoTimeout(4000);
            InputStream in = new BufferedInputStream(connection.getInputStream());
            OutputStream out = new BufferedOutputStream(connection.getOutputStream());
            String[] request = line(in).split(" ", -1);
            if (request.length != 3 || (!request[0].equals("GET") && !request[0].equals("HEAD"))) {
                reply(out, "400 Bad Request", "");
                return;
            }
            String rangeHeader = null;
            for (int i = 0; ; i++) {
                if (i == 48) throw new IOException("Too many headers");
                String header = line(in);
                if (header.isEmpty()) break;
                if (header.toLowerCase(Locale.ROOT).startsWith("range:"))
                    rangeHeader = header.substring(6).trim();
            }
            if (!path.equals(request[1]) && !request[1].startsWith(path + "/")) {
                reply(out, "404 Not Found", "");
                return;
            }
            String suffix = request[1].substring(path.length());
            if (media.relay(path, suffix, request[0], rangeHeader, out)) return;
            Media resource;
            try { resource = media.resource(suffix); }
            catch (IOException e) { reply(out, "502 Bad Gateway", ""); return; }
            if (resource == null) {
                reply(out, "404 Not Found", "");
                return;
            }
            long length = resource.length();
            long[] range = byteRange(rangeHeader, length);
            if (range == null) {
                reply(out, "416 Range Not Satisfiable", "Content-Range: bytes */" + length + "\r\n");
                return;
            }
            long count = range[1] - range[0] + 1;
            String headers = "Accept-Ranges: bytes\r\nContent-Type: " + resource.type() +
                    "\r\nContent-Length: " + count + "\r\n";
            if (rangeHeader != null)
                headers += "Content-Range: bytes " + range[0] + "-" + range[1] + "/" + length + "\r\n";
            String code = rangeHeader == null ? "200 OK" : "206 Partial Content";
            if (request[0].equals("HEAD") || count == 0) {
                reply(out, code, headers);
                return;
            }
            try (InputStream file = resource.open(range[0])) {
                reply(out, code, headers);
                byte[] buffer = new byte[64 * 1024];
                while (count > 0) {
                    int read = file.read(buffer, 0, (int)Math.min(buffer.length, count));
                    if (read < 0) break;
                    if (read > 0) {
                        out.write(buffer, 0, read);
                        count -= read;
                    }
                }
                out.flush();
            }
        } catch (IOException ignored) {
            // A seek or Stop can close a Media HTTP request while bytes are in flight.
        } finally {
            sockets.remove(socket);
        }
    }

    static long[] byteRange(String header, long length) {
        if (header == null) return new long[]{0, length - 1};
        if (length <= 0 || !header.startsWith("bytes=")) return null;
        String[] bounds = header.substring(6).split("-", -1);
        if (bounds.length != 2) return null;
        try {
            long start = bounds[0].isEmpty() ? -1 : Long.parseLong(bounds[0]);
            long end = bounds[1].isEmpty() ? length - 1 : Long.parseLong(bounds[1]);
            if (start == -1 && bounds[0].isEmpty())
                return end > 0 && !bounds[1].isEmpty() ?
                        new long[]{Math.max(0, length - end), length - 1} : null;
            if (start < 0 || start >= length || end < start) return null;
            return new long[]{start, Math.min(length - 1, end)};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static void reply(OutputStream out, String status, String headers) throws IOException {
        String length = headers.contains("Content-Length:") ? "" : "Content-Length: 0\r\n";
        headers(out, status, headers + length);
    }

    static void headers(OutputStream out, String status, String headers) throws IOException {
        out.write(("HTTP/1.1 " + status + "\r\nConnection: close\r\nCache-Control: no-store\r\n"
                + headers + "\r\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static void closeSocket(Socket socket) {
        try { socket.close(); } catch (IOException ignored) {}
    }

    @Override public void close() throws IOException {
        try {
            server.close();
        } finally {
            for (Socket socket : sockets) closeSocket(socket);
            readers.shutdownNow();
        }
    }
}
