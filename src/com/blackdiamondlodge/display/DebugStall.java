package com.blackdiamondlodge.display;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@code POST /debug/stall?ms=N} [token]: blocks the main thread for N ms so the stall watchdog and its
 * kill path can be tested on a real screen (the Connect relaunch test). Pure Java 8; the caller does
 * the blocking. Bounded: 1..{@link #MAX_MS} ms, nothing without a valid X-Debug-Token, and at most
 * <b>one stall per process lifetime</b>: after the first accepted call every later call gets 409 until the
 * process restarts, so back-to-back calls can't hold the UI frozen past one bound. (The kill path under
 * test restarts the process anyway.) One instance lives for the life of the process.
 */
final class DebugStall {
    static final long MAX_MS = 60_000;

    /** What {@link #check} decided: an HTTP status, a message, and the stall length when it is 200. */
    static final class Decision {
        final int status;
        final String message;
        final long ms;

        Decision(int status, String message, long ms) {
            this.status = status;
            this.message = message;
            this.ms = ms;
        }
    }

    /** Set by the first accepted stall and never cleared: one stall per process. */
    private final AtomicBoolean used = new AtomicBoolean();
    /** True while the accepted stall runs (for reporting). */
    private final AtomicBoolean busy = new AtomicBoolean();

    /**
     * Checks a request in order: method, token, length, then once per process. A 200 reserves the only
     * stall this process will ever run; the caller must call {@link #done} when the main thread is free.
     */
    Decision check(String method, boolean authorized, String msParam) {
        if (!"POST".equals(method)) return new Decision(400, "POST only", 0);
        if (!authorized) return new Decision(401, "missing/invalid X-Debug-Token", 0);
        long ms;
        try {
            ms = Long.parseLong(msParam == null ? "" : msParam.trim());
        } catch (NumberFormatException e) {
            return new Decision(400, "ms must be a whole number of milliseconds", 0);
        }
        if (ms < 1 || ms > MAX_MS) return new Decision(400, "ms must be 1.." + MAX_MS, 0);
        if (!used.compareAndSet(false, true)) {
            return new Decision(409, busy.get() ? "a stall is already running"
                    : "already stalled once in this process; restart the app to stall again", 0);
        }
        busy.set(true);
        return new Decision(200, "stalling the main thread", ms);
    }

    void done() {
        busy.set(false);
    }

    boolean busy() {
        return busy.get();
    }

    /** True once this process has accepted its one stall. */
    boolean used() {
        return used.get();
    }
}
