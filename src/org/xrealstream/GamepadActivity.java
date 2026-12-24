package org.xrealstream;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.drawable.GradientDrawable;
import android.hardware.input.InputManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The phone as a gamepad for "Ретро-игры" on the glasses: real pads connected to the phone are
 * passed on (two players), and the screen itself is a pad.
 */
public final class GamepadActivity extends Activity implements InputManager.InputDeviceListener {
    private static final String LAYOUT = "pad_layout", PLAYER = "pad_player";
    private final Handler ui = new Handler(Looper.getMainLooper());
    /** Real pads by device id, in the order in which they were first used. */
    private final Map<Integer, Pad> pads = new LinkedHashMap<>();
    private final PadPacket.State touch = new PadPacket.State();
    private PadLink link;
    private String linkError;
    private boolean menu;
    private int layout, touchPlayer;
    private PadView view;
    private TextView status;
    private Button layoutButton, playerButton;

    private static final class Pad {
        final PadPacket.State state = new PadPacket.State();
        int keys, axisButtons, keyHat, axisHat;
    }

    private final Runnable ticker = new Runnable() {
        @Override public void run() { showStatus(); ui.postDelayed(this, 700); }
    };

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (android.os.Build.VERSION.SDK_INT >= 28)
            getWindow().getAttributes().layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        SharedPreferences prefs = prefs();
        layout = Math.max(0, Math.min(PadView.FULL, prefs.getInt(LAYOUT, PadView.DENDY)));
        touchPlayer = prefs.getInt(PLAYER, 0) & 1;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xff08090c);
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(28), dp(6), dp(28), 0);
        status = new TextView(this);
        status.setTextColor(0xff9aa4b8);
        status.setTextSize(13);
        status.setMaxLines(2);
        bar.addView(status, new LinearLayout.LayoutParams(0, -2, 1));
        layoutButton = chip(bar, () -> {
            layout = (layout + 1) % PadView.NAMES.length;
            prefs().edit().putInt(LAYOUT, layout).apply();
            view.setLayout(layout);
            labels();
        });
        playerButton = chip(bar, () -> {
            view.release();
            touchPlayer ^= 1;
            prefs().edit().putInt(PLAYER, touchPlayer).apply();
            labels();
        });
        chip(bar, this::pressMenu).setText("Меню игры");
        chip(bar, this::finish).setText("Закрыть");
        root.addView(bar);
        view = new PadView(this, s -> { touch.clear(); touch.add(s); flush(); });
        view.setLayout(layout);
        root.addView(view, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
        labels();
    }

    private SharedPreferences prefs() { return getSharedPreferences(StreamService.PREFS, MODE_PRIVATE); }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private Button chip(LinearLayout bar, Runnable action) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setTextSize(13);
        b.setTextColor(0xffe8ecf4);
        b.setFocusable(false);          // a pad's cross must not walk over the buttons
        GradientDrawable d = new GradientDrawable();
        d.setColor(0xff232833);
        d.setCornerRadius(dp(12));
        b.setBackground(d);
        b.setPadding(dp(14), 0, dp(14), 0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-2, dp(40));
        p.leftMargin = dp(8);
        bar.addView(b, p);
        return b;
    }

    private void labels() {
        layoutButton.setText("Кнопки: " + PadView.NAMES[layout]);
        playerButton.setText("Экран: игрок " + (touchPlayer + 1));
    }

    private void showStatus() {
        String s = linkError != null ? linkError
                : link != null && link.linked() ? "Очки на связи"
                : "Ждём очки: откройте в них «Ретро-игры»";
        if (!pads.isEmpty()) s += " · геймпадов: " + pads.size();
        status.setText(s);
    }

    @Override
    protected void onStart() {
        super.onStart();
        try {
            link = new PadLink(this);
            linkError = null;
        } catch (IOException e) {
            linkError = "Порт геймпада занят: " + e.getMessage();
        }
        getSystemService(InputManager.class).registerInputDeviceListener(this, ui);
        ui.post(ticker);
    }

    @Override
    protected void onPause() {
        releaseAll();
        super.onPause();
    }

    @Override
    protected void onStop() {
        ui.removeCallbacksAndMessages(null);
        menu = false;
        getSystemService(InputManager.class).unregisterInputDeviceListener(this);
        PadLink old = link;
        link = null;
        // the last packets say that everything is up: give them their repeats
        if (old != null) ui.postDelayed(old::close, 250);
        super.onStop();
    }

    @Override
    public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused) { releaseAll(); return; }
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    private void releaseAll() {
        for (Pad p : pads.values()) { p.keys = p.axisButtons = p.keyHat = p.axisHat = 0; p.state.clear(); }
        view.release();
    }

    private void pressMenu() {
        menu = true;
        flush();
        ui.postDelayed(() -> { menu = false; flush(); }, 120);
    }

    private void flush() {
        if (link == null) return;
        PadPacket.State[] players = {new PadPacket.State(), new PadPacket.State()};
        boolean[] real = new boolean[PadLink.PLAYERS];
        int i = 0;
        for (Pad p : pads.values()) {
            int player = Math.min(i++, PadLink.PLAYERS - 1);
            players[player].add(p.state);
            real[player] |= p.state.buttons != 0 || p.state.hat != 0;
        }
        players[touchPlayer].add(touch);
        if (menu) players[0].buttons |= PadPacket.GUIDE;
        for (int k = 0; k < PadLink.PLAYERS; k++)
            link.set(k, PadPacket.build(players[k], k, k == touchPlayer && !real[k] && layout != PadView.FULL));
    }

    // ---- real pads ----

    private Pad pad(int device) {
        Pad p = pads.get(device);
        if (p == null) { p = new Pad(); pads.put(device, p); showStatus(); }
        return p;
    }

    private void update(Pad p) {
        p.state.buttons = p.keys | p.axisButtons;
        p.state.hat = p.keyHat | p.axisHat;
        flush();
    }

    private static boolean isPad(InputDevice d) {
        if (d == null) return false;
        int s = d.getSources();
        return (s & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (s & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
    }

    private static int button(int code) {
        switch (code) {
            case KeyEvent.KEYCODE_BUTTON_A: return PadPacket.A;
            case KeyEvent.KEYCODE_BUTTON_B: return PadPacket.B;
            case KeyEvent.KEYCODE_BUTTON_X: return PadPacket.X;
            case KeyEvent.KEYCODE_BUTTON_Y: return PadPacket.Y;
            case KeyEvent.KEYCODE_BUTTON_L1: return PadPacket.L1;
            case KeyEvent.KEYCODE_BUTTON_R1: return PadPacket.R1;
            case KeyEvent.KEYCODE_BUTTON_L2: return PadPacket.L2;
            case KeyEvent.KEYCODE_BUTTON_R2: return PadPacket.R2;
            case KeyEvent.KEYCODE_BUTTON_THUMBL: return PadPacket.L3;
            case KeyEvent.KEYCODE_BUTTON_THUMBR: return PadPacket.R3;
            case KeyEvent.KEYCODE_BACK:                    // Select of many Android pads
            case KeyEvent.KEYCODE_BUTTON_SELECT: return PadPacket.SELECT;
            case KeyEvent.KEYCODE_BUTTON_START: return PadPacket.START;
            case KeyEvent.KEYCODE_BUTTON_MODE: return PadPacket.GUIDE;
            default: return 0;
        }
    }

    private static int arrow(int code) {
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP: return PadPacket.UP;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return PadPacket.RIGHT;
            case KeyEvent.KEYCODE_DPAD_DOWN: return PadPacket.DOWN;
            case KeyEvent.KEYCODE_DPAD_LEFT: return PadPacket.LEFT;
            default: return 0;
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int bit = button(e.getKeyCode()), way = arrow(e.getKeyCode());
        if ((bit == 0 && way == 0) || !isPad(e.getDevice())) return super.dispatchKeyEvent(e);
        Pad p = pad(e.getDeviceId());
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        p.keys = down ? p.keys | bit : p.keys & ~bit;
        p.keyHat = down ? p.keyHat | way : p.keyHat & ~way;
        update(p);
        return true;
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent e) {
        if ((e.getSource() & InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK
                || e.getAction() != MotionEvent.ACTION_MOVE) return super.dispatchGenericMotionEvent(e);
        Pad p = pad(e.getDeviceId());
        p.state.lx = stick(e.getAxisValue(MotionEvent.AXIS_X));
        p.state.ly = stick(e.getAxisValue(MotionEvent.AXIS_Y));
        p.state.rx = stick(e.getAxisValue(MotionEvent.AXIS_Z));
        p.state.ry = stick(e.getAxisValue(MotionEvent.AXIS_RZ));
        float l = Math.max(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE));
        float r = Math.max(e.getAxisValue(MotionEvent.AXIS_RTRIGGER), e.getAxisValue(MotionEvent.AXIS_GAS));
        p.axisButtons = (l > 0.3f ? PadPacket.L2 : 0) | (r > 0.3f ? PadPacket.R2 : 0);
        float x = e.getAxisValue(MotionEvent.AXIS_HAT_X), y = e.getAxisValue(MotionEvent.AXIS_HAT_Y);
        p.axisHat = (y < -0.5f ? PadPacket.UP : 0) | (x > 0.5f ? PadPacket.RIGHT : 0)
                | (y > 0.5f ? PadPacket.DOWN : 0) | (x < -0.5f ? PadPacket.LEFT : 0);
        update(p);
        return true;
    }

    private static int stick(float v) {
        int i = Math.round(Math.max(-1f, Math.min(1f, v)) * 32767f);
        return Math.abs(i) < 4000 ? 0 : i;
    }

    @Override public void onInputDeviceAdded(int id) {}
    @Override public void onInputDeviceChanged(int id) {}
    @Override public void onInputDeviceRemoved(int id) {
        List<Integer> gone = new ArrayList<>();
        for (int k : pads.keySet()) if (k == id) gone.add(k);
        for (int k : gone) pads.remove(k);
        flush();
        showStatus();
    }
}
