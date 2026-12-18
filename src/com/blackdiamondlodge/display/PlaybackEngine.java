package com.blackdiamondlodge.display;

/**
 * The reply playback loop and its level meter (1.23, issue #18), apart from
 * the AudioTrack so it runs in the JVM tests. One worker thread calls
 * {@link #segment}; the socket reader calls {@link #flush} (speak_stop); the
 * UI thread reads {@link #audible} and the {@link #meter}.
 *
 * <p>A flush is a segment boundary. It clears the meter, then the queue (a new
 * queue epoch), then pauses and empties the sink. Audio the worker had already
 * taken from the queue belongs to the old epoch: if the flush came after the
 * read it is not written, and if it came during the write its levels are not
 * kept and nothing is published for it. The next audio of the new epoch starts
 * a fresh cursor: the sink is emptied again (dropping any tail of the old write
 * that landed after the flush), the levels restart at zero and the playback
 * head is re-read. Every level is published against the meter generation the
 * segment started in, so none can land after a clear.
 */
final class PlaybackEngine {
    /** The output (an AudioTrack on the device, a fake in the tests). Worker thread except {@link #pauseFlush}. */
    interface Sink {
        /** Start or resume playing. */
        void start();
        /** Blocking write of 16-bit mono PCM; returns the bytes accepted (may be short after a pause). */
        int write(byte[] b, int off, int n);
        /** Frames played since the sink opened (or was last reset by the platform); unsigned. */
        long head();
        /** Stop now and drop what the sink holds (any thread). */
        void pauseFlush();
        /** Stop after what the sink still holds. */
        void stop();
    }

    interface Clock {
        long now();
        void sleep(long ms) throws InterruptedException;
    }

    static final int RATE = 24000;
    static final int CHUNK = RATE * 2 / 20;
    /** Longest wait for the sink to play out after the queue drains. */
    static final long DRAIN_MAX_MS = 1500;

    final PcmQueue queue;
    final LevelMeter meter = new LevelMeter(RATE, 20);
    private final PlaybackLevels levels = new PlaybackLevels();
    private final Clock clock;
    private final byte[] buf = new byte[CHUNK];
    private volatile Sink sink;
    private volatile boolean playing;
    // Worker only.
    private int epoch = -1, meterGen;
    private long head0;
    private boolean fresh;
    private long bytesPlayed;

    PlaybackEngine(PcmQueue queue, Clock clock) {
        this.queue = queue;
        this.clock = clock;
    }

    /** Reply audio is queued or playing: false at once after a flush. */
    boolean audible() {
        return playing || queue.size() >= 2;
    }

    boolean playing() {
        return playing;
    }

    synchronized long bytesPlayed() {
        return bytesPlayed;
    }

    /** Frames of the current segment handed to the sink (tests, stats). */
    long segmentFrames() {
        return levels.written();
    }

    /** speak_stop (socket reader): drop everything now. Returns the queued bytes dropped. */
    int flush() {
        int n;
        synchronized (this) {
            meter.clear();
            playing = false;
            n = queue.clear();
        }
        Sink s = sink;
        if (s != null) s.pauseFlush();
        return n;
    }

    /** Teardown: silence the meter. */
    void release() {
        playing = false;
        meter.clear();
    }

    /**
     * Plays queued audio into {@code s} until the queue has drained (speak_end
     * or a flush with nothing new) and the sink has played it out, or the queue
     * closes. Returns false once closed.
     */
    boolean segment(Sink s) throws InterruptedException {
        sink = s;
        epoch = -1;
        while (true) {
            int n = queue.read(buf, buf.length, 40);
            if (n < 0) return false;
            if (n == 0) {
                publish(s);
                if (queue.drained()) break;
                continue;
            }
            int e = queue.readEpoch();
            synchronized (this) {
                // Cleared after we read it: this audio was flushed.
                if (e != queue.epoch()) continue;
                if (e != epoch) {
                    epoch = e;
                    levels.reset();
                    meterGen = meter.generation();
                    fresh = true;
                }
                playing = true;
            }
            if (fresh) {
                fresh = false;
                // A clean sink for the new segment: drops any tail of a write that landed after a flush.
                s.pauseFlush();
                s.start();
                head0 = s.head();
            }
            int w = s.write(buf, 0, n);
            synchronized (this) {
                // Flushed during the write: what it took was dropped with the sink's buffer.
                if (e != queue.epoch()) continue;
                if (w > 0) {
                    bytesPlayed += w;
                    levels.append(buf, 0, w);
                }
            }
            publish(s);
        }
        // speak_end: let the sink play out what it holds, metering as it goes (not after a flush).
        int e = epoch;
        long until = clock.now() + DRAIN_MAX_MS;
        while (e >= 0 && e == queue.epoch() && !queue.closed() && clock.now() < until && played(s) < levels.written()) {
            publish(s);
            clock.sleep(20);
        }
        synchronized (this) {
            if (e == queue.epoch() || e < 0) {
                meter.clear();
                playing = false;
            }
        }
        s.stop();
        return !queue.closed();
    }

    /** Frames of this segment played: the head since the segment started (re-based if the sink reset it). */
    long played(Sink s) {
        long h = s.head();
        if (h < head0) head0 = 0;
        return h - head0;
    }

    /** The level at the playback head, to the meter, unless a clear came since the segment began. */
    private void publish(Sink s) {
        if (epoch < 0) return;
        meter.publishIf(meterGen, false, levels.at(played(s)), clock.now());
    }
}
