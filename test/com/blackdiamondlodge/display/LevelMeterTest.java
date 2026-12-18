package com.blackdiamondlodge.display;

/** Plain-JVM tests (no JUnit); run by build.sh. Exits non-zero on the first failure. */
public final class LevelMeterTest {
    private static int passed;

    public static void main(String[] args) {
        mapping();
        pcmWindows();
        smoothing();
        staleAndClear();
        generations();
        playbackLevels();
        System.out.println("LevelMeterTest: " + passed + " passed");
    }

    private static void mapping() {
        eq("silence", LevelMeter.norm(0, 100), 0f);
        eq("no samples", LevelMeter.norm(5, 0), 0f);
        eq("floor", LevelMeter.normDb(LevelMeter.FLOOR_DBFS), 0f);
        eq("top", LevelMeter.normDb(LevelMeter.TOP_DBFS), 1f);
        eq("clamped high", LevelMeter.normDb(0), 1f);
        eq("clamped low", LevelMeter.normDb(-90), 0f);
        near("midway", LevelMeter.normDb((LevelMeter.FLOOR_DBFS + LevelMeter.TOP_DBFS) / 2), .5f, 1e-4f);
        // A -20 dBFS tone: amplitude 3277 -> (−20+50)/35.
        near("-20 dBFS", LevelMeter.norm(3277.0 * 3277 * 10, 10), 30f / 35f, .01f);
    }

    /** 16 kHz mic, 40 ms windows: one level per 640 samples, published with the producer's time. */
    private static void pcmWindows() {
        LevelMeter m = new LevelMeter(16000, 40);
        m.setActive(true);
        byte[] loud = pcm(640, 8000);
        m.pcm(loud, 0, loud.length - 2, 100);
        eq("partial window publishes nothing", m.raw(100), 0f);
        m.pcm(loud, loud.length - 2, 2, 140);
        eq("full window publishes", m.raw(140) > .8f, true);
        byte[] quiet = pcm(640, 0);
        m.pcm(quiet, 0, quiet.length, 180);
        eq("silent window", m.raw(180), 0f);
        // Odd byte counts don't read past the end.
        m.pcm(new byte[3], 0, 3, 200);
        passed++;
    }

    /** Attack faster than release; values stay in 0..1. */
    private static void smoothing() {
        LevelMeter m = new LevelMeter(16000, 40);
        m.publish(1f, 0);
        float a = 0;
        for (int t = 0; t <= 70; t += 10) a = m.smoothed(t);
        near("attack: 86 ms at 70 ms tau", a, (float) (1 - Math.exp(-86 / 70.0)), .02f);
        for (int t = 80; t <= 400; t += 10) { m.publish(1f, t); a = m.smoothed(t); }
        eq("settles at 1", a > .98f, true);
        LevelMeter r = new LevelMeter(16000, 40);
        r.publish(1f, 0);
        for (int t = 0; t <= 400; t += 10) { r.publish(1f, t); r.smoothed(t); }
        float d = 0;
        for (int t = 410; t <= 480; t += 10) { r.publish(0f, t); d = r.smoothed(t); }
        eq("release slower than attack", d > 1 - .63f, true);
        eq("never above 1", m.smoothed(500) <= 1f, true);
        m.publish(5f, 600);
        eq("publish clamps", m.raw(600), 1f);
        // A long gap between frames doesn't jump the smoothing (dt clamped to 50 ms).
        LevelMeter g = new LevelMeter(16000, 40);
        g.smoothed(0);
        g.publish(1f, 10_000);
        eq("gap clamped", g.smoothed(10_000) < .6f, true);
    }

    /** Stale levels are silence; clear() and setActive(false) drop to silence at once. */
    private static void staleAndClear() {
        LevelMeter m = new LevelMeter(16000, 40);
        m.publish(.8f, 1000);
        eq("fresh", m.raw(1000 + LevelMeter.STALE_MS), .8f);
        eq("stale", m.raw(1001 + LevelMeter.STALE_MS), 0f);
        LevelMeter s = new LevelMeter(16000, 40);
        for (int t = 0; t <= 300; t += 10) { s.publish(1f, t); s.smoothed(t); }
        float last = 1;
        for (int t = 310; t <= 3000; t += 10) last = s.smoothed(t);
        eq("stale decays to silence", last, 0f);

        LevelMeter c = new LevelMeter(16000, 40);
        for (int t = 0; t <= 300; t += 10) { c.publish(1f, t); c.smoothed(t); }
        c.clear();
        eq("clear: raw silent", c.raw(310), 0f);
        eq("clear: smoothed silent at once", c.smoothed(310), 0f);

        LevelMeter a = new LevelMeter(16000, 40);
        eq("inactive by default", a.active(), false);
        a.setActive(true);
        eq("active", a.active(), true);
        for (int t = 0; t <= 300; t += 10) { a.publish(1f, t); a.smoothed(t); }
        a.setActive(false);
        eq("inactive", a.active(), false);
        eq("deactivate clears", a.smoothed(310), 0f);
    }

    /**
     * Turns don't leak into each other: a loud partial window from one turn is
     * dropped at the next activation, and a level computed before a clear or a
     * deactivation is never published after it.
     */
    private static void generations() {
        LevelMeter m = new LevelMeter(16000, 40);
        m.setActive(true);
        byte[] loud = pcm(600, 12000);
        m.pcm(loud, 0, loud.length, 100);  // 600 of 640 samples: a partial window
        eq("partial window unpublished", m.raw(100), 0f);
        m.setActive(false);
        m.setActive(true);                 // the next turn
        byte[] quiet = pcm(40, 0);
        m.pcm(quiet, 0, quiet.length, 200);
        eq("old partial window not completed by the next turn", m.raw(200), 0f);
        byte[] rest = pcm(600, 0);
        m.pcm(rest, 0, rest.length, 240);
        eq("next turn's first window is its own", m.raw(240), 0f);

        // The same with a clear (speak_stop) between the windows.
        LevelMeter c = new LevelMeter(24000, 20);
        c.setActive(true);
        byte[] l2 = pcm(400, 12000);
        c.pcm(l2, 0, l2.length, 0);
        c.clear();
        byte[] q2 = pcm(480, 0);
        c.pcm(q2, 0, q2.length, 20);
        eq("clear drops the partial window", c.raw(20), 0f);

        // A producer that captured its generation before a clear can't publish after it.
        LevelMeter p = new LevelMeter(16000, 40);
        p.setActive(true);
        int g = p.generation();
        eq("current generation publishes", p.publishIf(g, true, .7f, 10), true);
        eq("published", p.raw(10), .7f);
        p.clear();
        eq("stale generation rejected", p.publishIf(g, true, .9f, 20), false);
        eq("nothing after the clear", p.raw(20), 0f);
        int g2 = p.generation();
        p.setActive(false);
        eq("deactivation rejects", p.publishIf(g2, true, .9f, 30), false);
        eq("inactive: pcm publishes nothing", pcmLevel(p, 40), 0f);
        // The playback meter publishes against its segment's generation, active or not.
        LevelMeter q = new LevelMeter(24000, 20);
        int gq = q.generation();
        eq("needActive=false publishes", q.publishIf(gq, false, .5f, 0), true);
        eq("needActive=true needs active", q.publishIf(gq, true, .5f, 0), false);
    }

    /** One full loud window through pcm(); the raw level after it. */
    private static float pcmLevel(LevelMeter m, long now) {
        byte[] w = pcm(640, 12000);
        m.pcm(w, 0, w.length, now);
        return m.raw(now);
    }

    /** The level at the playback head, not at the write position; drained -> silence. */
    private static void playbackLevels() {
        PlaybackLevels p = new PlaybackLevels();
        eq("empty", p.at(0), 0f);
        int b = PlaybackLevels.BLOCK;
        p.append(pcm(b, 0), 0, b * 2);       // block 0: silence
        p.append(pcm(b, 10000), 0, b * 2);   // block 1: loud
        p.append(pcm(b, 300), 0, b * 2);     // block 2: quiet
        eq("written", p.written(), 3L * b);
        eq("head in silent block", p.at(10), 0f);
        eq("head in loud block", p.at(b + 5) > .9f, true);
        float q = p.at(2 * b + 5);
        eq("head in quiet block", q > 0 && q < .5f, true);
        eq("drained -> silence", p.at(3L * b), 0f);
        eq("negative head", p.at(-1), 0f);
        // A partial tail uses the newest whole block.
        p.append(pcm(10, 10000), 0, 20);
        eq("partial tail", p.at(3L * b + 2), q);
        p.reset();
        eq("reset", p.written(), 0L);
        eq("reset level", p.at(0), 0f);
        // Longer than the ring: the oldest blocks are gone, the newest still found.
        for (int i = 0; i < 300; i++) p.append(pcm(b, i % 2 == 0 ? 0 : 10000), 0, b * 2);
        eq("ring newest loud", p.at(299L * b + 1) > .9f, true);
        eq("ring newest-1 silent", p.at(298L * b + 1), 0f);
    }

    /** n samples of a square wave of amplitude a (16-bit LE). */
    private static byte[] pcm(int n, int a) {
        byte[] b = new byte[n * 2];
        for (int i = 0; i < n; i++) {
            int v = i % 2 == 0 ? a : -a;
            b[2 * i] = (byte) v;
            b[2 * i + 1] = (byte) (v >> 8);
        }
        return b;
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
