package com.blackdiamondlodge.display;

/**
 * Frame pacing of the assistant overlay per mode (1.23): vsync-to-vsync
 * intervals from the Choreographer loop, the window's FrameMetrics total
 * duration and the overlay's own UI-thread work. Fixed-bin histograms, so
 * recording never allocates. Pure Java so it runs in the JVM tests.
 * Thread-safe (Choreographer on the UI thread, FrameMetrics on its own).
 */
final class FrameStats {
    static final int INTERVAL = 0, TOTAL = 1, WORK = 2;
    /** Bin width in microseconds and count: 0.1 ms bins up to 100 ms; the last bin holds the rest. */
    static final int BIN_US = 100, BINS = 1000;
    /** A frame interval over this missed at least one vsync (60 Hz). */
    static final long JANK_NS = 25_000_000L;
    /** A visible hitch: 2 to 4 vsyncs (the web prototype's 33-67 ms). */
    static final long HITCH_LO_NS = 30_000_000L, HITCH_HI_NS = 70_000_000L;

    private final int modes;
    private final int[][][] bins;
    private final long[][] counts, sums, maxes;
    private final long[] janks, hitches;

    FrameStats(int modes) {
        this.modes = modes;
        bins = new int[modes][3][BINS];
        counts = new long[modes][3];
        sums = new long[modes][3];
        maxes = new long[modes][3];
        janks = new long[modes];
        hitches = new long[modes];
    }

    synchronized void record(int mode, int kind, long ns) {
        if (mode < 0 || mode >= modes || ns < 0) return;
        int b = (int) Math.min(BINS - 1, ns / 1000 / BIN_US);
        bins[mode][kind][b]++;
        counts[mode][kind]++;
        sums[mode][kind] += ns;
        if (ns > maxes[mode][kind]) maxes[mode][kind] = ns;
        if (kind == INTERVAL) {
            if (ns > JANK_NS) janks[mode]++;
            if (ns >= HITCH_LO_NS && ns <= HITCH_HI_NS) hitches[mode]++;
        }
    }

    synchronized void reset() {
        for (int m = 0; m < modes; m++) {
            for (int k = 0; k < 3; k++) {
                java.util.Arrays.fill(bins[m][k], 0);
                counts[m][k] = sums[m][k] = maxes[m][k] = 0;
            }
            janks[m] = hitches[m] = 0;
        }
    }

    synchronized long count(int mode, int kind) { return counts[mode][kind]; }

    synchronized long janks(int mode) { return janks[mode]; }

    synchronized long hitches(int mode) { return hitches[mode]; }

    /** Seconds covered by the recorded intervals. */
    synchronized double seconds(int mode) { return sums[mode][INTERVAL] / 1e9; }

    /** Frames per second over the recorded intervals (0 if none). */
    synchronized double fps(int mode) {
        long n = counts[mode][INTERVAL];
        return n == 0 ? 0 : n / (sums[mode][INTERVAL] / 1e9);
    }

    synchronized double meanMs(int mode, int kind) {
        long n = counts[mode][kind];
        return n == 0 ? 0 : sums[mode][kind] / 1e6 / n;
    }

    synchronized double maxMs(int mode, int kind) { return maxes[mode][kind] / 1e6; }

    /** The p-th percentile (0..100) in ms, as the upper edge of its bin; 0 if empty. */
    synchronized double percentileMs(int mode, int kind, double p) {
        long n = counts[mode][kind];
        if (n == 0) return 0;
        long rank = (long) Math.ceil(p / 100.0 * n);
        if (rank < 1) rank = 1;
        long seen = 0;
        int[] h = bins[mode][kind];
        for (int b = 0; b < BINS; b++) {
            seen += h[b];
            if (seen >= rank) return b == BINS - 1 ? maxMs(mode, kind) : (b + 1) * BIN_US / 1000.0;
        }
        return maxMs(mode, kind);
    }
}
