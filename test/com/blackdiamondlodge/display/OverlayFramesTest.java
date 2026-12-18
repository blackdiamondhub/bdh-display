package com.blackdiamondlodge.display;

import com.blackdiamondlodge.display.AssistantOverlayState.Mode;

/**
 * Plain-JVM tests (no JUnit); run by build.sh. Exits non-zero on the first failure.
 *
 * <p>Drives the real state machine and geometry through a copy of
 * AssistantOverlay's update / frame-callback logic (the View itself can't run on
 * the JVM) and checks what is on screen when a notice replaces a moving wave.
 */
public final class OverlayFramesTest {
    private static int passed;

    public static void main(String[] args) {
        rule();
        for (String how : new String[] {"error", "lost", "busy"}) noticeFromMovingWave(how);
        noticeFromFrameCallback();
        System.out.println("OverlayFramesTest: " + passed + " passed");
    }

    private static void rule() {
        eq("idle loop: draw", OverlayFrames.drawOnUpdate(false, false, false), true);
        eq("loop running, same moving mode: the next vsync draws", OverlayFrames.drawOnUpdate(true, false, true), false);
        eq("loop running, new moving mode: draw now", OverlayFrames.drawOnUpdate(true, true, true), true);
        eq("loop about to stop: draw now", OverlayFrames.drawOnUpdate(true, true, false), true);
        eq("loop about to stop, same mode: draw now", OverlayFrames.drawOnUpdate(true, false, false), true);
    }

    /** An input (not a frame) moves a speaking/listening ribbon to a notice between two vsyncs. */
    private static void noticeFromMovingWave(String how) {
        Sim v = new Sim();
        v.input(0, () -> v.s.wake(0));
        long t = 16;
        for (; t < 2000; t += 16) {
            if (t == 1000) v.input(t, () -> v.s.wire("listening", false, 1000));
            v.frame(t);
        }
        eq(how + ": listening", v.s.mode(), Mode.LISTENING);
        eq(how + ": loop running", v.looping, true);
        eq(how + ": ribbon moving on screen", spread(v.g.primary) > 60f, true);
        int draws = v.draws;
        long at = t - 8;  // between vsyncs
        if (how.equals("error")) v.input(at, () -> v.s.conversationEnd("error", "Sorry, I can't reach the assistant right now.", at));
        else if (how.equals("busy")) v.input(at, () -> v.s.conversationEnd("busy", null, at));
        else v.input(at, () -> v.s.lost(at));
        Mode want = how.equals("error") ? Mode.ERROR : Mode.OFFLINE;
        eq(how + ": notice", v.s.mode(), want);
        eq(how + ": drawn on entry", v.draws, draws + 1);
        eq(how + ": loop stopped", v.looping, false);
        eq(how + ": flat line on screen", spread(v.g.primary), 0f);
        eq(how + ": no ribbons", v.g.ribbons, false);
        eq(how + ": fully opaque before the fade", v.s.opacity(at), 1f);
        eq(how + ": one timer to the fade start", v.s.nextChangeMs(at), AssistantOverlayState.NOTICE_MS);
        // Still flat (and no extra draws) right up to the fade.
        eq(how + ": still flat before the fade", v.s.moving(at + AssistantOverlayState.NOTICE_MS - 1), false);
        eq(how + ": no frames while still", v.draws, draws + 1);
    }

    /** The frame callback itself sees the mode change (a ticked transition): it draws too. */
    private static void noticeFromFrameCallback() {
        Sim v = new Sim();
        v.input(0, () -> v.s.wake(0));
        for (long t = 16; t < 400; t += 16) v.frame(t);
        eq("frame: wake moving", spread(v.g.primary) > 1f, true);
        // Lost mid-swell, recorded without an update (as if applied just before this vsync).
        v.s.lost(400);
        int draws = v.draws;
        v.frame(416);
        eq("frame: offline", v.s.mode(), Mode.OFFLINE);
        eq("frame: drawn", v.draws, draws + 1);
        eq("frame: flat", spread(v.g.primary), 0f);
        eq("frame: loop stopped", v.looping, false);
    }

    /** AssistantOverlay.update() and its frame callback, minus the Views. */
    private static final class Sim {
        final AssistantOverlayState s = new AssistantOverlayState();
        final WaveGeometry g = new WaveGeometry();
        Mode shown = Mode.IDLE;
        boolean looping;
        int draws;
        long last = -1;

        Sim() { g.layout(1420, 205); }

        void input(long now, Runnable r) {
            r.run();
            update(now);
        }

        void update(long now) {
            s.tick(now);
            Mode m = s.mode();
            boolean changed = m != shown;
            shown = m;
            if (s.visible(now) && OverlayFrames.drawOnUpdate(looping, changed, s.moving(now))) draw(now);
            looping = s.moving(now);  // schedule(): start or stop the loop
        }

        void frame(long now) {
            if (!looping) return;
            Mode before = s.mode();
            s.tick(now);
            if (s.mode() != before || !s.moving(now)) {
                looping = false;
                update(now);
                return;
            }
            draw(now);
        }

        void draw(long now) {
            draws++;
            float dt = last < 0 ? 16f : now - last;
            last = now;
            g.frame(s.mode(), s.elapsed(now), now / 1000f, 1f, false, dt);
        }
    }

    private static float spread(float[] ys) {
        float lo = Float.MAX_VALUE, hi = -Float.MAX_VALUE;
        for (float y : ys) { lo = Math.min(lo, y); hi = Math.max(hi, y); }
        return hi - lo;
    }

    private static void eq(String what, Object got, Object want) {
        if (got == null ? want != null : !got.equals(want)) {
            System.err.println("FAIL " + what + ": got " + got + ", want " + want);
            System.exit(1);
        }
        passed++;
    }
}
