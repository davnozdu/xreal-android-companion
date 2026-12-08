package org.xrealstream;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.InputType;
import android.view.Gravity;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.ArrayAdapter;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Companion UI & USB HTTP bridge (169.254.1.1:8771) for the on-glasses Visual Voice Assistant.
 * - Exports photos & screenshots directly to the phone's MediaStore gallery (Pictures/XREAL Assist).
 * - Syncs, stores (optional toggle, configurable limit 1..500, default 10), views & exports dialogs.
 * - Reads & writes /usrdata/opt/var/assist.conf (provider, endpoint, model, API key, think, llm_stress, prompt_mode).
 */
public final class AssistCompanion {
    private static final byte[] PHONE_IP = {(byte)169, (byte)254, 1, 10};
    private static final byte[] GLASSES_IP = {(byte)169, (byte)254, 1, 1};
    private static final int ASSIST_PORT = 8771;

    private static final String PREF_SAVE_DIALOGS = "assist_save_dialogs";
    private static final String PREF_MAX_DIALOGS = "assist_max_dialogs";
    private static final int DEFAULT_MAX_DIALOGS = 10;
    private static final int MAX_DIALOGS_CAP = 500;
    private static final String DIALOGS_FILE = "assist_dialogs.json";

    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final Handler UI = new Handler(Looper.getMainLooper());

    private AssistCompanion() {}

    public static boolean isSaveDialogs(Context ctx) {
        return ctx.getSharedPreferences(StreamService.PREFS, Context.MODE_PRIVATE)
                .getBoolean(PREF_SAVE_DIALOGS, true);
    }

    public static void setSaveDialogs(Context ctx, boolean save) {
        ctx.getSharedPreferences(StreamService.PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(PREF_SAVE_DIALOGS, save).apply();
    }

    public static int maxDialogs(Context ctx) {
        int v = ctx.getSharedPreferences(StreamService.PREFS, Context.MODE_PRIVATE)
                .getInt(PREF_MAX_DIALOGS, DEFAULT_MAX_DIALOGS);
        return Math.max(1, Math.min(MAX_DIALOGS_CAP, v));
    }

    public static void setMaxDialogs(Context ctx, int count) {
        int clamped = Math.max(1, Math.min(MAX_DIALOGS_CAP, count));
        ctx.getSharedPreferences(StreamService.PREFS, Context.MODE_PRIVATE).edit()
                .putInt(PREF_MAX_DIALOGS, clamped).apply();
        trimSavedDialogs(ctx, clamped);
    }

    /** Main Assistant dialog opened from PlayerActivity. */
    public static void show(Activity activity) {
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(activity, 18);
        root.setPadding(pad, dp(activity, 12), pad, dp(activity, 12));

        TextView status = new TextView(activity);
        status.setText("Очки: 169.254.1.1:" + ASSIST_PORT + " (USB)");
        status.setTextSize(13);
        root.addView(status);

        // --- Media export section ---
        addSection(activity, root, "Фото и скриншоты в галерею");
        addAction(activity, root, "Сохранить последний снимок в галерею",
                () -> exportImage(activity, "/shot.jpg", "XREAL_last"));
        addAction(activity, root, "Снять фото (камера) → в галерею",
                () -> exportImage(activity, "/capture/photo", "XREAL_photo"));
        addAction(activity, root, "Снять скриншот экрана → в галерею",
                () -> exportImage(activity, "/capture/screen", "XREAL_screen"));

        // --- Dialog history section ---
        addSection(activity, root, "История диалогов");
        CheckBox saveToggle = new CheckBox(activity);
        saveToggle.setText("Сохранять диалоги на внутреннюю память телефона");
        saveToggle.setChecked(isSaveDialogs(activity));
        saveToggle.setOnCheckedChangeListener((b, checked) -> setSaveDialogs(activity, checked));
        root.addView(saveToggle);

        LinearLayout stepperRow = new LinearLayout(activity);
        stepperRow.setOrientation(LinearLayout.HORIZONTAL);
        stepperRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView limitLabel = new TextView(activity);
        limitLabel.setText("Хранить последних диалогов: " + maxDialogs(activity));
        limitLabel.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        Button btnDown = new Button(activity);
        btnDown.setText("▼");
        Button btnUp = new Button(activity);
        btnUp.setText("▲");
        btnDown.setOnClickListener(v -> {
            int cur = maxDialogs(activity);
            int step = (cur > 50) ? 10 : 1;
            int next = Math.max(1, cur - step);
            setMaxDialogs(activity, next);
            limitLabel.setText("Хранить последних диалогов: " + next);
        });
        btnUp.setOnClickListener(v -> {
            int cur = maxDialogs(activity);
            int step = (cur >= 50) ? 10 : 1;
            int next = Math.min(MAX_DIALOGS_CAP, cur + step);
            setMaxDialogs(activity, next);
            limitLabel.setText("Хранить последних диалогов: " + next);
        });
        stepperRow.addView(limitLabel);
        stepperRow.addView(btnDown);
        stepperRow.addView(btnUp);
        root.addView(stepperRow);

        addAction(activity, root, "Загрузить последний диалог с очков",
                () -> syncDialogFromGlasses(activity));
        addAction(activity, root, "Просмотр и экспорт сохранённых диалогов",
                () -> showSavedDialogs(activity));

        // --- Model / Assistant settings section ---
        addSection(activity, root, "Настройки ИИ на очках");
        addAction(activity, root, "Настроить модель, ударения, thinking, промпт…",
                () -> openGlassConfigDialog(activity));

        ScrollView scroll = new ScrollView(activity);
        scroll.addView(root);
        new AlertDialog.Builder(activity)
                .setTitle("ИИ-ассистент XREAL")
                .setView(scroll)
                .setPositiveButton("Закрыть", null)
                .show();
    }

    private static void exportImage(Activity activity, String path, String prefix) {
        toast(activity, "Загрузка изображения с очков…");
        IO.execute(() -> {
            try {
                HttpResp r = httpRequest(activity, "GET", path, null);
                if (r.code != 200 || r.body.length < 100) {
                    toast(activity, "Снимок не найден на очках (HTTP " + r.code + ")");
                    return;
                }
                String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
                String name = prefix + "_" + stamp + ".jpg";
                Uri saved = saveJpegToGallery(activity, name, r.body);
                if (saved != null) {
                    toast(activity, "Сохранено в галерею: " + name + " (" + (r.body.length / 1024) + " КБ)");
                } else {
                    toast(activity, "Ошибка сохранения в галерею");
                }
            } catch (Exception e) {
                toast(activity, "Нет связи с очками: " + e.getMessage());
            }
        });
    }

    private static Uri saveJpegToGallery(Context ctx, String displayName, byte[] jpeg) throws IOException {
        ContentResolver cr = ctx.getContentResolver();
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.Images.Media.DISPLAY_NAME, displayName);
        cv.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            cv.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/XREAL Assist");
            cv.put(MediaStore.Images.Media.IS_PENDING, 1);
        }
        Uri uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
        if (uri == null) return null;
        try (OutputStream out = cr.openOutputStream(uri)) {
            if (out == null) return null;
            out.write(jpeg);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues done = new ContentValues();
            done.put(MediaStore.Images.Media.IS_PENDING, 0);
            cr.update(uri, done, null, null);
        }
        return uri;
    }

    private static void syncDialogFromGlasses(Activity activity) {
        toast(activity, "Загрузка диалога с очков…");
        IO.execute(() -> {
            try {
                HttpResp r = httpRequest(activity, "GET", "/dialog.json", null);
                String jsonStr = new String(r.body, StandardCharsets.UTF_8).trim();
                JSONArray turns = new JSONArray(jsonStr.isEmpty() ? "[]" : jsonStr);
                if (turns.length() == 0) {
                    toast(activity, "На очках пока нет диалога");
                    return;
                }
                String formatted = formatDialog(turns);
                if (isSaveDialogs(activity)) {
                    appendSavedDialog(activity, turns);
                }
                UI.post(() -> new AlertDialog.Builder(activity)
                        .setTitle("Последний диалог с очков")
                        .setMessage(formatted)
                        .setPositiveButton("Поделиться / Экспорт", (d, w) -> shareText(activity, formatted))
                        .setNegativeButton("Закрыть", null)
                        .show());
            } catch (Exception e) {
                toast(activity, "Ошибка загрузки диалога: " + e.getMessage());
            }
        });
    }

    private static void showSavedDialogs(Activity activity) {
        JSONArray all = loadSavedDialogs(activity);
        if (all.length() == 0) {
            toast(activity, "Сохранённых диалогов пока нет");
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = all.length() - 1; i >= 0; i--) {
            JSONObject item = all.optJSONObject(i);
            if (item == null) continue;
            sb.append("=== ").append(item.optString("time", "")).append(" ===\n");
            JSONArray turns = item.optJSONArray("messages");
            if (turns != null) sb.append(formatDialog(turns));
            sb.append("\n");
        }
        String fullText = sb.toString();
        new AlertDialog.Builder(activity)
                .setTitle("История диалогов (" + all.length() + " / " + maxDialogs(activity) + ")")
                .setMessage(fullText)
                .setPositiveButton("Экспорт (.txt)", (d, w) -> shareText(activity, fullText))
                .setNeutralButton("Очистить", (d, w) -> {
                    new File(activity.getFilesDir(), DIALOGS_FILE).delete();
                    toast(activity, "История очищена");
                })
                .setNegativeButton("Закрыть", null)
                .show();
    }

    private static void shareText(Activity activity, String text) {
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_SUBJECT, "XREAL Assist — история диалогов");
        send.putExtra(Intent.EXTRA_TEXT, text);
        activity.startActivity(Intent.createChooser(send, "Экспорт диалогов"));
    }

    private static String formatDialog(JSONArray turns) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < turns.length(); i++) {
            JSONObject m = turns.optJSONObject(i);
            if (m == null) continue;
            String role = "user".equals(m.optString("role")) ? "Вы" : "ИИ";
            sb.append(role).append(": ").append(m.optString("content", "")).append("\n\n");
        }
        return sb.toString();
    }

    private static JSONArray loadSavedDialogs(Context ctx) {
        File f = new File(ctx.getFilesDir(), DIALOGS_FILE);
        if (!f.exists()) return new JSONArray();
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int)f.length()];
            int n = in.read(buf);
            return new JSONArray(new String(buf, 0, Math.max(0, n), StandardCharsets.UTF_8));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private static void saveDialogsArray(Context ctx, JSONArray arr) {
        File f = new File(ctx.getFilesDir(), DIALOGS_FILE);
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(arr.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {}
    }

    private static void appendSavedDialog(Context ctx, JSONArray turns) {
        JSONArray all = loadSavedDialogs(ctx);
        try {
            JSONObject entry = new JSONObject();
            entry.put("time", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()));
            entry.put("messages", turns);
            all.put(entry);
        } catch (Exception ignored) {}
        int limit = maxDialogs(ctx);
        JSONArray trimmed = new JSONArray();
        int start = Math.max(0, all.length() - limit);
        for (int i = start; i < all.length(); i++) trimmed.put(all.opt(i));
        saveDialogsArray(ctx, trimmed);
    }

    private static void trimSavedDialogs(Context ctx, int limit) {
        JSONArray all = loadSavedDialogs(ctx);
        if (all.length() <= limit) return;
        JSONArray trimmed = new JSONArray();
        int start = all.length() - limit;
        for (int i = start; i < all.length(); i++) trimmed.put(all.opt(i));
        saveDialogsArray(ctx, trimmed);
    }

    private static void openGlassConfigDialog(Activity activity) {
        toast(activity, "Чтение настроек с очков…");
        IO.execute(() -> {
            Map<String, String> cfg = new LinkedHashMap<>();
            try {
                HttpResp r = httpRequest(activity, "GET", "/config", null);
                String body = new String(r.body, StandardCharsets.UTF_8);
                for (String line : body.split("\n")) {
                    String t = line.trim();
                    if (t.isEmpty() || t.startsWith("#") || !t.contains("=")) continue;
                    int eq = t.indexOf('=');
                    cfg.put(t.substring(0, eq).trim(), t.substring(eq + 1).trim());
                }
            } catch (Exception e) {
                toast(activity, "Не удалось прочитать настройки с очков: " + e.getMessage());
                return;
            }
            UI.post(() -> showConfigEditor(activity, cfg));
        });
    }

    private static void showConfigEditor(Activity activity, Map<String, String> cfg) {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(activity, 16);
        box.setPadding(pad, dp(activity, 10), pad, dp(activity, 10));

        String[] providers = {"ollama", "deepseek", "openai"};
        Spinner spProvider = new Spinner(activity);
        spProvider.setAdapter(new ArrayAdapter<>(activity, android.R.layout.simple_spinner_dropdown_item, providers));
        String curProv = cfg.getOrDefault("provider", "ollama");
        for (int i = 0; i < providers.length; i++) if (providers[i].equals(curProv)) spProvider.setSelection(i);
        box.addView(label(activity, "Провайдер (ollama / deepseek / openai):"));
        box.addView(spProvider);

        EditText edEndpoint = field(activity, "Endpoint URL", cfg.getOrDefault("endpoint", "https://ollama.com"), false);
        EditText edModel = field(activity, "Модель", cfg.getOrDefault("model", "deepseek-v4.1-flash:1017"), false);
        EditText edKey = field(activity, "API ключ", cfg.getOrDefault("api_key", ""), true);
        box.addView(label(activity, "Endpoint:")); box.addView(edEndpoint);
        box.addView(label(activity, "Модель:")); box.addView(edModel);
        box.addView(label(activity, "API ключ:")); box.addView(edKey);

        String[] pModes = {"voice", "preset"};
        Spinner spPromptMode = new Spinner(activity);
        spPromptMode.setAdapter(new ArrayAdapter<>(activity, android.R.layout.simple_spinner_dropdown_item,
                new String[]{"Голосом после снимка (voice)", "Готовый промпт (preset)"}));
        spPromptMode.setSelection("preset".equals(cfg.getOrDefault("prompt_mode", "voice")) ? 1 : 0);
        box.addView(label(activity, "Режим промпта:"));
        box.addView(spPromptMode);

        EditText edPrompt = field(activity, "Готовый промпт",
                cfg.getOrDefault("default_prompt", "Что изображено на этом снимке? Ответь кратко на русском."), false);
        box.addView(label(activity, "Текст готового промпта:")); box.addView(edPrompt);

        CheckBox cbThink = new CheckBox(activity);
        cbThink.setText("Режим размышления (thinking)");
        cbThink.setChecked("1".equals(cfg.getOrDefault("think", "0")));
        box.addView(cbThink);

        CheckBox cbStress = new CheckBox(activity);
        cbStress.setText("Ударения (+) и ё от самой модели (без словаря)");
        cbStress.setChecked(!"0".equals(cfg.getOrDefault("llm_stress", "1")));
        box.addView(cbStress);

        ScrollView sc = new ScrollView(activity);
        sc.addView(box);
        new AlertDialog.Builder(activity)
                .setTitle("Настройки ИИ на очках")
                .setView(sc)
                .setPositiveButton("Сохранить на очки", (d, w) -> {
                    cfg.put("provider", providers[spProvider.getSelectedItemPosition()]);
                    cfg.put("endpoint", edEndpoint.getText().toString().trim());
                    cfg.put("model", edModel.getText().toString().trim());
                    cfg.put("api_key", edKey.getText().toString().trim());
                    cfg.put("prompt_mode", pModes[spPromptMode.getSelectedItemPosition()]);
                    cfg.put("default_prompt", edPrompt.getText().toString().trim());
                    cfg.put("think", cbThink.isChecked() ? "1" : "0");
                    cfg.put("llm_stress", cbStress.isChecked() ? "1" : "0");
                    StringBuilder out = new StringBuilder();
                    for (Map.Entry<String, String> e : cfg.entrySet()) {
                        out.append(e.getKey()).append('=').append(e.getValue()).append('\n');
                    }
                    IO.execute(() -> {
                        try {
                            HttpResp r = httpRequest(activity, "POST", "/config",
                                    out.toString().getBytes(StandardCharsets.UTF_8));
                            toast(activity, r.code == 200 ? "Настройки сохранены на очках" : "Ошибка HTTP " + r.code);
                        } catch (Exception ex) {
                            toast(activity, "Ошибка записи: " + ex.getMessage());
                        }
                    });
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    // ---------------- Minimal HTTP over USB Network (169.254.1.1:8771) ----------------
    private static final class HttpResp {
        final int code;
        final byte[] body;
        HttpResp(int code, byte[] body) { this.code = code; this.body = body; }
    }

    private static Network usbNetwork(Context ctx) throws IOException {
        InetAddress phone = InetAddress.getByAddress(PHONE_IP);
        ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);
        if (cm == null) return null;
        for (Network n : cm.getAllNetworks()) {
            LinkProperties lp = cm.getLinkProperties(n);
            if (lp != null && lp.getLinkAddresses().stream().anyMatch(a -> a.getAddress().equals(phone)))
                return n;
        }
        return null;
    }

    private static HttpResp httpRequest(Context ctx, String method, String path, byte[] body) throws IOException {
        Network usb = usbNetwork(ctx);
        if (usb == null) throw new IOException("очки не подключены по USB");
        try (Socket s = new Socket()) {
            usb.bindSocket(s);
            s.setSoTimeout(12000);
            s.connect(new InetSocketAddress(InetAddress.getByAddress(GLASSES_IP), ASSIST_PORT), 4000);
            OutputStream out = s.getOutputStream();
            int len = body == null ? 0 : body.length;
            String req = method + " " + path + " HTTP/1.1\r\nHost: 169.254.1.1\r\n"
                    + "Content-Length: " + len + "\r\nConnection: close\r\n\r\n";
            out.write(req.getBytes(StandardCharsets.US_ASCII));
            if (body != null && body.length > 0) out.write(body);
            out.flush();

            InputStream in = s.getInputStream();
            ByteArrayOutputStream raw = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            for (int n; (n = in.read(buf)) > 0; ) raw.write(buf, 0, n);
            byte[] all = raw.toByteArray();
            int sep = indexOfHeaderEnd(all);
            if (sep < 0) return new HttpResp(0, new byte[0]);
            String hdr = new String(all, 0, sep, StandardCharsets.US_ASCII);
            int code = 0;
            String[] parts = hdr.split(" ");
            if (parts.length >= 2) {
                try { code = Integer.parseInt(parts[1].trim()); } catch (NumberFormatException ignored) {}
            }
            int bodyOff = sep + 4;
            byte[] respBody = new byte[Math.max(0, all.length - bodyOff)];
            System.arraycopy(all, bodyOff, respBody, 0, respBody.length);
            return new HttpResp(code, respBody);
        }
    }

    private static int indexOfHeaderEnd(byte[] b) {
        for (int i = 0; i + 3 < b.length; i++) {
            if (b[i] == '\r' && b[i + 1] == '\n' && b[i + 2] == '\r' && b[i + 3] == '\n') return i;
        }
        return -1;
    }

    private static void addSection(Context ctx, LinearLayout parent, String title) {
        TextView tv = new TextView(ctx);
        tv.setText(title);
        tv.setTextSize(15);
        tv.setPadding(0, dp(ctx, 14), 0, dp(ctx, 4));
        parent.addView(tv);
    }

    private static void addAction(Context ctx, LinearLayout parent, String title, Runnable action) {
        Button b = new Button(ctx);
        b.setText(title);
        b.setAllCaps(false);
        b.setOnClickListener(v -> action.run());
        parent.addView(b);
    }

    private static TextView label(Context ctx, String text) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setPadding(0, dp(ctx, 8), 0, dp(ctx, 2));
        return tv;
    }

    private static EditText field(Context ctx, String hint, String value, boolean secret) {
        EditText ed = new EditText(ctx);
        ed.setHint(hint);
        ed.setText(value);
        if (secret) ed.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        return ed;
    }

    private static void toast(Context ctx, String msg) {
        UI.post(() -> Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show());
    }

    private static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}
