package org.xrealstream;

import java.io.ByteArrayInputStream;
import java.io.InterruptedIOException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Random;

/** Against a real xreal-portal without a password: PortalHttpTest PORT. See tests/run.sh. */
public final class PortalHttpTest {
    private static int port;
    private static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }

    private static PortalHttp.Reply call(String method, String path, String pw, PortalHttp.Body body) throws IOException {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 2000);
            return PortalHttp.exchange(s, method, path, pw, body);
        }
    }

    public static void main(String[] a) throws IOException {
        port = Integer.parseInt(a[0]);
        PortalHttp.Reply r = call("GET", "/api/sys", "", null);
        check(r.code == 200 && r.text().contains("\"setup\":1") && r.text().contains("disk_free_mb"), "sys " + r.text());
        check(call("GET", "/api/ls?p=%2F", "", null).code == 401, "closed before the first password");
        check(call("POST", "/api/setup", "", PortalHttp.Body.of("пароль 1")).code == 200, "first password");
        check(call("GET", "/api/ls?p=%2F", "nope", null).code == 401, "wrong password");
        String pw = "пароль 1", dir = PortalHttp.encode("/Игры & всё+"), name = "/Игры & всё+/Танчики 100% (J).nes";
        check(call("GET", "/api/mkdir?p=" + dir, pw, null).code == 200, "mkdir");
        byte[] data = new byte[9_000_001];
        new Random(1).nextBytes(data);
        long[] seen = {0};
        r = call("PUT", "/api/put?p=" + PortalHttp.encode(name + ".part"), pw,
                new PortalHttp.Body(new ByteArrayInputStream(data), data.length, n -> { seen[0] = n; return true; }));
        check(r.code == 200 && seen[0] == data.length, "put " + r.text());
        check(call("GET", "/api/mv?p=" + PortalHttp.encode(name + ".part") + "&to=" + PortalHttp.encode(name), pw, null).code == 200, "mv");
        String ls = call("GET", "/api/ls?p=" + dir, pw, null).text();
        check(ls.contains("\"n\":\"Танчики 100% (J).nes\",\"d\":0,\"s\":9000001") && !ls.contains(".part"), "ls " + ls);
        check(java.util.Arrays.equals(data, call("GET", "/file?p=" + PortalHttp.encode(name), pw, null).body), "content");
        try {
            call("PUT", "/api/put?p=%2Fy.part", pw, new PortalHttp.Body(new ByteArrayInputStream(data), 1000, null));
            check(false, "a file longer than announced is not cut silently");
        } catch (IOException expected) {}
        try {
            call("PUT", "/api/put?p=%2Fx.part", pw, new PortalHttp.Body(new ByteArrayInputStream(data), data.length, n -> n < 1_000_000));
            check(false, "stop");
        } catch (InterruptedIOException expected) {}
        check(call("GET", "/api/rm?p=" + dir, pw, null).code == 200, "rm");
        check(!call("GET", "/api/ls?p=%2F", pw, null).text().contains("Игры"), "gone");
        System.out.println("PortalHttpTest: ok");
    }
}
