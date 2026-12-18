package com.blackdiamondlodge.display;

/**
 * A smoothed 0..1 audio level for the assistant's wave (1.23). Pure Java so it
 * runs in the JVM tests; no allocation after construction.
 *
 * <p>One producer thread (the mic pump or the playback worker) either feeds
 * 16-bit PCM with {@link #pcm}, which publishes one level per {@code windowMs}
 * of audio (25 Hz for 40 ms), or publishes ready levels with {@link #publish}.
 * The UI thread reads {@link #smoothed} once a frame: attack {@value #ATTACK_MS}
 * ms, release {@value #RELEASE_MS} ms, and a level older than {@value #STALE_MS}
 * ms counts as silence. {@link #clear} (any thread) drops to silence at once.
 *
 * <p>Each clear (and each activation) starts a new generation. The producer's
 * partial window belongs to the generation it began in and is dropped at the
 * next one, and a level is only published if its generation is still current
 * (and, for {@link #pcm}, the meter is still active): nothing from before a
 * clear can reach the wave after it.
 */
final class LevelMeter {
    static final float ATTACK_MS = 70, RELEASE_MS = 190;
    static final long STALE_MS = 200;
    /** dBFS mapped to 0 and 1: room noise sits below the floor, close speech near the top. */
    static final double FLOOR_DBFS = -50, TOP_DBFS = -15;

    private final int windowSamples;
    private volatile boolean active;
    // Producer-only.
    private double sum;
    private int samples, producerGen = -1;
    // Published (producer -> UI).
    private float level;
    private long at = Long.MIN_VALUE / 2;
    private int clears;
    // UI-only.
    private float shown;
    private long shownAt = -1;
    private int seenClears;

    LevelMeter(int sampleRate, int windowMs) {
        windowSamples = Math.max(1, sampleRate * windowMs / 1000);
    }

    /** Only an active meter costs anything: the producer checks this before {@link #pcm}. Either way starts a new generation. */
    synchronized void setActive(boolean on) {
        active = on;
        clear();
    }

    boolean active() {
        return active;
    }

    /**
     * Producer: 16-bit little-endian mono PCM; publishes each full window while
     * active. A window left over from an earlier generation (a previous turn) is
     * dropped, not finished with this turn's audio.
     */
    void pcm(byte[] b, int off, int n, long nowMs) {
        int g = generation();
        if (g != producerGen) {
            producerGen = g;
            sum = 0;
            samples = 0;
        }
        for (int i = off; i + 1 < off + n; i += 2) {
            int v = (short) ((b[i] & 0xff) | (b[i + 1] << 8));
            sum += (double) v * v;
            if (++samples >= windowSamples) {
                publishIf(producerGen, true, norm(sum, samples), nowMs);
                sum = 0;
                samples = 0;
            }
        }
    }

    /** The current generation: a producer captures it and publishes with {@link #publishIf}. */
    synchronized int generation() {
        return clears;
    }

    /** A ready 0..1 level, unconditionally (the test injector). */
    synchronized void publish(float v, long nowMs) {
        level = Math.max(0f, Math.min(1f, v));
        at = nowMs;
    }

    /**
     * Producer: publishes only if no clear or (de)activation came since {@code gen}
     * (and the meter is active, if {@code needActive}); false if dropped.
     */
    synchronized boolean publishIf(int gen, boolean needActive, float v, long nowMs) {
        if (gen != clears || (needActive && !active)) return false;
        publish(v, nowMs);
        return true;
    }

    /** Any thread: silence now (speak_stop, teardown). */
    synchronized void clear() {
        level = 0;
        at = Long.MIN_VALUE / 2;
        clears++;
    }

    /** The last published level, or 0 if stale or cleared. */
    synchronized float raw(long nowMs) {
        return nowMs - at > STALE_MS ? 0f : level;
    }

    /** UI thread, once a frame: the smoothed level. */
    float smoothed(long nowMs) {
        float target;
        int c;
        synchronized (this) {
            target = nowMs - at > STALE_MS ? 0f : level;
            c = clears;
        }
        if (c != seenClears) {
            seenClears = c;
            shown = 0;
        }
        float dt = shownAt < 0 ? 16f : Math.min(50f, Math.max(0f, nowMs - shownAt));
        shownAt = nowMs;
        float tau = target > shown ? ATTACK_MS : RELEASE_MS;
        shown += (target - shown) * (float) (1 - Math.exp(-dt / tau));
        if (shown < 1e-4f) shown = 0;
        return shown;
    }

    /** RMS of {@code samples} 16-bit samples (sum of squares) as 0..1. */
    static float norm(double sumSquares, int samples) {
        if (samples <= 0 || sumSquares <= 0) return 0;
        return normDb(20 * Math.log10(Math.sqrt(sumSquares / samples) / 32768.0));
    }

    static float normDb(double dbfs) {
        double v = (dbfs - FLOOR_DBFS) / (TOP_DBFS - FLOOR_DBFS);
        return (float) Math.max(0, Math.min(1, v));
    }
}
