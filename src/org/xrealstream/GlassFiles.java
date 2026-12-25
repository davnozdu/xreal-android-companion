package org.xrealstream;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

/**
 * Files on the glasses, through their web portal ("WEB server" in the glasses' menu, port 8080).
 * The way there is found anew for each screen: the root module's tunnel, this app's tunnel, or
 * the USB network.
 */
final class GlassFiles {
    static final int PORT = 8080, DAEMON_PORT = 18080;
    private static final byte[] PHONE = {(byte) 169, (byte) 254, 1, 10}, GLASSES = {(byte) 169, (byte) 254, 1, 1};

    static final class Entry {
        final String name;
        final boolean folder;
        final long size;
        Entry(String name, boolean folder, long size) { this.name = name; this.folder = folder; this.size = size; }
    }

    /** 401: the portal wants its password. */
    static final class PasswordNeeded extends IOException {
        PasswordNeeded() { super("нужен пароль портала"); }
    }

    private interface Way { Socket open() throws IOException; }

    private final Context context;
    private volatile Way way;
    private volatile String password;
    volatile boolean firstUse;       // the portal has no password yet
    volatile long freeMb = -1;
    volatile boolean truncated;      // the last list() was too long for the portal

    GlassFiles(Context context, String password) {
        this.context = context.getApplicationContext();
        this.password = password;
    }

    void password(String value) { password = value; }

    static Network usbNetwork(Context context) throws IOException {
        ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
        InetAddress phone = InetAddress.getByAddress(PHONE);
        for (Network n : cm.getAllNetworks()) {
            LinkProperties lp = cm.getLinkProperties(n);
            if (lp != null && lp.getLinkAddresses().stream().anyMatch(a -> a.getAddress().equals(phone))) return n;
        }
        return null;
    }

    private static Socket local(int port) throws IOException {
        Socket s = new Socket();
        try { s.connect(new InetSocketAddress(XBulk.LOOPBACK4, port), 1500); }
        catch (IOException e) { s.close(); throw e; }
        return s;
    }

    private Socket direct() throws IOException {
        Network usb = usbNetwork(context);
        if (usb == null) throw new IOException("нет сети USB");
        Socket s = new Socket();
        try {
            usb.bindSocket(s);
            s.connect(new InetSocketAddress(InetAddress.getByAddress(GLASSES), PORT), 3000);
        } catch (IOException e) { s.close(); throw e; }
        return s;
    }

    /** Finds the portal and reads its state. */
    void connect() throws IOException {
        List<Way> ways = new ArrayList<>();
        ways.add(() -> local(DAEMON_PORT));
        ways.add(() -> {
            XBulk own = XBulk.currentLink();
            if (own == null && (XBulk.mode(context) == XBulk.MODE_APP || !XBulk.daemonRunning())) own = XBulk.link(context);
            if (own == null) throw new IOException("нет туннеля");
            return local(own.filesPort());
        });
        ways.add(this::direct);
        way = null;
        for (Way w : ways) {
            try {
                PortalHttp.Reply r = call(w, "GET", "/api/sys", null);
                if (r.code != 200 && r.code != 401) continue;
                way = w;
                if (r.code == 401) throw new PasswordNeeded();
                JSONObject sys = new JSONObject(r.text());
                firstUse = sys.optInt("setup") == 1;
                freeMb = sys.optLong("disk_free_mb", -1);
                return;
            } catch (PasswordNeeded e) {
                throw e;
            } catch (IOException | JSONException ignored) {
                // the next way
            }
        }
        throw new IOException("Портал на очках не отвечает");
    }

    private PortalHttp.Reply call(Way w, String method, String path, PortalHttp.Body body) throws IOException {
        try (Socket s = w.open()) {
            return PortalHttp.exchange(s, method, path, password, body);
        }
    }

    private String request(String method, String path, PortalHttp.Body body) throws IOException {
        if (way == null) connect();
        PortalHttp.Reply r = call(way, method, path, body);
        if (r.code == 401) throw new PasswordNeeded();
        if (r.code == 507) throw new IOException("память очков не подключена");
        if (r.code != 200) throw new IOException("очки ответили " + r.code);
        return r.text();
    }

    void setFirstPassword(String value) throws IOException {
        request("POST", "/api/setup", PortalHttp.Body.of(value));
        password = value;
        firstUse = false;
    }

    List<Entry> list(String folder) throws IOException {
        String text = request("GET", "/api/ls?p=" + PortalHttp.encode(folder), null);
        truncated = text.length() > 63000;
        List<Entry> out = new ArrayList<>();
        try {
            JSONArray a = new JSONObject(text).getJSONArray("entries");
            for (int i = 0; i < a.length(); i++) {
                JSONObject e = a.getJSONObject(i);
                out.add(new Entry(e.getString("n"), e.getInt("d") == 1, e.getLong("s")));
            }
        } catch (JSONException e) { throw new IOException("непонятный ответ очков"); }
        out.sort((x, y) -> x.folder != y.folder ? (x.folder ? -1 : 1) : x.name.compareToIgnoreCase(y.name));
        return out;
    }

    void makeFolder(String path) throws IOException { request("GET", "/api/mkdir?p=" + PortalHttp.encode(path), null); }
    void remove(String path) throws IOException { request("GET", "/api/rm?p=" + PortalHttp.encode(path), null); }
    void move(String from, String to) throws IOException {
        request("GET", "/api/mv?p=" + PortalHttp.encode(from) + "&to=" + PortalHttp.encode(to), null);
    }

    /** Written under another name and renamed when complete: a pulled cable leaves no half a file. */
    void upload(String path, PortalHttp.Body body) throws IOException {
        String part = path + ".part";
        try {
            request("PUT", "/api/put?p=" + PortalHttp.encode(part), body);
            move(part, path);
        } catch (IOException e) {
            if (!(e instanceof PasswordNeeded)) try { remove(part); } catch (IOException ignored) {}
            throw e;
        }
    }
}
