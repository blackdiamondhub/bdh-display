package com.blackdiamondlodge.display;

/**
 * The reply audio's level per 20 ms block, keyed by how many frames had been
 * written to the AudioTrack (1.23). The playback worker appends what
 * {@code AudioTrack.write} accepted and looks up the block at the playback
 * head, so the wave follows what is audible rather than what was queued (the
 * track buffers about 200 ms ahead). Pure Java, single thread (the worker),
 * no allocation after construction.
 */
final class PlaybackLevels {
    /** 20 ms at 24 kHz. */
    static final int BLOCK = 24000 / 50;
    /** 2.56 s of blocks: far more than the track buffers. */
    private static final int SIZE = 128;

    private final long[] ends = new long[SIZE];
    private final float[] levels = new float[SIZE];
    private int count, next;
    private long written;
    private double sum;
    private int samples;

    /** New segment or flush: forget everything. */
    void reset() {
        count = next = 0;
        written = 0;
        sum = 0;
        samples = 0;
    }

    /** Frames handed to the track since {@link #reset}. */
    long written() {
        return written;
    }

    /** 16-bit mono PCM the track accepted. A partial last block is kept until it fills. */
    void append(byte[] b, int off, int n) {
        for (int i = off; i + 1 < off + n; i += 2) {
            int v = (short) ((b[i] & 0xff) | (b[i + 1] << 8));
            sum += (double) v * v;
            written++;
            if (++samples >= BLOCK) push();
        }
    }

    private void push() {
        ends[next] = written;
        levels[next] = LevelMeter.norm(sum, samples);
        next = (next + 1) % SIZE;
        if (count < SIZE) count++;
        sum = 0;
        samples = 0;
    }

    /**
     * The level of the block playing at {@code played} frames since the reset:
     * 0 once everything written has played (or nothing has).
     */
    float at(long played) {
        if (played < 0 || played >= written || count == 0) return 0;
        // Newest first: the oldest block whose end is past the head.
        float found = 0;
        boolean any = false;
        for (int k = 0; k < count; k++) {
            int i = (next - 1 - k + SIZE) % SIZE;
            if (ends[i] > played) { found = levels[i]; any = true; }
            else break;
        }
        // Past the last whole block (the partial tail): use the newest block.
        if (!any) found = levels[(next - 1 + SIZE) % SIZE];
        return found;
    }
}
