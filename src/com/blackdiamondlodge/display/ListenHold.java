package com.blackdiamondlodge.display;

/**
 * A page's request to keep the wake-word mic quiet, e.g. while a camera plays
 * the doorbell's sound out of the speaker, which the mic would otherwise hear
 * and mistake for a wake word. While held, the listen socket gets silence
 * instead of the mic. A hold lasts at most {@link #MAX_S} seconds unless the
 * page renews it, so a page that goes away without releasing it can't keep
 * the display deaf. Pure Java; times are elapsed-realtime milliseconds.
 */
final class ListenHold {
    static final int MAX_S = 60;

    private String reason;
    private long until;

    /** Holds for {@code seconds} (clamped to 0..MAX_S) from {@code now}; 0 releases. Returns true if held. */
    synchronized boolean set(String why, int seconds, long now) {
        int s = Math.max(0, Math.min(MAX_S, seconds));
        if (s == 0) {
            until = 0;
            reason = null;
            return false;
        }
        until = now + s * 1000L;
        reason = clean(why);
        return true;
    }

    synchronized boolean active(long now) {
        return now < until;
    }

    /** The reason while held, else null. */
    synchronized String reason(long now) {
        return active(now) ? reason : null;
    }

    /** Milliseconds left, or 0. */
    synchronized long remainingMs(long now) {
        return Math.max(0, until - now);
    }

    static String clean(String why) {
        if (why == null) return "page";
        String s = why.replaceAll("[^A-Za-z0-9 _.:-]", "").trim();
        if (s.length() > 40) s = s.substring(0, 40);
        return s.isEmpty() ? "page" : s;
    }
}
