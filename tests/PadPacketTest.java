package org.xrealstream;

import java.util.Arrays;

/** Run by tests/run.sh; no Android needed. */
public final class PadPacketTest {
    private static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }

    public static void main(String[] a) {
        PadPacket.State s = new PadPacket.State();
        check(PadPacket.idle(PadPacket.build(s, 1, true)), "idle whatever the player byte says");
        s.buttons = PadPacket.A | PadPacket.START | PadPacket.GUIDE;
        s.hat = PadPacket.UP | PadPacket.RIGHT;
        s.lx = -32767;
        byte[] want = {'X', 'P', 'A', 'D', (byte) 0x81, 0, 1, 0, 1, (byte) 0x80, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 3, (byte) 0x81};
        check(Arrays.equals(want, PadPacket.build(s, 1, true)), "layout");
        check(!PadPacket.idle(want), "not idle");
        PadPacket.State t = new PadPacket.State();
        t.lx = 100; t.buttons = PadPacket.B; t.add(s);
        check(t.lx == -32767 && t.buttons == (s.buttons | PadPacket.B) && t.hat == 3, "merge");
        int[] ways = {PadPacket.RIGHT, PadPacket.RIGHT | PadPacket.DOWN, PadPacket.DOWN, PadPacket.DOWN | PadPacket.LEFT,
                PadPacket.LEFT, PadPacket.LEFT | PadPacket.UP, PadPacket.UP, PadPacket.UP | PadPacket.RIGHT};
        for (int d = 0; d < 360; d++) {
            float x = (float) Math.cos(Math.toRadians(d)) * 100, y = (float) Math.sin(Math.toRadians(d)) * 100;
            int hat = PadPacket.direction(x, y, 20);
            check(hat != 0 && (hat & 5) != 5 && (hat & 10) != 10, "no gaps, no opposites at " + d);
            if (d % 45 == 0) check(hat == ways[d / 45], "direction " + d);
        }
        check(PadPacket.direction(5, 5, 20) == 0, "middle");
        check(FileNames.clean("a/b..c?.nes").equals("a_b.c_.nes") && FileNames.clean("..").equals("file")
                && FileNames.clean("Танчики (1990).nes").equals("Танчики (1990).nes"), "names");
        System.out.println("PadPacketTest: ok");
    }
}
