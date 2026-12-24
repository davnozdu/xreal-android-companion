package org.xrealstream;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** The gamepad packet that programs on the glasses read; plain Java, see tests/PadPacketTest. */
final class PadPacket {
    static final int A = 1, B = 1 << 1, X = 1 << 2, Y = 1 << 3, L1 = 1 << 4, R1 = 1 << 5, SELECT = 1 << 6,
            START = 1 << 7, L3 = 1 << 8, R3 = 1 << 9, L2 = 1 << 10, R2 = 1 << 11, GUIDE = 1 << 16;
    static final int UP = 1, RIGHT = 2, DOWN = 4, LEFT = 8;
    static final int SIZE = 22;
    /** In the player byte: the right-hand button confirms in menus, as on the Dendy pad. */
    static final int RIGHT_CONFIRMS = 0x80;

    /** What one device holds down. */
    static final class State {
        int buttons, lx, ly, rx, ry, hat;

        void clear() { buttons = lx = ly = rx = ry = hat = 0; }

        void add(State o) {
            buttons |= o.buttons;
            hat |= o.hat;
            if (Math.abs(o.lx) > Math.abs(lx)) lx = o.lx;
            if (Math.abs(o.ly) > Math.abs(ly)) ly = o.ly;
            if (Math.abs(o.rx) > Math.abs(rx)) rx = o.rx;
            if (Math.abs(o.ry) > Math.abs(ry)) ry = o.ry;
        }
    }

    private PadPacket() {}

    static byte[] build(State s, int player, boolean rightConfirms) {
        ByteBuffer b = ByteBuffer.allocate(SIZE).order(ByteOrder.LITTLE_ENDIAN);
        b.put((byte) 'X').put((byte) 'P').put((byte) 'A').put((byte) 'D').putInt(s.buttons);
        b.putShort((short) s.lx).putShort((short) s.ly).putShort((short) s.rx).putShort((short) s.ry);
        b.putShort((short) ((s.buttons & L2) != 0 ? 32767 : 0)).putShort((short) ((s.buttons & R2) != 0 ? 32767 : 0));
        b.put((byte) s.hat).put((byte) (player | (rightConfirms ? RIGHT_CONFIRMS : 0)));
        return b.array();
    }

    /** True when nothing is held: the packet needs no repeating. */
    static boolean idle(byte[] p) {
        for (int i = 4; i < 21; i++) if (p[i] != 0) return false;
        return true;
    }

    /** Eight directions from a touch at (dx, dy) of the cross's centre, y down; 0 in the middle. */
    static int direction(float dx, float dy, float dead) {
        if (dx * dx + dy * dy < dead * dead) return 0;
        double turn = Math.toDegrees(Math.atan2(dy, dx));
        // diagonals get less than their 45 degrees: a straight run must not turn into a jump
        int hat = 0;
        if (Math.abs(turn) < 70) hat |= RIGHT;
        if (Math.abs(turn) > 110) hat |= LEFT;
        if (turn > 20 && turn < 160) hat |= DOWN;
        if (turn < -20 && turn > -160) hat |= UP;
        return hat;
    }
}
