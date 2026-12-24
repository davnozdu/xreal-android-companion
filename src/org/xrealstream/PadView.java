package org.xrealstream;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Build;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** The on-screen pad: a cross on the left, the console's own buttons on the right. */
final class PadView extends View {
    static final int DENDY = 0, SEGA = 1, FULL = 2;
    static final String[] NAMES = {"Dendy", "Sega", "Все кнопки"};

    interface Listener { void onPad(PadPacket.State state); }

    private static final int RED = 0xffb3262e, DARK = 0xff2c3038, TURBO = 0xff7a4a2a, TEXT = 0xffe8ecf4;

    private static final class Key {
        final String label;
        final int bits, color;
        final float x, y, r;     // x from the right edge, y from the vertical middle, in units
        final boolean pill;
        Key(String label, int bits, int color, float x, float y, float r, boolean pill) {
            this.label = label; this.bits = bits; this.color = color;
            this.x = x; this.y = y; this.r = r; this.pill = pill;
        }
    }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final PadPacket.State state = new PadPacket.State();
    private final Listener listener;
    private final List<Key> keys = new ArrayList<>();
    private int layout = DENDY;
    private int crossPointer = -1;
    private float unit, crossX, crossY, crossR;

    PadView(Context context, Listener listener) {
        super(context);
        this.listener = listener;
        paint.setTextAlign(Paint.Align.CENTER);
        setLayout(DENDY);
    }

    void setLayout(int value) {
        layout = value;
        keys.clear();
        if (value == DENDY) {
            key("B", PadPacket.A, RED, 3.3f, 0.75f, 0.85f);
            key("A", PadPacket.B, RED, 1.25f, 0.75f, 0.85f);
            key("турбо B", PadPacket.X, TURBO, 3.3f, -1.15f, 0.7f);
            key("турбо A", PadPacket.Y, TURBO, 1.25f, -1.15f, 0.7f);
        } else if (value == SEGA) {
            key("A", PadPacket.X, DARK, 4.6f, 1.15f, 0.75f);
            key("B", PadPacket.A, DARK, 2.85f, 0.8f, 0.75f);
            key("C", PadPacket.B, DARK, 1.1f, 0.45f, 0.75f);
            key("X", PadPacket.L1, DARK, 4.6f, -0.6f, 0.55f);
            key("Y", PadPacket.Y, DARK, 2.95f, -0.95f, 0.55f);
            key("Z", PadPacket.R1, DARK, 1.3f, -1.3f, 0.55f);
        } else {
            key("A", PadPacket.A, 0xff2e7d4f, 2.5f, 1.8f, 0.72f);
            key("B", PadPacket.B, RED, 1.1f, 0.45f, 0.72f);
            key("X", PadPacket.X, 0xff2f5fa8, 3.9f, 0.45f, 0.72f);
            key("Y", PadPacket.Y, 0xff9a7a1e, 2.5f, -0.9f, 0.72f);
            keys.add(new Key("L", PadPacket.L1, DARK, -1.6f, -2.15f, 0.42f, true));
            keys.add(new Key("R", PadPacket.R1, DARK, 1.6f, -2.15f, 0.42f, true));
        }
        release();
        invalidate();
    }

    private void key(String label, int bits, int color, float x, float y, float r) {
        keys.add(new Key(label, bits, color, x, y, r, false));
    }

    void release() {
        crossPointer = -1;
        state.clear();
        listener.onPad(state);
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        unit = Math.min(h / 5.4f, w / 13f);
        crossR = unit * 1.95f;
        crossX = unit * 2.7f;
        crossY = h / 2f + unit * 0.35f;
        if (Build.VERSION.SDK_INT >= 29)     // the thumb on the cross must not turn into "back"
            setSystemGestureExclusionRects(Collections.singletonList(
                    new Rect(0, (int) (crossY - crossR), (int) crossX, (int) (crossY + crossR))));
    }

    /** Below zero: counted from the left edge. */
    private float x(Key k) { return k.x < 0 ? -k.x * unit : getWidth() - k.x * unit; }
    private float y(Key k) { return getHeight() / 2f + k.y * unit; }
    /** SELECT and START: side by side, or one above the other where six buttons leave less room. */
    private float smallX(int i) {
        if (layout == SEGA) return (crossX + crossR + getWidth() - 5.4f * unit) / 2;
        return getWidth() / 2f + (i == 0 ? -1.05f : 1.05f) * unit;
    }
    private float smallY(int i) { return getHeight() / 2f + (layout == SEGA && i == 0 ? 0.65f : 1.75f) * unit; }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int action = e.getActionMasked(), index = e.getActionIndex();
        if (action == MotionEvent.ACTION_CANCEL) { release(); return true; }
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
            float dx = e.getX(index) - crossX, dy = e.getY(index) - crossY;
            if (crossPointer < 0 && Math.hypot(dx, dy) < crossR * 1.35f) crossPointer = e.getPointerId(index);
        }
        int buttons = 0, hat = 0;
        for (int i = 0; i < e.getPointerCount(); i++) {
            boolean up = i == index && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP);
            if (e.getPointerId(i) == crossPointer) {
                if (up) crossPointer = -1;
                else hat = PadPacket.direction(e.getX(i) - crossX, e.getY(i) - crossY, crossR * 0.22f);
            } else if (!up) buttons |= at(e.getX(i), e.getY(i));
        }
        if ((buttons & ~state.buttons) != 0 || (hat != 0 && hat != state.hat))
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);
        if (buttons != state.buttons || hat != state.hat) {
            state.buttons = buttons;
            state.hat = hat;
            listener.onPad(state);
            invalidate();
        }
        return true;
    }

    /** A thumb between two buttons presses both, as on a real pad. */
    private int at(float px, float py) {
        int bits = 0;
        for (Key k : keys) {
            float dx = px - x(k), dy = py - y(k), r = k.r * unit;
            if (k.pill ? Math.abs(dx) < r * 2.6f && Math.abs(dy) < r * 1.5f : Math.hypot(dx, dy) < r * 1.32f) bits |= k.bits;
        }
        for (int i = 0; i < 2; i++)
            if (Math.abs(px - smallX(i)) < unit * 0.95f && Math.abs(py - smallY(i)) < unit * 0.55f)
                bits |= i == 0 ? PadPacket.SELECT : PadPacket.START;
        return bits;
    }

    @Override
    protected void onDraw(Canvas c) {
        float arm = crossR * 0.36f, round = arm * 0.3f;
        paint.setColor(DARK);
        c.drawRoundRect(new RectF(crossX - crossR, crossY - arm, crossX + crossR, crossY + arm), round, round, paint);
        c.drawRoundRect(new RectF(crossX - arm, crossY - crossR, crossX + arm, crossY + crossR), round, round, paint);
        int[][] arrows = {{PadPacket.UP, 0, -1}, {PadPacket.RIGHT, 1, 0}, {PadPacket.DOWN, 0, 1}, {PadPacket.LEFT, -1, 0}};
        for (int[] a : arrows) {
            paint.setColor((state.hat & a[0]) != 0 ? TEXT : 0xff596070);
            c.drawCircle(crossX + a[1] * crossR * 0.72f, crossY + a[2] * crossR * 0.72f, arm * 0.36f, paint);
        }
        for (Key k : keys) {
            float x = x(k), y = y(k), r = k.r * unit;
            RectF box = k.pill ? new RectF(x - r * 2.4f, y - r, x + r * 2.4f, y + r) : new RectF(x - r, y - r, x + r, y + r);
            button(c, box, r, k.label, k.color, (state.buttons & k.bits) != 0, k.label.length() > 1 ? 0.3f * unit : r * 0.8f);
        }
        for (int i = 0; i < 2; i++) {
            float x = smallX(i), y = smallY(i), h = unit * 0.3f;
            int bit = i == 0 ? PadPacket.SELECT : PadPacket.START;
            button(c, new RectF(x - unit * 0.8f, y - h, x + unit * 0.8f, y + h), h, i == 0 ? "SELECT" : "START",
                    DARK, (state.buttons & bit) != 0, unit * 0.27f);
        }
    }

    private void button(Canvas c, RectF box, float round, String label, int color, boolean down, float text) {
        paint.setColor(down ? TEXT : color);
        c.drawRoundRect(box, round, round, paint);
        paint.setColor(down ? 0xff14161b : TEXT);
        paint.setTextSize(text);
        c.drawText(label, box.centerX(), box.centerY() - (paint.ascent() + paint.descent()) / 2, paint);
    }
}
