package com.blackdiamondlodge.display;

/**
 * The one talk-back session the display may have (1.24). MainActivity keeps its talk state here
 * so the busy flag the page sees and the stop-on-navigation path are the same code the JVM test
 * drives (TalkSessionTest). Every method is quick and safe on the UI thread: stopping a session
 * never waits on its socket ({@link TalkSession#stop}).
 */
final class TalkSlot {
    private final Object lock = new Object();
    private TalkSession cur;

    /**
     * Makes {@code s} current and stops the one it replaces (returned, or null). Start {@code s} after:
     * it opens its mic only once the old session has released its own ({@link TalkSession#after}),
     * waiting on its own thread, never this one.
     */
    TalkSession replace(TalkSession s) {
        TalkSession old;
        synchronized (lock) {
            old = cur;
            cur = s;
        }
        if (old != null) {
            s.after(old);
            old.stop();
        }
        return old;
    }

    /** Stops and clears the current session (navigation, pause, the page's stop); returns it, or null. */
    TalkSession stop() {
        TalkSession s;
        synchronized (lock) {
            s = cur;
            cur = null;
        }
        if (s != null) s.stop();
        return s;
    }

    /** {@code s} ended by itself: clears it if it is still current. */
    boolean ended(TalkSession s) {
        synchronized (lock) {
            if (cur != s) return false;
            cur = null;
            return true;
        }
    }

    /** Talk-back in progress: the {@code talk} half of {@code BDHDisplay.audioBusy()}. */
    boolean busy() {
        synchronized (lock) { return cur != null; }
    }
}
