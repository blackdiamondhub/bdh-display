package com.blackdiamondlodge.display;

import java.util.ArrayList;
import java.util.List;

/**
 * Plain-JVM tests (no JUnit); run by build.sh. Exits non-zero on the first failure.
 * The reply playback loop with a fake sink: barge-in (speak_stop) during an
 * in-flight write, then another reply on the same socket.
 */
public final class PlaybackEngineTest {
    private static int passed;

    public static void main(String[] args) throws Exception {
        bargeInDuringWrite(true);
        bargeInDuringWrite(false);
        flushWithNothingAfter();
        drainThenClear();
        System.out.println("PlaybackEngineTest: " + passed + " passed");
    }

    /** A clock that only moves when the engine sleeps (the drain wait). */
    static final class FakeClock implements PlaybackEngine.Clock {
        long t = 1000;
        FakeSink sink;
        @Override public long now() { return t; }
        @Override public void sleep(long ms) {
            t += ms;
            if (sink != null) sink.advance(ms);
        }
    }

    /**
     * Plays back {@code LAG} frames behind what it was given. Either the
     * platform resets the head on flush, or the head keeps counting.
     */
    static final class FakeSink implements PlaybackEngine.Sink {
        static final long LAG = 2 * PlaybackEngine.CHUNK / 2;
        final boolean resetHeadOnFlush;
        long given, base, head;
        int writes, pauses, starts, stops;
        Runnable onWrite;
        int hookAt = -1;
        final List<String> events = new ArrayList<>();

        FakeSink(boolean resetHeadOnFlush) {
            this.resetHeadOnFlush = resetHeadOnFlush;
        }

        @Override public void start() { starts++; }

        @Override public int write(byte[] b, int off, int n) {
            writes++;
            if (writes == hookAt && onWrite != null) onWrite.run();  // speak_stop lands mid-write
            given += n / 2;
            head = Math.max(head, base + Math.max(0, given - LAG));
            return n;
        }

        @Override public long head() { return head; }

        @Override public void pauseFlush() {
            pauses++;
            if (resetHeadOnFlush) { head = 0; base = 0; } else base = head;
            given = 0;
        }

        @Override public void stop() { stops++; }

        /** Plays out what it holds, 24 frames a ms. */
        void advance(long ms) {
            head = Math.min(base + given, head + ms * 24);
        }
    }

    /**
     * speak_stop arrives while the worker is inside a write of the first reply;
     * then the second, quieter reply arrives on the same socket. Nothing of the
     * first reply is published after the clear, the second reply starts a fresh
     * cursor and meters non-zero, and playback is live during it.
     */
    private static void bargeInDuringWrite(boolean resetHead) throws Exception {
        String tag = resetHead ? " (head resets)" : " (head keeps counting)";
        PcmQueue q = new PcmQueue(24000 * 2 * 30);
        FakeClock clock = new FakeClock();
        PlaybackEngine e = new PlaybackEngine(q, clock);
        e.meter.setActive(true);
        FakeSink s = new FakeSink(resetHead);
        clock.sink = s;
        byte[] loud = pcm(PlaybackEngine.CHUNK / 2, 14000);
        for (int i = 0; i < 10; i++) q.write(loud, 0, loud.length);

        final float[] afterFlush = {-1};
        final float[] maxSecond = {0};
        final boolean[] liveSecond = {true};
        final int secondChunks = 8;
        byte[] quiet = pcm(PlaybackEngine.CHUNK / 2, 1500);
        s.hookAt = 4;
        s.onWrite = () -> {
            e.flush();
            eq("flush silences at once" + tag, e.meter.raw(clock.t), 0f);
            eq("not audible after flush" + tag, e.audible(), false);
            for (int i = 0; i < secondChunks; i++) q.write(quiet, 0, quiet.length);
            q.end();
            // From here every write is the second reply: watch what the meter shows.
            s.onWrite = null;
        };
        // Observe the meter before each later write (what the previous publish left).
        PlaybackEngine.Sink watching = new PlaybackEngine.Sink() {
            @Override public void start() { s.start(); }
            @Override public int write(byte[] b, int off, int n) {
                if (s.writes >= 4) {
                    float r = e.meter.raw(clock.t);
                    if (afterFlush[0] < 0) afterFlush[0] = r;
                    if (s.writes > 4) {
                        maxSecond[0] = Math.max(maxSecond[0], r);
                        liveSecond[0] &= e.playing() && e.audible();
                    }
                }
                return s.write(b, off, n);
            }
            @Override public long head() { return s.head(); }
            @Override public void pauseFlush() { s.pauseFlush(); }
            @Override public void stop() { s.stop(); }
        };
        boolean more = e.segment(watching);
        eq("segment returns" + tag, more, true);
        eq("old chunk not published after the clear" + tag, afterFlush[0], 0f);
        eq("second reply counted alone" + tag, e.segmentFrames(), (long) secondChunks * PlaybackEngine.CHUNK / 2);
        eq("playing during the second reply" + tag, liveSecond[0], true);
        eq("second reply meters" + tag, maxSecond[0] > .3f, true);
        eq("second reply is the quiet one" + tag, maxSecond[0] < .85f, true);
        eq("fresh cursor: sink emptied at the boundary" + tag, s.pauses >= 2, true);
        eq("drained to silence" + tag, e.meter.raw(clock.t), 0f);
        eq("not playing after drain" + tag, e.playing(), false);
        eq("sink stopped" + tag, s.stops, 1);
    }

    /** speak_stop with no new reply: the segment ends, nothing published after the clear. */
    private static void flushWithNothingAfter() throws Exception {
        PcmQueue q = new PcmQueue(24000 * 2 * 5);
        FakeClock clock = new FakeClock();
        PlaybackEngine e = new PlaybackEngine(q, clock);
        e.meter.setActive(true);
        FakeSink s = new FakeSink(true);
        clock.sink = s;
        byte[] loud = pcm(PlaybackEngine.CHUNK / 2, 14000);
        for (int i = 0; i < 6; i++) q.write(loud, 0, loud.length);
        s.hookAt = 3;
        s.onWrite = e::flush;
        e.segment(s);
        eq("flush alone: silent", e.meter.raw(clock.t), 0f);
        eq("flush alone: no drain wait", clock.t, 1000L);
        eq("flush alone: not playing", e.playing(), false);
        eq("flush alone: 3 writes", s.writes, 3);
    }

    /** speak_end: the drain meters until the head catches up, then clears. */
    private static void drainThenClear() throws Exception {
        PcmQueue q = new PcmQueue(24000 * 2 * 5);
        FakeClock clock = new FakeClock();
        PlaybackEngine e = new PlaybackEngine(q, clock);
        e.meter.setActive(true);
        FakeSink s = new FakeSink(false);
        clock.sink = s;
        byte[] loud = pcm(PlaybackEngine.CHUNK / 2, 14000);
        for (int i = 0; i < 5; i++) q.write(loud, 0, loud.length);
        q.end();
        final float[] during = {0};
        s.hookAt = 5;
        s.onWrite = () -> during[0] = e.meter.raw(clock.t);
        e.segment(s);
        eq("level while playing", during[0] > .8f, true);
        eq("drain waited for the head", clock.t > 1000, true);
        eq("drain bounded", clock.t - 1000 <= PlaybackEngine.DRAIN_MAX_MS + 20, true);
        eq("cleared after drain", e.meter.raw(clock.t), 0f);
        eq("head caught up", s.head >= 5L * PlaybackEngine.CHUNK / 2, true);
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

    private static void eq(String what, Object got, Object want) {
        if (got == null ? want != null : !got.equals(want)) {
            System.err.println("FAIL " + what + ": got " + got + ", want " + want);
            System.exit(1);
        }
        passed++;
    }
}
