package org.xrealstream;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.Socket;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/** One HTTP request to the glasses' portal over a ready socket; plain Java, see tests/PortalHttpTest. */
final class PortalHttp {
    interface Progress { boolean sent(long bytes); }     // false: stop

    static final class Body {
        final InputStream in;
        final long length;
        final Progress progress;
        Body(InputStream in, long length, Progress progress) { this.in = in; this.length = length; this.progress = progress; }
        static Body of(String text) {
            byte[] b = text.getBytes(StandardCharsets.UTF_8);
            return new Body(new ByteArrayInputStream(b), b.length, null);
        }
    }

    static final class Reply {
        final int code;
        final byte[] body;
        Reply(int code, byte[] body) { this.code = code; this.body = body; }
        String text() { return new String(body, StandardCharsets.UTF_8); }
    }

    private PortalHttp() {}

    static String encode(String path) {
        try { return URLEncoder.encode(path, "UTF-8").replace("+", "%20"); }
        catch (UnsupportedEncodingException e) { throw new IllegalStateException(e); }
    }

    static Reply exchange(Socket s, String method, String path, String password, Body body) throws IOException {
        s.setSoTimeout(body != null && body.length > 1 << 20 ? 180000 : 15000);   // a big file is flushed to flash at the end
        StringBuilder h = new StringBuilder(method + " " + path + " HTTP/1.1\r\nHost: glasses\r\nConnection: close\r\n");
        if (password != null && !password.isEmpty())
            h.append("Authorization: Basic ").append(Base64.getEncoder()
                    .encodeToString(("xreal:" + password).getBytes(StandardCharsets.UTF_8))).append("\r\n");
        h.append("Content-Length: ").append(body == null ? 0 : body.length).append("\r\n\r\n");
        OutputStream out = s.getOutputStream();
        out.write(h.toString().getBytes(StandardCharsets.US_ASCII));
        IOException broken = null;
        if (body != null) {
            byte[] buffer = new byte[128 * 1024];
            for (long done = 0; done < body.length; ) {
                int n = body.in.read(buffer, 0, (int) Math.min(buffer.length, body.length - done));
                if (n < 0) throw new EOFException("файл на телефоне короче, чем обещано");
                try { out.write(buffer, 0, n); }
                catch (IOException e) { broken = e; break; }        // refused early: the answer says why
                done += n;
                if (body.progress != null && !body.progress.sent(done)) throw new InterruptedIOException("отменено");
            }
            if (broken == null && body.in.read() >= 0) throw new IOException("файл на телефоне длиннее, чем обещано");
        }
        out.flush();
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        try {
            byte[] buffer = new byte[16384];
            InputStream in = s.getInputStream();
            for (int n; (n = in.read(buffer)) > 0; ) raw.write(buffer, 0, n);
        } catch (IOException e) {
            if (raw.size() == 0) throw broken != null ? broken : e;
        }
        byte[] all = raw.toByteArray();
        for (int i = 0; i + 3 < all.length; i++) {
            if (all[i] != '\r' || all[i + 1] != '\n' || all[i + 2] != '\r' || all[i + 3] != '\n') continue;
            String[] first = new String(all, 0, i, StandardCharsets.ISO_8859_1).split("\r\n")[0].split(" ");
            try {
                return new Reply(Integer.parseInt(first[1]), java.util.Arrays.copyOfRange(all, i + 4, all.length));
            } catch (RuntimeException e) { break; }
        }
        throw broken != null ? broken : new IOException("нет ответа очков");
    }
}
