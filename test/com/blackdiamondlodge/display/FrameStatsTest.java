package com.blackdiamondlodge.display;

/** Plain-JVM tests (no JUnit); run by build.sh. Exits non-zero on the first failure. */
public final class FrameStatsTest {
    private static int passed;

    public static void main(String[] args) {
        FrameStats s = new FrameStats(3);
        eq("empty fps", s.fps(1), 0.0);
        eq("empty p95", s.percentileMs(1, FrameStats.INTERVAL, 95), 0.0);

        // 100 frames: 95 at 16.7 ms, 3 at 33.4 ms (hitches), 2 at 120 ms (beyond the histogram).
        for (int i = 0; i < 95; i++) s.record(1, FrameStats.INTERVAL, 16_700_000L);
        for (int i = 0; i < 3; i++) s.record(1, FrameStats.INTERVAL, 33_400_000L);
        for (int i = 0; i < 2; i++) s.record(1, FrameStats.INTERVAL, 120_000_000L);
        eq("count", s.count(1, FrameStats.INTERVAL), 100L);
        eq("janks over 25 ms", s.janks(1), 5L);
        eq("hitches 30-70 ms", s.hitches(1), 3L);
        near("seconds", s.seconds(1), (95 * 16.7 + 3 * 33.4 + 2 * 120) / 1000, 1e-6);
        near("fps", s.fps(1), 100 / ((95 * 16.7 + 3 * 33.4 + 2 * 120) / 1000), 1e-6);
        near("p50 = upper bin edge", s.percentileMs(1, FrameStats.INTERVAL, 50), 16.8, 1e-9);
        near("p95", s.percentileMs(1, FrameStats.INTERVAL, 95), 16.8, 1e-9);
        near("p97", s.percentileMs(1, FrameStats.INTERVAL, 97), 33.5, 1e-9);
        near("p99 past the histogram = max", s.percentileMs(1, FrameStats.INTERVAL, 99), 120.0, 1e-9);
        near("max", s.maxMs(1, FrameStats.INTERVAL), 120.0, 1e-9);

        // Kinds and modes are separate; out-of-range input is ignored.
        s.record(1, FrameStats.WORK, 800_000L);
        s.record(1, FrameStats.WORK, 1_200_000L);
        near("work mean", s.meanMs(1, FrameStats.WORK), 1.0, 1e-9);
        eq("work isn't an interval", s.count(1, FrameStats.INTERVAL), 100L);
        eq("other mode empty", s.count(2, FrameStats.INTERVAL), 0L);
        s.record(7, FrameStats.INTERVAL, 1);
        s.record(-1, FrameStats.INTERVAL, 1);
        s.record(0, FrameStats.INTERVAL, -5);
        eq("bad input ignored", s.count(0, FrameStats.INTERVAL), 0L);

        s.reset();
        eq("reset count", s.count(1, FrameStats.INTERVAL), 0L);
        eq("reset janks", s.janks(1), 0L);
        eq("reset max", s.maxMs(1, FrameStats.INTERVAL), 0.0);

        System.out.println("FrameStatsTest: " + passed + " passed");
    }

    private static void near(String what, double got, double want, double tol) {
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
