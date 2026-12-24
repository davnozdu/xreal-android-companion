package org.xrealstream;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

public final class PlayerActivity extends Activity {
    private static final int PICK = 41;
    private static final int SURFACE = 0xff20253a, TEXT = 0xfff5f5ff, MUTED = 0xffb9c0d9;
    private static final int ACCENT = 0xffc4ffdf;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private Uri selected;
    private List<Uri> playlist = new ArrayList<>();
    private int episode;
    private String title = "Файл ещё не выбран";
    private String mime;
    private String session;
    private boolean external, draggingTime, draggingVolume;
    private TextView source, connection, format, time, volumeLabel;
    private Button appSettings, boosteroidBtn;
    private Button primary, stop, audioTracks, phoneButtons, btRemote, pausedPoll, audioOutput, audioGain, previousEpisode, nextEpisode, tunnel;
    private LinearLayout episodeControls;
    private SeekBar timeline, volume;
    private StreamService.State state;
    private StreamService.State rendered;
    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            if (StreamService.current != rendered) render();
            ui.postDelayed(this, 500);
        }
    };

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().setStatusBarColor(0xff111420);
        getWindow().setNavigationBarColor(0xff111420);
        buildUi();
        if (saved != null) {
            selected = saved.getParcelable("file");
            ArrayList<Uri> savedPlaylist = saved.getParcelableArrayList(StreamService.VIDEO_LIST);
            if (savedPlaylist != null) playlist = savedPlaylist;
            episode = saved.getInt("episode", 0);
            title = saved.getString("title", title);
            mime = saved.getString("mime");
            session = saved.getString("session");
            external = saved.getBoolean("external");
        } else {
            // Reopened from Recents (after an update or when Android dropped the process):
            // Android hands back the original VIEW intent. Show it, but start from Stop.
            // Android also relaunches a visible activity after an update or a crash with the same
            // intent, without that flag: skip an intent we already played.
            boolean fromHistory = (getIntent().getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0;
            openIntent(getIntent(), !fromHistory && !alreadyPlayed(getIntent()));
        }
        render();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        openIntent(intent, true);
        render();
    }

    /** Kodi sends a unique handoff_id; other callers are identified by what they asked for. */
    private static String intentId(Intent intent) {
        String id = intent.getStringExtra("handoff_id");
        if (id != null) return id;
        Object position = intent.getExtras() == null ? null : intent.getExtras().get("position");
        return intent.getAction() + "|" + intent.getData() + "|" + position + "|" + intent.getStringExtra("title");
    }

    /** Only a relaunch right after an update of this app replays the old intent; opening the
     *  same file again later must play it (0.3.8 refused that). */
    private boolean alreadyPlayed(Intent intent) {
        long updated = 0;
        try {
            updated = getPackageManager().getPackageInfo(getPackageName(), 0).lastUpdateTime;
        } catch (android.content.pm.PackageManager.NameNotFoundException ignored) {}
        if (System.currentTimeMillis() - updated > 120000) return false;
        return intentId(intent).equals(getSharedPreferences(StreamService.PREFS, MODE_PRIVATE)
                .getString("last_played_intent", null));
    }

    private void rememberPlayed(Intent intent) {
        getSharedPreferences(StreamService.PREFS, MODE_PRIVATE).edit()
                .putString("last_played_intent", intentId(intent)).apply();
    }

    private void openIntent(Intent intent, boolean autoplay) {
        Uri media = Intent.ACTION_VIEW.equals(intent.getAction()) ? intent.getData() : null;
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            media = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (media == null && intent.getClipData() != null && intent.getClipData().getItemCount() > 0)
                media = intent.getClipData().getItemAt(0).getUri();
        }
        if (media != null) {
            playlist = new ArrayList<>();
            if (Intent.ACTION_VIEW.equals(intent.getAction())) {
                android.os.Parcelable[] supplied = intent.getParcelableArrayExtra(StreamService.VIDEO_LIST);
                if (supplied != null) {
                    for (android.os.Parcelable item : supplied)
                        if (item instanceof Uri) playlist.add((Uri)item);
                }
            }
            if (!playlist.contains(media)) {
                playlist.clear();
                playlist.add(media);
            }
            episode = playlist.indexOf(media);
            external = intent.getBooleanExtra("return_result", false);
            choose(media, intent.getType());
            String supplied = intent.getStringExtra("title");
            if (supplied != null && !supplied.trim().isEmpty()) title = supplied;
            Object offset = intent.getExtras() == null ? null : intent.getExtras().get("position");
            if (autoplay) {
                rememberPlayed(intent);
                play(offset instanceof Number ? Math.max(0, ((Number)offset).longValue()) : 0);
            }
        } else if (StreamService.current != null && StreamService.current.phase < StreamService.ENDED) {
            session = StreamService.current.id;
            title = StreamService.current.title;
        }
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putParcelable("file", selected);
        out.putParcelableArrayList(StreamService.VIDEO_LIST, new ArrayList<>(playlist));
        out.putInt("episode", episode);
        out.putString("title", title);
        out.putString("mime", mime);
        out.putString("session", session);
        out.putBoolean("external", external);
    }

    @Override protected void onStart() {
        super.onStart();
        updateBtRemoteLabel();
        updateTunnelLabel();
        if (boosteroidBtn != null) boosteroidBtn.setText(BoosteroidBridgeService.status(this));
        if (BoosteroidBridgeService.isLoggedIn(this)) BoosteroidBridgeService.ensureStarted(this);
        // One bind probe, no packets: with the root module installed the app must not keep its
        // USB attach handler on, and the label says who holds the tunnel.
        new Thread(() -> {
            XBulk.applyMode(PlayerActivity.this, XBulk.daemonRunning());
            runOnUiThread(this::updateTunnelLabel);
        }, "tunnel-check").start();
        ui.post(refresh);
    }

    @Override protected void onStop() {
        ui.removeCallbacks(refresh);
        super.onStop();
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable surface(int color, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(radius));
        return background;
    }

    private TextView text(String value, int size, int color, boolean bold) {
        TextView label = new TextView(this);
        label.setText(value);
        label.setTextSize(size);
        label.setTextColor(color);
        if (bold) label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return label;
    }

    private Button button(String label, int bg, int fg) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(16);
        button.setTextColor(fg);
        button.setBackground(surface(bg, 14));
        button.setMinHeight(dp(50));
        return button;
    }

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(20), dp(18), dp(20), dp(18));
        card.setBackground(surface(SURFACE, 22));
        return card;
    }

    private void add(LinearLayout container, View view, int top) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(top);
        container.addView(view, params);
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xff111420, 0xff1d2541}));
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(dp(24), dp(32), dp(24), dp(24));
        scroll.addView(column);
        setContentView(scroll);

        add(column, text("XREAL Stream", 32, TEXT, true), 0);
        connection = text("Подключите очки по USB", 15, MUTED, false);
        add(column, connection, 5);

        LinearLayout media = card();
        add(column, media, 25);
        add(media, text("Источник видео", 14, MUTED, true), 0);
        source = text(title, 22, TEXT, true);
        source.setMaxLines(2);
        add(media, source, 7);
        format = text("", 14, MUTED, false);
        add(media, format, 3);
        Button pick = button("Выбрать видео", 0xff313a56, TEXT);
        pick.setOnClickListener(v -> pickFile());
        add(media, pick, 16);
        Button app = button("Приложение в очки (root)", 0xff313a56, TEXT);
        app.setOnClickListener(v -> chooseApp());
        add(media, app, 10);
        Button plex = button(PlexLogin.status(this), 0xff313a56, TEXT);
        plex.setOnClickListener(v -> PlexLogin.show(this, () -> plex.setText(PlexLogin.status(this))));
        add(media, plex, 10);
        boosteroidBtn = button(BoosteroidBridgeService.status(this), 0xff2b5c49, ACCENT);
        boosteroidBtn.setOnClickListener(v -> startActivity(new Intent(this, BoosteroidActivity.class)));
        add(media, boosteroidBtn, 10);
        Button pad = button("Геймпад для игр в очках", 0xff2b5c49, ACCENT);
        pad.setOnClickListener(v -> startActivity(new Intent(this, GamepadActivity.class)));
        add(media, pad, 10);
        Button files = button("Файлы на очках", 0xff313a56, TEXT);
        files.setOnClickListener(v -> startActivity(new Intent(this, FilesActivity.class)));
        add(media, files, 10);
        appSettings = button("", 0xff313a56, TEXT);
        appSettings.setOnClickListener(v -> chooseAppSettings());
        add(media, appSettings, 10);
        updateAppSettingsLabel();
        btRemote = button("", 0xff313a56, TEXT);
        btRemote.setOnClickListener(v -> chooseBtRemote());
        add(media, btRemote, 10);
        updateBtRemoteLabel();
        tunnel = button("", 0xff313a56, TEXT);
        tunnel.setOnClickListener(v -> chooseTunnel());
        add(media, tunnel, 10);
        updateTunnelLabel();
        Button assistBtn = button("ИИ-ассистент (фото, скриншоты, диалоги)", 0xff313a56, TEXT);
        assistBtn.setOnClickListener(v -> AssistCompanion.show(this));
        add(media, assistBtn, 10);

        LinearLayout controls = card();
        add(column, controls, 13);
        add(controls, text("Воспроизведение", 15, MUTED, true), 0);
        timeline = slider(1000);
        timeline.setContentDescription("Позиция видео");
        add(controls, timeline, 12);
        time = text("0:00  /  —", 14, MUTED, false);
        time.setGravity(Gravity.END);
        add(controls, time, 1);

        LinearLayout row = new LinearLayout(this);
        primary = button("Играть", ACCENT, 0xff13251c);
        stop = button("Стоп", 0xff313a56, TEXT);
        primary.setOnClickListener(v -> {
            if (state != null && state.phase == StreamService.PLAYING) command("PAUSE");
            else if (state != null && state.phase == StreamService.PAUSED) command("RESUME");
            else if (selected != null) play(0);
        });
        stop.setOnClickListener(v -> command("STOP"));
        row.addView(primary, new LinearLayout.LayoutParams(0, dp(53), 2));
        LinearLayout.LayoutParams stopSize = new LinearLayout.LayoutParams(0, dp(53), 1);
        stopSize.leftMargin = dp(10);
        row.addView(stop, stopSize);
        add(controls, row, 18);
        episodeControls = new LinearLayout(this);
        previousEpisode = button("Предыдущая серия", 0xff313a56, TEXT);
        nextEpisode = button("Следующая серия", 0xff313a56, TEXT);
        previousEpisode.setOnClickListener(v -> selectEpisode(-1));
        nextEpisode.setOnClickListener(v -> selectEpisode(1));
        episodeControls.addView(previousEpisode, new LinearLayout.LayoutParams(0, dp(53), 1));
        LinearLayout.LayoutParams nextSize = new LinearLayout.LayoutParams(0, dp(53), 1);
        nextSize.leftMargin = dp(10);
        episodeControls.addView(nextEpisode, nextSize);
        add(controls, episodeControls, 10);
        volumeLabel = text("Громкость · 80%", 15, TEXT, true);
        add(controls, volumeLabel, 21);
        volume = slider(100);
        volume.setProgress(80);
        volume.setContentDescription("Громкость");
        add(controls, volume, 4);
        audioTracks = button("Аудиодорожка", 0xff313a56, TEXT);
        audioTracks.setVisibility(View.GONE);
        audioTracks.setOnClickListener(v -> chooseAudioTrack());
        add(controls, audioTracks, 12);
        phoneButtons = button("", 0xff313a56, TEXT);
        phoneButtons.setOnClickListener(v -> choosePhoneButtons());
        add(controls, phoneButtons, 12);
        updatePhoneButtonsLabel();
        pausedPoll = button("", 0xff313a56, TEXT);
        pausedPoll.setOnClickListener(v -> choosePausedPoll());
        add(controls, pausedPoll, 12);
        updatePausedPollLabel();
        audioOutput = button("", 0xff313a56, TEXT);
        audioOutput.setOnClickListener(v -> chooseAudioMode(true));
        // Кнопка «куда выводить звук» больше не нужна: маршрут выбирает Android
        // (очки = USB-гарнитура, наушники, динамик). Если телефон не сможет
        // отдать дорожку, приложение само вернётся на звук в очках.
        audioOutput.setVisibility(View.GONE);
        audioGain = button("", 0xff313a56, TEXT);
        audioGain.setOnClickListener(v -> chooseAudioMode(false));
        add(controls, audioGain, 12);

        timeline.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onStartTrackingTouch(SeekBar bar) { draggingTime = true; }
            public void onStopTrackingTouch(SeekBar bar) {
                draggingTime = false;
                if (state != null && state.seekable)
                    command("SEEK " + state.duration * bar.getProgress() / 1000);
            }
            public void onProgressChanged(SeekBar bar, int p, boolean user) {
                if (user && state != null && state.duration > 0)
                    showTime(state.duration * p / 1000, state.duration);
            }
        });
        volume.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onStartTrackingTouch(SeekBar bar) { draggingVolume = true; }
            public void onStopTrackingTouch(SeekBar bar) {
                draggingVolume = false;
                command("VOLUME " + bar.getProgress());
            }
            public void onProgressChanged(SeekBar bar, int p, boolean user) {
                volumeLabel.setText("Громкость · " + p + "%");
            }
        });
    }

    private SeekBar slider(int max) {
        SeekBar bar = new SeekBar(this);
        bar.setMax(max);
        bar.setMinHeight(dp(44));
        bar.setProgressTintList(android.content.res.ColorStateList.valueOf(ACCENT));
        bar.setThumbTintList(android.content.res.ColorStateList.valueOf(ACCENT));
        return bar;
    }

    private void pickFile() {
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("video/*");
        picker.addCategory(Intent.CATEGORY_OPENABLE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        picker.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(picker, PICK);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PICK || result != RESULT_OK || data == null) return;
        ArrayList<Uri> files = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                Uri uri = data.getClipData().getItemAt(i).getUri();
                if (uri != null) files.add(uri);
            }
        } else if (data.getData() != null) {
            files.add(data.getData());
        }
        if (files.isEmpty()) return;
        if (state != null && state.phase < StreamService.ENDED) command("STOP");
        session = null;
        external = false;
        playlist = files;
        episode = 0;
        choose(playlist.get(episode), data.getType());
        render();
    }

    private void choose(Uri uri, String hint) {
        selected = uri;
        mime = hint;
        title = AndroidMedia.displayName(this, uri);
    }

    private void selectEpisode(int delta) {
        int target = episode + delta;
        if (target < 0 || target >= playlist.size()) return;
        if (state != null && state.phase < StreamService.ENDED) {
            command(delta > 0 ? "NEXT" : "PREVIOUS");
        } else {
            episode = target;
            choose(playlist.get(episode), mime);
            play(0);
            render();
        }
    }

    private void play(long offset) {
        session = UUID.randomUUID().toString().replace("-", "");
        Intent intent = new Intent(this, StreamService.class).setAction(StreamService.PLAY);
        intent.setData(selected);
        ClipData grants = null;
        for (Uri uri : playlist) {
            if (!"content".equals(uri.getScheme())) continue;
            if (grants == null) grants = ClipData.newRawUri("video", uri);
            else grants.addItem(new ClipData.Item(uri));
        }
        if (grants != null) intent.setClipData(grants);
        if (grants != null || "content".equals(selected.getScheme()))
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        intent.putExtra(StreamService.VIDEO_LIST, playlist.toArray(new Uri[0]));
        intent.putExtra("id", session).putExtra("title", title).putExtra("mime", mime)
                .putExtra("position", Math.min(Integer.MAX_VALUE, offset));
        try {
            startForegroundService(intent);
        } catch (SecurityException error) {
            session = null;
            android.widget.Toast.makeText(this, "Android не разрешил чтение файла",
                    android.widget.Toast.LENGTH_LONG).show();
        }
    }

    private void command(String command) {
        startService(new Intent(this, StreamService.class).setAction(StreamService.CONTROL)
                .putExtra("command", command).putExtra("id", session).putExtra("episode", episode));
    }

    private void chooseAudioMode(boolean route) {
        android.content.SharedPreferences prefs = getSharedPreferences(StreamService.PREFS, MODE_PRIVATE);
        String[] choices = route ? new String[]{"Автоматически (Android)", "Телефон / Bluetooth"} :
                new String[]{"Выкл.", "+6 дБ", "+12 дБ", "+18 дБ"};
        int selected = route ? (prefs.getBoolean(StreamService.PREFER_PHONE_OUTPUT, false) ? 1 : 0)
                : (StreamService.audioMode(this) & 6) >> 1;
        new android.app.AlertDialog.Builder(this).setTitle(route ? "Куда выводить звук" : "Усиление звука")
                .setSingleChoiceItems(choices, selected, (dialog, selection) -> {
                    if (route) {
                        prefs.edit().putBoolean(StreamService.PREFER_PHONE_OUTPUT, selection == 1).apply();
                    } else {
                        prefs.edit().putInt(StreamService.AUDIO_MODE, 1 | (selection << 1)).apply();
                    }
                    if (state != null && state.phase < StreamService.ENDED) {
                        startService(new Intent(this, StreamService.class).setAction(StreamService.CONTROL)
                                .putExtra("id", session).putExtra("audioSettings", true));
                    }
                    updateAudioLabels();
                    dialog.dismiss();
                }).setNegativeButton("Отмена", null).show();
    }

    private void updateAudioLabels() {
        boolean phone = getSharedPreferences(StreamService.PREFS, MODE_PRIVATE)
                .getBoolean(StreamService.PREFER_PHONE_OUTPUT, false);
        audioOutput.setText("Звук · " + (phone ? "Телефон / Bluetooth" : "Автоматически"));
        int gain = (StreamService.audioMode(this) & 6) >> 1;
        audioGain.setText("Усиление · " + (gain == 0 ? "Выкл." : "+" + (gain * 6) + " дБ"));
    }

    private void updatePhoneButtonsLabel() {
        phoneButtons.setText("Кнопки телефона · " + (StreamService.phoneButtonsSeek(this)
                ? "Перемотка ±10 с" : "Громкость"));
    }

    private void updateBtRemoteLabel() {
        String dev = GlassRemoteBridge.selectedDevice(this);
        String name = dev.isEmpty() ? "Выкл" : (GlassRemoteBridge.ALL_EXTERNAL.equals(dev) ? "Все пульты" : dev);
        String stepText = GlassRemoteBridge.formatSeekStep(GlassRemoteBridge.seekStep(this));
        boolean rootOn = GlassRemoteBridge.useRoot(this);
        boolean globalOn = GlassRemoteBridge.isAccessibilityEnabled(this);
        String mode = rootOn ? "root" : (globalOn ? "без root" : "настроить");
        btRemote.setText("Bluetooth-пульт · " + name + " · ±" + stepText + " (" + mode + ")");
    }

    /**
     * Who holds the glasses' USB tunnel. The interface has one owner (usbfs claim), so the
     * setting is not cosmetic: it decides whether the app may touch USB at all.
     */
    private void updateTunnelLabel() {
        String who = XBulk.MODE_LABELS[XBulk.mode(this)];
        if (XBulk.mode(this) != XBulk.MODE_APP && XBulk.daemonPresent) who += " · модуль на связи";
        if (XBulk.mode(this) == XBulk.MODE_MODULE) who += " · USB не трогаем";
        tunnel.setText("USB-туннель · " + who);
    }

    private void chooseTunnel() {
        String[] items = {
                "Авто — туннель держит root-модуль, если он отвечает (по умолчанию)",
                "Только root-модуль — приложение не берёт USB и не просит разрешение",
                "Только приложение — само берёт USB (модуль не установлен)",
        };
        new android.app.AlertDialog.Builder(this).setTitle("Кто держит USB-туннель")
                .setSingleChoiceItems(items, XBulk.mode(this), (dialog, which) -> {
                    getSharedPreferences(StreamService.PREFS, MODE_PRIVATE).edit()
                            .putInt(XBulk.PREF_TUNNEL, which).apply();
                    XBulk.applyMode(this, XBulk.daemonPresent);
                    updateTunnelLabel();
                    dialog.dismiss();
                }).setNegativeButton("Отмена", null).show();
    }

    private void chooseBtRemote() {
        String dev = GlassRemoteBridge.selectedDevice(this);
        String devLabel = dev.isEmpty() ? "Выкл" : (GlassRemoteBridge.ALL_EXTERNAL.equals(dev) ? "Все внешние пульты" : dev);
        int step = GlassRemoteBridge.seekStep(this);
        boolean rootOn = GlassRemoteBridge.useRoot(this);
        boolean globalOn = GlassRemoteBridge.isAccessibilityEnabled(this);
        String[] items = {
                "Выбрать пульт: " + devLabel,
                "Шаг перемотки в плеере: ±" + GlassRemoteBridge.formatSeekStep(step),
                "Использовать root (при выключенном экране): " + (rootOn ? "Вкл" : "Выкл"),
                "Без root (Специальные возможности): " + (globalOn ? "Включён" : "Открыть настройки"),
        };
        new android.app.AlertDialog.Builder(this).setTitle("Проброс Bluetooth-пульта в очки")
                .setItems(items, (dialog, which) -> {
                    if (which == 0) {
                        List<String> found = GlassRemoteBridge.listExternalInputDevices(this);
                        List<String> labels = new ArrayList<>();
                        List<String> values = new ArrayList<>();
                        labels.add("Выкл (не пробрасывать)");
                        values.add("");
                        labels.add("Все внешние Bluetooth-пульты (авто)");
                        values.add(GlassRemoteBridge.ALL_EXTERNAL);
                        for (String name : found) {
                            labels.add(name);
                            values.add(name);
                        }
                        if (!dev.isEmpty() && !GlassRemoteBridge.ALL_EXTERNAL.equals(dev) && !values.contains(dev)) {
                            labels.add(dev + " (не подключён)");
                            values.add(dev);
                        }
                        int cur = Math.max(0, values.indexOf(dev));
                        new android.app.AlertDialog.Builder(this).setTitle("Выберите Bluetooth-пульт")
                                .setSingleChoiceItems(labels.toArray(new String[0]), cur, (d2, pick) -> {
                                    GlassRemoteBridge.setSelectedDevice(this, values.get(pick));
                                    updateBtRemoteLabel();
                                    d2.dismiss();
                                }).setNegativeButton("Отмена", null).show();
                    } else if (which == 1) {
                        int[] choices = GlassRemoteBridge.SEEK_CHOICES;
                        int curIdx = 0;
                        for (int i = 0; i < choices.length; i++) {
                            if (choices[i] <= step) curIdx = i;
                        }
                        LinearLayout box = new LinearLayout(this);
                        box.setOrientation(LinearLayout.VERTICAL);
                        box.setPadding(dp(24), dp(18), dp(24), dp(8));
                        TextView preview = new TextView(this);
                        preview.setTextSize(22);
                        preview.setTextColor(TEXT);
                        preview.setGravity(Gravity.CENTER_HORIZONTAL);
                        preview.setText("±" + GlassRemoteBridge.formatSeekStep(choices[curIdx]));
                        box.addView(preview);
                        SeekBar bar = slider(choices.length - 1);
                        bar.setProgress(curIdx);
                        final int[] pickedSec = {choices[curIdx]};
                        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                            public void onProgressChanged(SeekBar sb, int p, boolean user) {
                                pickedSec[0] = choices[p];
                                preview.setText("±" + GlassRemoteBridge.formatSeekStep(pickedSec[0]));
                            }
                            public void onStartTrackingTouch(SeekBar sb) {}
                            public void onStopTrackingTouch(SeekBar sb) {}
                        });
                        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                        lp.topMargin = dp(16);
                        box.addView(bar, lp);
                        TextView hint = new TextView(this);
                        hint.setText("От 10 секунд до 20 минут");
                        hint.setTextSize(13);
                        hint.setTextColor(MUTED);
                        hint.setGravity(Gravity.CENTER_HORIZONTAL);
                        box.addView(hint);
                        new android.app.AlertDialog.Builder(this)
                                .setTitle("Шаг перемотки в плеере")
                                .setView(box)
                                .setPositiveButton("Сохранить", (d2, btn) -> {
                                    GlassRemoteBridge.setSeekStep(this, pickedSec[0]);
                                    updateBtRemoteLabel();
                                })
                                .setNegativeButton("Отмена", null)
                                .show();
                    } else if (which == 2) {
                        GlassRemoteBridge.setUseRoot(this, !rootOn);
                        updateBtRemoteLabel();
                        chooseBtRemote();
                    } else if (which == 3) {
                        startActivity(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS));
                    }
                }).setNegativeButton("Закрыть", null).show();
    }

    private void updatePausedPollLabel() {
        pausedPoll.setText("Опрос очков на паузе · " + StreamService.PAUSED_POLL_LABELS[StreamService.pausedPoll(this)]);
    }

    private void choosePausedPoll() {
        // Реже — меньше расход батареи, но снятие паузы кнопкой на дужке заметится позже.
        String[] labels = {
                "Авто: 250 мс, через 2 мин — 1 с, через 20 мин — 3 с",
                "250 мс — дужка сразу",
                "1 с",
                "3 с",
                "10 с — экономнее всего с дужкой",
                "Выкл. — продолжать только с телефона (с дужки пойдёт без звука и через 12 с остановится)",
        };
        new android.app.AlertDialog.Builder(this).setTitle("Опрос очков на паузе")
                .setSingleChoiceItems(labels, StreamService.pausedPoll(this), (dialog, which) -> {
                    getSharedPreferences(StreamService.PREFS, MODE_PRIVATE).edit()
                            .putInt(StreamService.PAUSED_POLL, which).apply();
                    updatePausedPollLabel();
                    dialog.dismiss();
                }).setNegativeButton("Отмена", null).show();
    }

    /** Mirror a whole app to the glasses on a virtual display (scrcpy-server, needs root). */
    private void chooseApp() {
        android.content.pm.PackageManager pm = getPackageManager();
        Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        java.util.Map<String, String> names = new java.util.HashMap<>();
        for (android.content.pm.ResolveInfo info : pm.queryIntentActivities(launcher, 0)) {
            String pkg = info.activityInfo.packageName;
            if (!pkg.equals(getPackageName())) names.put(pkg, String.valueOf(info.loadLabel(pm)));
        }
        List<String> all = new ArrayList<>(names.keySet());
        all.sort((a, b) -> names.get(a).compareToIgnoreCase(names.get(b)));
        List<String> recent = AppMirror.recent(this);
        recent.retainAll(names.keySet());
        all.removeAll(recent);
        all.addAll(0, recent);   // last used first

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(8), dp(16), 0);
        android.widget.EditText search = new android.widget.EditText(this);
        search.setHint("Поиск");
        search.setSingleLine(true);
        box.addView(search);
        android.widget.ListView list = new android.widget.ListView(this);
        box.addView(list, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(420)));
        List<String> shown = new ArrayList<>();
        android.widget.ArrayAdapter<String> adapter = new android.widget.ArrayAdapter<>(this,
                android.R.layout.simple_list_item_1, new ArrayList<>());
        list.setAdapter(adapter);
        Runnable filter = () -> {
            String query = search.getText().toString().trim().toLowerCase(Locale.ROOT);
            shown.clear();
            adapter.clear();
            for (String pkg : all) {
                String label = names.get(pkg);
                if (!query.isEmpty() && !label.toLowerCase(Locale.ROOT).contains(query)
                        && !pkg.toLowerCase(Locale.ROOT).contains(query)) continue;
                shown.add(pkg);
                adapter.add((recent.contains(pkg) && query.isEmpty() ? "★ " : "") + label);
            }
        };
        filter.run();
        search.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence t, int a, int b, int c) {}
            public void onTextChanged(CharSequence t, int a, int b, int c) { filter.run(); }
            public void afterTextChanged(android.text.Editable e) {}
        });
        android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(this)
                .setTitle("Какое приложение показать в очках").setView(box)
                .setNegativeButton("Отмена", null).create();
        list.setOnItemClickListener((parent, view, position, id) -> {
            dialog.dismiss();
            String pkg = shown.get(position);
            AppMirror.remember(this, pkg);
            if (state != null && state.phase < StreamService.ENDED) command("STOP");
            session = null;
            external = false;
            Uri uri = new Uri.Builder().scheme(AppMirror.SCHEME).opaquePart(pkg).build();
            playlist = new ArrayList<>(java.util.Collections.singletonList(uri));
            episode = 0;
            choose(uri, "video/h264");
            title = names.get(pkg);
            play(0);
            render();
        });
        dialog.show();
    }

    private void updateAppSettingsLabel() {
        appSettings.setText("Трансляция приложения · " + AppMirror.setting(this, AppMirror.FPS) + " fps · "
                + AppMirror.setting(this, AppMirror.BITRATE) + " Мбит/с · "
                + AppMirror.setting(this, AppMirror.DPI) + " dpi");
    }

    private void chooseAppSettings() {
        android.content.SharedPreferences prefs = getSharedPreferences(StreamService.PREFS, MODE_PRIVATE);
        boolean blank = prefs.getInt(AppMirror.BLANK, 1) == 1, remote = prefs.getInt(RemoteInput.MODE, 1) == 1;
        String[] items = {"Частота кадров", "Битрейт", "Масштаб интерфейса (dpi)",
                "Экран телефона: " + (blank ? "гасить (кнопка питания включает)" : "не трогать"),
                "Пульт/геймпад Bluetooth: " + (remote ? "в очки" : "выкл")};
        new android.app.AlertDialog.Builder(this).setTitle("Трансляция приложения (со следующего запуска)")
                .setItems(items, (dialog, which) -> {
                    if (which >= 3) {
                        String key = which == 3 ? AppMirror.BLANK : RemoteInput.MODE;
                        prefs.edit().putInt(key, (which == 3 ? blank : remote) ? 0 : 1).apply();
                        chooseAppSettings();
                        return;
                    }
                    String key = which == 0 ? AppMirror.FPS : which == 1 ? AppMirror.BITRATE : AppMirror.DPI;
                    int[] values = which == 0 ? AppMirror.FPS_CHOICES : which == 1 ? AppMirror.BITRATE_CHOICES
                            : AppMirror.DPI_CHOICES;
                    String[] labels = new String[values.length];
                    int current = AppMirror.setting(this, key), checked = -1;
                    for (int i = 0; i < values.length; i++) {
                        labels[i] = which == 0 ? values[i] + " fps" + (values[i] == 60 ? " (очки могут не успевать)" : "")
                                : which == 1 ? values[i] + " Мбит/с"
                                : values[i] + " dpi" + (values[i] == 160 ? " — мельче" : values[i] == 320 ? " — крупнее" : "");
                        if (values[i] == current) checked = i;
                    }
                    new android.app.AlertDialog.Builder(this).setTitle(items[which])
                            .setSingleChoiceItems(labels, checked, (inner, choice) -> {
                                getSharedPreferences(StreamService.PREFS, MODE_PRIVATE).edit()
                                        .putInt(key, values[choice]).apply();
                                updateAppSettingsLabel();
                                inner.dismiss();
                            }).setNegativeButton("Отмена", null).show();
                }).setNegativeButton("Закрыть", null).show();
    }

    private void choosePhoneButtons() {
        String[] labels = {"Громкость", "Перемотка ±10 с"};
        new android.app.AlertDialog.Builder(this).setTitle("Кнопки громкости телефона")
                .setSingleChoiceItems(labels, StreamService.phoneButtonsSeek(this) ? 1 : 0, (dialog, which) -> {
                    getSharedPreferences(StreamService.PREFS, MODE_PRIVATE).edit()
                            .putBoolean(StreamService.PHONE_BUTTONS_SEEK, which == 1).apply();
                    updatePhoneButtonsLabel();
                    dialog.dismiss();
                }).setNegativeButton("Отмена", null).show();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (GlassRemoteBridge.handleKeyEvent(this, event)) return true;
        int code = event.getKeyCode();
        StreamService.State playing = StreamService.current;
        if (playing != null && playing.id.equals(session) &&
                (playing.phase == StreamService.PLAYING || playing.phase == StreamService.PAUSED) &&
                (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            if (event.getAction() == KeyEvent.ACTION_DOWN &&
                    (event.getRepeatCount() == 0 || !StreamService.phoneButtonsSeek(this))) {
                startService(new Intent(this, StreamService.class).setAction(StreamService.CONTROL)
                        .putExtra("id", session)
                        .putExtra("volumeKey", code == KeyEvent.KEYCODE_VOLUME_UP ? 1 : -1));
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private void chooseAudioTrack() {
        StreamService.State playing = state;
        if (playing == null || playing.phase >= StreamService.ENDED) return;
        if (playing.audioTracks.isEmpty()) return;
        String[] labels = new String[playing.audioTracks.size()];
        int checked = -1;
        for (int i = 0; i < playing.audioTracks.size(); i++) {
            StreamService.AudioTrack audio = playing.audioTracks.get(i);
            labels[i] = audio.label;
            if (audio.ordinal == playing.audioTrack) checked = i;
        }
        new android.app.AlertDialog.Builder(this).setTitle("Аудиодорожка")
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    int ordinal = playing.audioTracks.get(which).ordinal;
                    startService(new Intent(this, StreamService.class).setAction(StreamService.CONTROL)
                            .putExtra("id", playing.id).putExtra("episode", playing.episode).putExtra("audioTrack", ordinal));
                    dialog.dismiss();
                }).setNegativeButton("Отмена", null).show();
    }

    @Override public void onBackPressed() {
        if (external && state != null && state.phase < StreamService.ENDED) command("STOP");
        else super.onBackPressed();
    }

    private void render() {
        StreamService.State current = StreamService.current;
        rendered = current;
        state = current != null && current.id.equals(session) ? current : null;
        boolean running = state != null && state.phase < StreamService.ENDED;
        boolean canControl = running && state.phase != StreamService.CONNECTING;
        if (state != null) {
            episode = state.episode;
            playlist = state.playlist;
            selected = playlist.get(episode);
            mime = state.mime;
            title = state.title;
        }
        episodeControls.setVisibility(playlist.size() > 1 ? View.VISIBLE : View.GONE);
        previousEpisode.setEnabled(episode > 0 && (!running || canControl));
        nextEpisode.setEnabled(episode + 1 < playlist.size() && (!running || canControl));
        source.setText(title);
        connection.setText(state == null ? "Подключите очки по USB" : state.detail);
        String dimensions = "";
        if (state != null) {
            if (state.sourceWidth > 0 && state.width > 0 &&
                    (state.sourceWidth != state.width || state.sourceHeight != state.height)) {
                dimensions = state.sourceWidth + " × " + state.sourceHeight + " → " +
                        state.width + " × " + state.height;
            } else if (state.width > 0 && state.height > 0) {
                dimensions = state.width + " × " + state.height;
            } else if (state.sourceWidth > 0 && state.sourceHeight > 0) {
                dimensions = state.sourceWidth + " × " + state.sourceHeight;
            }
        }
        format.setText(dimensions);
        format.setVisibility(format.length() == 0 ? View.GONE : View.VISIBLE);
        primary.setText(state != null && state.phase == StreamService.PLAYING ? "Пауза" :
                state != null && state.phase == StreamService.PAUSED ? "Продолжить" : "Играть");
        primary.setEnabled(canControl || (!running && selected != null));
        stop.setEnabled(running);
        primary.setAlpha(primary.isEnabled() ? 1f : 0.48f);
        stop.setAlpha(stop.isEnabled() ? 1f : 0.48f);
        timeline.setEnabled(canControl && state.seekable);
        volume.setEnabled(canControl);
        updateAudioLabels();
        audioTracks.setVisibility(running ? View.VISIBLE : View.GONE);
        audioTracks.setEnabled(canControl && state.audioTracks.size() > 1);
        if (running) {
            String trackName = "";
            for (StreamService.AudioTrack audio : state.audioTracks) {
                if (audio.ordinal == state.audioTrack) trackName = " · " + audio.label;
            }
            audioTracks.setText("Аудиодорожка" + trackName);
        }
        if (!draggingTime && state != null) {
            timeline.setProgress(state.duration > 0
                    ? (int)Math.min(1000, state.position * 1000 / state.duration) : 0);
            showTime(state.position, state.duration);
        }
        if (!draggingVolume && state != null) {
            int level = state.volume;
            if (state.phoneOutput) {
                AudioManager manager = getSystemService(AudioManager.class);
                level = Math.round(manager.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f /
                        Math.max(1, manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)));
            }
            volume.setProgress(level);
            volumeLabel.setText("Громкость · " + level + "%");
        }
        if (external && state != null && state.phase >= StreamService.ENDED && !isFinishing()) {
            if (state.phase == StreamService.ERROR)
                android.widget.Toast.makeText(this, state.detail, android.widget.Toast.LENGTH_LONG).show();
            String end = state.phase == StreamService.ENDED ? "playback_completion" :
                    state.phase == StreamService.ERROR ? "error" : "user";
            Intent result = new Intent("com.mxtech.intent.result.VIEW").setData(selected).putExtra("end_by", end)
                    .putExtra("position", (int)Math.min(Integer.MAX_VALUE, state.position))
                    .putExtra("duration", (int)Math.min(Integer.MAX_VALUE, state.duration));
            setResult(RESULT_OK, result);
            finish();
        }
    }

    private void showTime(long position, long duration) {
        time.setText(clock(position) + "  /  " + (duration > 0 ? clock(duration) : "—"));
    }

    private static String clock(long ms) {
        long sec = Math.max(0, ms) / 1000;
        return String.format(Locale.ROOT, "%d:%02d", sec / 60, sec % 60);
    }
}
