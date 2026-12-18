package com.blackdiamondlodge.display;

import com.blackdiamondlodge.display.AssistantOverlayState.Mode;

/** Plain-JVM tests (no JUnit); run by build.sh. Exits non-zero on the first failure. */
public final class WaveGeometryTest {
    private static int passed;

    public static void main(String[] args) {
        WaveGeometry g = new WaveGeometry();
        g.layout(1420, 205);
        eq("x starts inset", g.xs[0], 6f);
        eq("x ends inset", g.xs[WaveGeometry.STEPS], 1414f);

        // Still states: a flat line at mid height, no ribbons, dimmer for notices.
        g.frame(Mode.OFFLINE, 0, 0, 1f, false, 16);
        eq("offline flat", spread(g.primary), 0f);
        eq("offline no ribbons", g.ribbons, false);
        eq("offline dim line", g.lineAlpha, .6f);
        near("offline at mid", g.primary[40], 102.5f, 1e-3f);

        // Loud speaking stays inside the strip; ribbons on.
        g.reset();
        float max = 0;
        boolean finite = true;
        for (int f = 0; f < 600; f++) {
            g.frame(Mode.SPEAKING, f * 16L, f * .016f, 1f, false, 16);
            for (int i = 0; i <= WaveGeometry.STEPS; i++) {
                finite &= Float.isFinite(g.primary[i]) && Float.isFinite(g.secondary[i]);
                max = Math.max(max, Math.abs(g.primary[i] - 102.5f) + g.primaryWidth[i]);
                max = Math.max(max, Math.abs(g.secondary[i] - 102.5f) + g.secondaryWidth[i]);
            }
        }
        eq("finite", finite, true);
        eq("speaking ribbons", g.ribbons, true);
        eq("loud speaking inside the strip", max <= 102.5f, true);
        eq("loud speaking is big", max > 60f, true);
        // Tapered ends: the first and last points sit on the centre line.
        near("tapered start", g.primary[0], 102.5f, 1e-3f);
        near("tapered end", g.primary[WaveGeometry.STEPS], 102.5f, 1e-3f);

        // Listening follows the level: silence settles to a small ripple.
        g.reset();
        for (int f = 0; f < 120; f++) g.frame(Mode.LISTENING, f * 16L, f * .016f, 0f, false, 16);
        float quiet = spread(g.primary);
        g.reset();
        for (int f = 0; f < 120; f++) g.frame(Mode.LISTENING, f * 16L, f * .016f, 1f, false, 16);
        float loud = spread(g.primary);
        eq("silence is small", quiet < 30f, true);
        eq("level grows the wave", loud > quiet * 5, true);

        // A mode change eases instead of jumping.
        g.reset();
        for (int f = 0; f < 60; f++) g.frame(Mode.SPEAKING, f * 16L, f * .016f, 1f, false, 16);
        float before = g.amp;
        g.frame(Mode.THINKING, 0, 1f, 0f, false, 16);
        near("amp continuous across a change", g.amp, before, 1e-3f);
        for (int f = 1; f < 60; f++) g.frame(Mode.THINKING, f * 16L, 1f + f * .016f, 0f, false, 16);
        near("eased to thinking", g.amp, .13f, .01f);

        // Wake swells and settles.
        g.reset();
        g.frame(Mode.WAKE, 0, 0, 0, false, 16);
        float start = g.amp;
        g.frame(Mode.WAKE, AssistantOverlayState.WAKE_MS / 2, .4f, 0, false, 16);
        eq("wake swells", g.amp > start + .3f, true);

        // End settles to nothing with no ribbons.
        g.frame(Mode.END, AssistantOverlayState.END_HOLD_MS + AssistantOverlayState.FADE_MS, 2f, 0, false, 16);
        eq("end no ribbons", g.ribbons, false);
        near("end flat after fade", g.amp, 0f, .01f);

        // Reduced motion: the same input gives the same shape, frame after frame.
        g.reset();
        g.frame(Mode.SPEAKING, 100, 1f, .3f, true, 16);
        float[] a = g.primary.clone();
        g.frame(Mode.SPEAKING, 900, 7f, .9f, true, 16);
        boolean same = true;
        for (int i = 0; i < a.length; i++) same &= a[i] == g.primary[i];
        eq("reduced motion is fixed", same, true);
        // A notice entered from a moving wave is drawn once with no frames after it:
        // that one frame must already be the flat line, not an eased moment of the ribbon.
        for (Mode notice : new Mode[] {Mode.OFFLINE, Mode.ERROR}) {
            g.reset();
            for (int f = 0; f < 60; f++) g.frame(Mode.LISTENING, f * 16L, f * .016f, 1f, false, 16);
            eq("moving before " + notice, spread(g.primary) > 60f, true);
            g.frame(notice, 0, 1f, 0f, false, 16);
            eq(notice + " flat on its first frame", spread(g.primary), 0f);
            eq(notice + " amp 0 at once", g.amp, 0f);
            eq(notice + " line only", g.ribbons, false);
        }

        System.out.println("WaveGeometryTest: " + passed + " passed");
    }

    private static float spread(float[] ys) {
        float lo = Float.MAX_VALUE, hi = -Float.MAX_VALUE;
        for (float y : ys) { lo = Math.min(lo, y); hi = Math.max(hi, y); }
        return hi - lo;
    }

    private static void near(String what, float got, float want, float tol) {
        if (Math.abs(got - want) > tol) {
            System.err.println("FAIL " + what + ": got " + got + ", want " + want);
            System.exit(1);
        }
        passed++;
    }

    private static void eq(String what, Object got, Object want) {
        if (got == null ? want != null : !got.equals(want)) {
            System.err.println("FAIL " + what + ": got " + got + ", want " + want);
            System.exit(1);
        }
        passed++;
    }
}
