package org.xrealstream;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** The glasses' storage from the phone: games, books and films are put there without a computer. */
public final class FilesActivity extends Activity {
    private static final int PICK = 1;
    private static final String PASSWORD = "portal_password";
    private static final String[][] PLACES = {{"Игры", "/roms"}, {"Книги", "/books"}, {"Видео", "/video"}, {"Всё", "/"}};
    private static final int TEXT = 0xfff0f3ff, MUTED = 0xff9aa6c4, ACCENT = 0xff8ff0c0;

    private interface Work { void run() throws IOException; }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final List<GlassFiles.Entry> entries = new ArrayList<>();
    private final List<Uri> shared = new ArrayList<>();
    private GlassFiles glasses;
    private String folder = "/roms";
    private volatile boolean cancelled, uploading;
    private TextView where, note, progressText;
    private Button upload;
    private LinearLayout progressBox;
    private ProgressBar progress;
    private BaseAdapter adapter;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().setStatusBarColor(0xff111420);
        getWindow().setNavigationBarColor(0xff111420);
        glasses = new GlassFiles(this, prefs().getString(PASSWORD, ""));
        if (saved != null) folder = saved.getString("folder", folder);
        else takeShared(getIntent());
        buildUi();
        open(folder);
    }

    @Override protected void onNewIntent(Intent i) { super.onNewIntent(i); takeShared(i); showUpload(); }
    @Override protected void onSaveInstanceState(Bundle b) { super.onSaveInstanceState(b); b.putString("folder", folder); }
    @Override protected void onDestroy() { cancelled = true; io.shutdown(); super.onDestroy(); }

    private SharedPreferences prefs() { return getSharedPreferences(StreamService.PREFS, MODE_PRIVATE); }
    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    @SuppressWarnings("deprecation")
    private void takeShared(Intent i) {
        if (i == null) return;
        if (Intent.ACTION_SEND.equals(i.getAction())) {
            Uri u = i.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) { shared.clear(); shared.add(u); }
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(i.getAction())) {
            ArrayList<Uri> list = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) { shared.clear(); shared.addAll(list); }
        }
    }

    // ---- screen ----

    private TextView text(int size, int color) {
        TextView t = new TextView(this);
        t.setTextSize(size);
        t.setTextColor(color);
        return t;
    }

    private Button button(String label, int color, int textColor, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(textColor);
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(14));
        b.setBackground(d);
        b.setOnClickListener(v -> action.run());
        return b;
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xff151a2b);
        root.setPadding(dp(18), dp(18), dp(18), dp(14));
        TextView title = text(24, TEXT);
        title.setText("Файлы на очках");
        root.addView(title);

        LinearLayout places = new LinearLayout(this);
        for (String[] p : PLACES) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(42));
            lp.rightMargin = dp(8);
            places.addView(button(p[0], 0xff313a56, TEXT, () -> open(p[1])), lp);
        }
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.addView(places);
        LinearLayout.LayoutParams top = new LinearLayout.LayoutParams(-1, -2);
        top.topMargin = dp(12);
        root.addView(scroll, top);

        where = text(16, ACCENT);
        where.setPadding(0, dp(12), 0, 0);
        root.addView(where);
        note = text(14, MUTED);
        note.setPadding(0, dp(2), 0, dp(6));
        root.addView(note);

        ListView list = new ListView(this);
        adapter = new BaseAdapter() {
            @Override public int getCount() { return entries.size() + (folder.equals("/") ? 0 : 1); }
            @Override public Object getItem(int i) { return i; }
            @Override public long getItemId(int i) { return i; }
            @Override public View getView(int i, View old, ViewGroup parent) { return row(i, (LinearLayout) old); }
        };
        list.setAdapter(adapter);
        list.setOnItemClickListener((p, v, i, id) -> {
            GlassFiles.Entry e = entry(i);
            if (e == null) open(parent(folder));
            else if (e.folder) open(join(folder, e.name));
            else actions(e);
        });
        list.setOnItemLongClickListener((p, v, i, id) -> {
            if (entry(i) != null) actions(entry(i));
            return true;
        });
        root.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));

        progressBox = new LinearLayout(this);
        progressBox.setOrientation(LinearLayout.VERTICAL);
        progressBox.setVisibility(View.GONE);
        progressText = text(14, TEXT);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(1000);
        progressBox.addView(progressText);
        progressBox.addView(progress);
        progressBox.addView(button("Остановить", 0xff313a56, TEXT, () -> cancelled = true), new LinearLayout.LayoutParams(-1, dp(44)));
        root.addView(progressBox);

        LinearLayout bottom = new LinearLayout(this);
        bottom.setPadding(0, dp(8), 0, 0);
        upload = button("", ACCENT, 0xff13251c, () -> { if (shared.isEmpty()) pick(); else send(new ArrayList<>(shared)); });
        bottom.addView(upload, new LinearLayout.LayoutParams(0, dp(52), 1));
        LinearLayout.LayoutParams side = new LinearLayout.LayoutParams(-2, dp(52));
        side.leftMargin = dp(8);
        bottom.addView(button("  Новая папка  ", 0xff313a56, TEXT, this::newFolder), side);
        root.addView(bottom);
        android.widget.FrameLayout frame = new android.widget.FrameLayout(this);
        frame.setBackgroundColor(0xff151a2b);
        frame.setFitsSystemWindows(true);       // replaces the padding of the view it is set on
        frame.addView(root);
        setContentView(frame);
        showUpload();
    }

    private void showUpload() {
        upload.setText(shared.isEmpty() ? "Загрузить файлы сюда" : "Загрузить сюда (" + shared.size() + ")");
    }

    private GlassFiles.Entry entry(int i) {
        if (!folder.equals("/")) i--;
        return i < 0 || i >= entries.size() ? null : entries.get(i);
    }

    private View row(int i, LinearLayout row) {
        if (row == null) {
            row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(4), dp(13), dp(4), dp(13));
            TextView name = text(16, TEXT);
            row.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
            row.addView(text(13, MUTED));
        }
        GlassFiles.Entry e = entry(i);
        ((TextView) row.getChildAt(0)).setText(e == null ? "↑  Назад" : e.folder ? "📁  " + e.name : e.name);
        ((TextView) row.getChildAt(1)).setText(e == null || e.folder ? "" : Formatter.formatShortFileSize(this, e.size));
        return row;
    }

    static String join(String folder, String name) { return folder.equals("/") ? "/" + name : folder + "/" + name; }
    static String parent(String folder) {
        int cut = folder.lastIndexOf('/');
        return cut <= 0 ? "/" : folder.substring(0, cut);
    }

    @Override
    public void onBackPressed() {
        if (uploading) { say("Идёт загрузка: сначала остановите её"); return; }
        if (folder.equals("/") || isPlace(folder)) super.onBackPressed();
        else open(parent(folder));
    }

    private static boolean isPlace(String f) {
        for (String[] p : PLACES) if (p[1].equals(f)) return true;
        return false;
    }

    private void say(String s) { if (!isDestroyed()) note.setText(s); }

    // ---- work with the glasses, one thing at a time ----

    private void work(Work w) {
        if (io.isShutdown()) return;
        io.execute(() -> {
            try {
                w.run();
            } catch (GlassFiles.PasswordNeeded e) {
                ui.post(() -> askPassword(false));
            } catch (IOException e) {
                ui.post(() -> explain(e));
            }
        });
    }

    private void explain(IOException e) {
        if (isDestroyed()) return;
        say(e.getMessage() + ". Проверьте, что очки подключены и в их меню открыт пункт «WEB server»"
                + " (или он включён там постоянно).");
    }

    private void open(String path) {
        say("Соединяемся…");
        work(() -> {
            glasses.connect();
            if (glasses.firstUse) { ui.post(() -> askPassword(true)); return; }
            List<GlassFiles.Entry> found;
            try {
                found = glasses.list(path);
            } catch (GlassFiles.PasswordNeeded e) {
                throw e;
            } catch (IOException e) {
                if (!isPlace(path) || path.equals("/")) throw e;
                glasses.makeFolder(path);            // /roms and the like appear on first use
                found = glasses.list(path);
            }
            List<GlassFiles.Entry> result = found;
            ui.post(() -> {
                if (isDestroyed()) return;
                folder = path;
                where.setText(path);
                entries.clear();
                entries.addAll(result);
                adapter.notifyDataSetChanged();
                say((glasses.freeMb >= 0 ? "Свободно " + Formatter.formatShortFileSize(this, glasses.freeMb * 1024 * 1024) : "")
                        + (glasses.truncated ? " · папка велика, показано не всё" : ""));
            });
        });
    }

    private void askPassword(boolean first) {
        if (isDestroyed()) return;
        say("Нужен пароль портала");
        EditText field = new EditText(this);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        new AlertDialog.Builder(this)
                .setTitle(first ? "Придумайте пароль для очков" : "Пароль портала очков")
                .setMessage(first ? "Не короче 4 знаков. Им же открывается веб-страница очков."
                        : "Тот, который вы задали на веб-странице очков.")
                .setView(field)
                .setPositiveButton("Готово", (d, w) -> {
                    String value = field.getText().toString();
                    work(() -> {
                        if (first) glasses.setFirstPassword(value); else glasses.password(value);
                        glasses.list("/");
                        prefs().edit().putString(PASSWORD, value).apply();
                        ui.post(() -> open(folder));
                    });
                })
                .setNegativeButton("Отмена", null).show();
    }

    private void newFolder() {
        String in = folder;
        EditText field = new EditText(this);
        field.setSingleLine();
        new AlertDialog.Builder(this).setTitle("Новая папка").setView(field)
                .setPositiveButton("Создать", (d, w) -> {
                    String name = FileNames.clean(field.getText().toString());
                    work(() -> { glasses.makeFolder(join(in, name)); ui.post(() -> open(folder)); });
                })
                .setNegativeButton("Отмена", null).show();
    }

    /** The folder is taken now: the list may change while the questions are on the screen. */
    private void actions(GlassFiles.Entry e) {
        String in = folder;
        new AlertDialog.Builder(this).setTitle(e.name)
                .setItems(new String[]{"Переименовать", "Удалить"}, (d, which) -> {
                    if (which == 0) rename(in, e); else confirmRemove(in, e);
                }).show();
    }

    private void rename(String in, GlassFiles.Entry e) {
        EditText field = new EditText(this);
        field.setSingleLine();
        field.setText(e.name);
        new AlertDialog.Builder(this).setTitle("Новое имя").setView(field)
                .setPositiveButton("Готово", (d, w) -> {
                    String name = FileNames.clean(field.getText().toString());
                    if (name.equals(e.name)) return;
                    if (has(name)) { say("«" + name + "» здесь уже есть"); return; }
                    work(() -> { glasses.move(join(in, e.name), join(in, name)); ui.post(() -> open(folder)); });
                })
                .setNegativeButton("Отмена", null).show();
    }

    private void confirmRemove(String in, GlassFiles.Entry e) {
        new AlertDialog.Builder(this).setTitle("Удалить с очков?")
                .setMessage(e.folder ? "Папка «" + e.name + "» и всё, что в ней." : e.name)
                .setPositiveButton("Удалить", (d, w) ->
                        work(() -> { glasses.remove(join(in, e.name)); ui.post(() -> open(folder)); }))
                .setNegativeButton("Отмена", null).show();
    }

    private boolean has(String name) {
        for (GlassFiles.Entry e : entries) if (e.name.equals(name)) return true;
        return false;
    }

    // ---- upload ----

    private void pick() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(i, PICK);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PICK || result != RESULT_OK || data == null) return;
        List<Uri> uris = new ArrayList<>();
        ClipData many = data.getClipData();
        if (many != null) for (int i = 0; i < many.getItemCount(); i++) uris.add(many.getItemAt(i).getUri());
        else if (data.getData() != null) uris.add(data.getData());
        if (!uris.isEmpty()) send(uris);
    }

    private static final class Source {
        Uri uri; String name; long size = -1;
    }

    private Source describe(Uri uri) {
        Source s = new Source();
        s.uri = uri;
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                s.name = c.getString(0);
                if (!c.isNull(1)) s.size = c.getLong(1);
            }
        } catch (RuntimeException ignored) {}
        if (s.name == null) s.name = uri.getLastPathSegment();
        s.name = FileNames.clean(s.name);
        if (s.size < 0) try (android.content.res.AssetFileDescriptor f = getContentResolver().openAssetFileDescriptor(uri, "r")) {
            if (f != null) s.size = f.getLength();
        } catch (IOException | RuntimeException ignored) {}
        return s;
    }

    private void send(List<Uri> uris) {
        if (uploading) return;
        List<Source> files = new ArrayList<>();
        long total = 0;
        StringBuilder same = new StringBuilder();
        for (Uri u : uris) {
            Source s = describe(u);
            files.add(s);
            total += Math.max(0, s.size);
            if (has(s.name)) same.append('\n').append(s.name);
        }
        if (glasses.freeMb >= 0 && total / (1024 * 1024) + 8 > glasses.freeMb) {
            say("Не поместится: нужно " + Formatter.formatShortFileSize(this, total) + ", свободно "
                    + Formatter.formatShortFileSize(this, glasses.freeMb * 1024 * 1024));
            return;
        }
        if (same.length() == 0) { start(files, folder); return; }
        String to = folder;
        new AlertDialog.Builder(this).setTitle("Заменить на очках?").setMessage(same.substring(1))
                .setPositiveButton("Заменить", (d, w) -> start(files, to))
                .setNegativeButton("Отмена", null).show();
    }

    private void start(List<Source> files, String to) {
        uploading = true;
        cancelled = false;
        upload.setEnabled(false);
        progressBox.setVisibility(View.VISIBLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        work(() -> {
            int done = 0;
            String failed = null;
            try {
                for (Source s : files) {
                    if (cancelled) break;
                    int number = done + 1;
                    ui.post(() -> progressText.setText(number + " из " + files.size() + ": " + s.name));
                    try { one(s, to); }
                    catch (GlassFiles.PasswordNeeded e) { throw e; }
                    catch (IOException | RuntimeException e) { failed = s.name + ": " + e.getMessage(); break; }
                    done++;
                }
            } finally {
                int count = done;
                String why = failed;
                ui.post(() -> finished(count, files.size(), why));
            }
        });
    }

    private void one(Source s, String to) throws IOException {
        if (s.size == 0) throw new IOException("пустой файл");
        if (s.size < 0) throw new IOException("размер неизвестен, сначала сохраните файл на телефон");
        long[] shown = {0};
        try (InputStream in = getContentResolver().openInputStream(s.uri)) {
            if (in == null) throw new IOException("не открывается");
            glasses.upload(join(to, s.name), new PortalHttp.Body(in, s.size, bytes -> {
                long now = System.currentTimeMillis();
                if (now - shown[0] > 150 || bytes == s.size) {
                    shown[0] = now;
                    ui.post(() -> progress.setProgress((int) (bytes * 1000 / s.size)));
                }
                return !cancelled;
            }));
        }
    }

    private void finished(int done, int of, String failed) {
        uploading = false;
        if (isDestroyed()) return;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        upload.setEnabled(true);
        progressBox.setVisibility(View.GONE);
        progress.setProgress(0);
        if (done == of) shared.clear();
        showUpload();
        String result = cancelled ? "Остановлено, загружено " + done + " из " + of
                : failed != null ? "Не загружено. " + failed : "Загружено: " + done;
        new AlertDialog.Builder(this).setMessage(result).setPositiveButton("OK", null).show();
        open(folder);
    }
}
