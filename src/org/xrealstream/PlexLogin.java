package org.xrealstream;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Plex sign-in for the glasses' Plex client (xreal-plex). The glasses have no TLS and
 * plex.tv is HTTPS only, so the phone does it: a 4-character code for plex.tv/link,
 * then the token and the server's plain-HTTP addresses go to the glasses over USB
 * (launcher control port 8764, "PLEX <id> FIELD value"), which write
 * /usrdata/opt/var/plex.conf.
 */
final class PlexLogin {
    private static final String PREFS = "plex";
    private static final String PRODUCT = "XREAL Glasses";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private PlexLogin() {}

    static String status(Context context) {
        SharedPreferences p = context.getSharedPreferences(PREFS, 0);
        String server = p.getString("server", "");
        return p.getString("token", "").isEmpty() ? "Plex · Войти" : "Plex · " + (server.isEmpty() ? "вход выполнен" : server);
    }

    private static String clientId(Context context) {
        SharedPreferences p = context.getSharedPreferences(PREFS, 0);
        String id = p.getString("client", "");
        if (id.isEmpty()) {
            id = "xreal-glasses-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            p.edit().putString("client", id).apply();
        }
        return id;
    }

    /* ------------------------------------------------------------------ dialog */

    static void show(Activity activity, Runnable changed) {
        SharedPreferences p = activity.getSharedPreferences(PREFS, 0);
        if (!p.getString("token", "").isEmpty()) {
            new AlertDialog.Builder(activity).setTitle("Plex")
                    .setMessage("Вход выполнен. Сервер: " + p.getString("server", "—") +
                            "\n\nОчки берут адреса и токен из телефона. Если очки подключались " +
                            "позже входа или сервер сменил адрес, отправьте ещё раз.")
                    .setPositiveButton("Отправить в очки", (d, w) -> pushAsync(activity, changed))
                    .setNeutralButton("Войти заново", (d, w) -> startLogin(activity, changed))
                    .setNegativeButton("Выйти", (d, w) -> {
                        p.edit().remove("token").remove("server").remove("urls").apply();
                        changed.run();
                    }).show();
            return;
        }
        startLogin(activity, changed);
    }

    private static void startLogin(Activity activity, Runnable changed) {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (24 * activity.getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        TextView code = new TextView(activity);
        code.setText("····");
        code.setTextSize(44);
        code.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        code.setGravity(Gravity.CENTER);
        code.setLetterSpacing(0.3f);
        TextView hint = new TextView(activity);
        hint.setText("Получаю код…");
        hint.setTextSize(15);
        box.addView(code);
        box.addView(hint);

        final boolean[] cancelled = {false};
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle("Вход в Plex").setView(box)
                .setPositiveButton("Открыть plex.tv/link", null)
                .setNegativeButton("Отмена", (d, w) -> cancelled[0] = true)
                .setOnCancelListener(d -> cancelled[0] = true)
                .create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            try {
                activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://plex.tv/link")));
            } catch (Exception ignored) {}
        }));
        dialog.show();

        String client = clientId(activity);
        new Thread(() -> {
            try {
                JSONObject pin = new JSONObject(request("POST", "https://plex.tv/api/v2/pins?strong=false", client, null));
                long id = pin.getLong("id");
                String value = pin.getString("code");
                MAIN.post(() -> {
                    code.setText(value);
                    hint.setText("Откройте plex.tv/link (кнопка ниже или на любом устройстве), " +
                            "войдите в свой аккаунт и введите этот код. Окно закроется само.");
                });
                long until = System.currentTimeMillis() + 15 * 60 * 1000L;
                String token = "";
                while (!cancelled[0] && System.currentTimeMillis() < until) {
                    Thread.sleep(2000);
                    JSONObject state = new JSONObject(request("GET", "https://plex.tv/api/v2/pins/" + id, client, null));
                    token = state.optString("authToken", "");
                    if (!token.isEmpty() && !"null".equals(token)) break;
                    token = "";
                }
                if (cancelled[0]) return;
                if (token.isEmpty()) throw new IOException("Код устарел, попробуйте ещё раз");
                MAIN.post(() -> hint.setText("Вход выполнен. Ищу сервер…"));
                String found = findServers(activity, client, token);
                MAIN.post(() -> hint.setText("Сервер: " + found + ". Отправляю в очки…"));
                String sent = push(activity);
                MAIN.post(() -> {
                    dialog.dismiss();
                    changed.run();
                    new AlertDialog.Builder(activity).setTitle("Plex").setMessage(sent)
                            .setPositiveButton("OK", null).show();
                });
            } catch (Exception e) {
                if (cancelled[0]) return;
                MAIN.post(() -> {
                    hint.setText("Не получилось: " + e.getMessage());
                    changed.run();
                });
            }
        }, "plex-login").start();
    }

    private static void pushAsync(Activity activity, Runnable changed) {
        new Thread(() -> {
            String result;
            try {
                result = push(activity);
            } catch (Exception e) {
                result = "Не получилось: " + e.getMessage();
            }
            String message = result;
            MAIN.post(() -> {
                changed.run();
                new AlertDialog.Builder(activity).setTitle("Plex").setMessage(message)
                        .setPositiveButton("OK", null).show();
            });
        }, "plex-push").start();
    }

    /* ------------------------------------------------------------------ plex.tv */

    private static String request(String method, String url, String client, String token) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(8000);
        c.setReadTimeout(10000);
        c.setRequestProperty("Accept", "application/json");
        c.setRequestProperty("X-Plex-Product", PRODUCT);
        c.setRequestProperty("X-Plex-Client-Identifier", client);
        c.setRequestProperty("X-Plex-Device-Name", "XREAL One Pro");
        c.setRequestProperty("X-Plex-Platform", "Generic");
        if (token != null) c.setRequestProperty("X-Plex-Token", token);
        int code = c.getResponseCode();
        InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (in != null) {
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            in.close();
        }
        c.disconnect();
        if (code >= 400) throw new IOException("plex.tv ответил " + code);
        return out.toString("UTF-8");
    }

    /** Owned server, its plain-HTTP addresses: the ones this phone reaches first, public last. */
    private static String findServers(Context context, String client, String token) throws Exception {
        JSONArray resources = new JSONArray(request("GET",
                "https://clients.plex.tv/api/v2/resources?includeHttps=0&includeRelay=0", client, token));
        JSONObject server = null;
        for (int i = 0; i < resources.length(); i++) {
            JSONObject r = resources.getJSONObject(i);
            if (!r.optString("provides").contains("server")) continue;
            if (server == null || (r.optBoolean("owned") && !server.optBoolean("owned"))) server = r;
        }
        if (server == null) throw new IOException("в аккаунте нет сервера Plex");
        String serverToken = server.optString("accessToken", token);
        List<String> reachable = new ArrayList<>(), remote = new ArrayList<>();
        JSONArray connections = server.getJSONArray("connections");
        for (int i = 0; i < connections.length(); i++) {
            JSONObject c = connections.getJSONObject(i);
            if (c.optBoolean("relay")) continue;
            String address = c.optString("address");
            if (address.isEmpty() || address.contains(":")) continue;   /* IPv4 only */
            String url = "http://" + address + ":" + c.optInt("port", 32400);
            if (reachable.contains(url) || remote.contains(url)) continue;
            if (answers(url)) reachable.add(url);
            else if (!c.optBoolean("local")) remote.add(url);
        }
        List<String> urls = new ArrayList<>(reachable);
        for (String u : remote) if (urls.size() < 4) urls.add(u);
        if (urls.isEmpty()) throw new IOException("сервер «" + server.optString("name") + "» не отвечает");
        context.getSharedPreferences(PREFS, 0).edit()
                .putString("token", serverToken)
                .putString("server", server.optString("name"))
                .putString("urls", String.join(" ", urls.subList(0, Math.min(4, urls.size()))))
                .apply();
        return server.optString("name") + " (" + urls.get(0) + ")";
    }

    private static boolean answers(String base) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(base + "/identity").openConnection();
            c.setConnectTimeout(1200);
            c.setReadTimeout(1500);
            int code = c.getResponseCode();
            c.disconnect();
            return code == 200;
        } catch (IOException e) {
            return false;
        }
    }

    /* ------------------------------------------------------------------- glasses */

    private static String push(Context context) throws IOException {
        SharedPreferences p = context.getSharedPreferences(PREFS, 0);
        String token = p.getString("token", "");
        if (token.isEmpty()) throw new IOException("сначала войдите в Plex");
        List<String[]> fields = new ArrayList<>();
        fields.add(new String[]{"TOKEN", token});
        fields.add(new String[]{"CLIENT", clientId(context)});
        for (String url : p.getString("urls", "").split(" ")) if (!url.isEmpty()) fields.add(new String[]{"URL", url});
        fields.add(new String[]{"DONE", ""});

        Glasses g = findGlasses(context);
        String session = UUID.randomUUID().toString().replace("-", "");
        for (String[] f : fields) {
            try (Socket socket = new Socket()) {
                if (g.network != null) g.network.bindSocket(socket);
                socket.bind(new InetSocketAddress(g.phone, 0));
                socket.connect(new InetSocketAddress(g.glasses, 8764), 1500);
                socket.setSoTimeout(2000);
                String line = "PLEX " + session + " " + f[0] + (f[1].isEmpty() ? "" : " " + f[1]) + "\n";
                socket.getOutputStream().write(line.getBytes(StandardCharsets.US_ASCII));
                String reply = new BufferedReader(new InputStreamReader(socket.getInputStream(),
                        StandardCharsets.US_ASCII)).readLine();
                if (!"PLEX OK".equals(reply))
                    throw new IOException("очки не приняли " + f[0] + " (" + reply + "): обновите лаунчер");
            }
        }
        return "Готово: Plex «" + p.getString("server", "") + "» записан в очки. Откройте в лаунчере пункт Plex.";
    }

    private static final class Glasses {
        InetAddress phone, glasses;
        Network network;
    }

    private static Network networkFor(Context context, InetAddress local) {
        ConnectivityManager connectivity = context.getSystemService(ConnectivityManager.class);
        for (Network candidate : connectivity.getAllNetworks()) {
            LinkProperties link = connectivity.getLinkProperties(candidate);
            if (link != null && link.getLinkAddresses().stream().anyMatch(a -> a.getAddress().equals(local)))
                return candidate;
        }
        return null;
    }

    /** Same discovery as the video stream: direct USB Ethernet, else the glasses' UDP beacon. */
    private static Glasses findGlasses(Context context) throws IOException {
        Glasses g = new Glasses();
        InetAddress direct = InetAddress.getByAddress(new byte[]{(byte) 169, (byte) 254, 1, 10});
        g.network = networkFor(context, direct);
        if (g.network != null) {
            g.phone = direct;
            g.glasses = InetAddress.getByAddress(new byte[]{(byte) 169, (byte) 254, 1, 1});
            return g;
        }
        try (DatagramSocket socket = new DatagramSocket(8766)) {
            socket.setSoTimeout(500);
            long until = System.currentTimeMillis() + 8000;
            byte[] buffer = new byte[40];
            while (System.currentTimeMillis() < until) {
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                try { socket.receive(packet); } catch (SocketTimeoutException e) { continue; }
                String hello = new String(buffer, 0, packet.getLength(), StandardCharsets.US_ASCII);
                if (!hello.startsWith("XREAL-STREAM/1")) continue;
                InetAddress local = StreamService.usbAddress(packet.getAddress());
                if (local == null) continue;
                g.phone = local;
                g.glasses = packet.getAddress();
                g.network = networkFor(context, local);
                return g;
            }
        } catch (java.net.BindException e) {
            throw new IOException("сейчас идёт трансляция, остановите её и отправьте снова");
        }
        throw new IOException("очки не найдены: подключите их к телефону по USB");
    }
}
