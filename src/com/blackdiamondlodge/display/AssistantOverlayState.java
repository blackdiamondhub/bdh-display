package com.blackdiamondlodge.display;

/**
 * What the full-screen assistant overlay shows (1.23, issue #18). Pure Java so
 * it runs in the JVM tests; every input carries the time (elapsedRealtime ms).
 *
 * <p>The voice app's wire {@code state} values are exactly idle, listening,
 * thinking and speaking. Wake comes separately (the listen socket's
 * {@code wake}); end, offline and error are local. Rules:
 * <ul>
 * <li>Wake shows one swell ({@value #WAKE_MS} ms), then listening. With no wire
 * state within {@value #WAKE_TIMEOUT_MS} ms of the wake (the voice app's
 * assistant is off), it ends quietly.</li>
 * <li>While the reply is still audible, listening, thinking and idle wait: the
 * speaking wave stays until playback drains (speak_stop and teardown clear it
 * at once).</li>
 * <li>End holds the last caption {@value #END_HOLD_MS} ms, then fades
 * {@value #FADE_MS} ms. Offline and error hold {@value #NOTICE_MS} ms, then fade.
 * Reduced motion: no fade, the overlay just goes.</li>
 * <li>Yielded (an alert or a voice-opened screen is up): hidden, state kept.</li>
 * </ul>
 */
final class AssistantOverlayState {
    enum Mode { IDLE, WAKE, LISTENING, THINKING, SPEAKING, END, OFFLINE, ERROR }

    static final long WAKE_MS = 850, WAKE_TIMEOUT_MS = 6000, END_HOLD_MS = 900, FADE_MS = 350, NOTICE_MS = 3600;
    static final String YOU = "You", JUNIPER = "Juniper";
    static final String OFFLINE_DEFAULT = "Voice is offline right now.", ERROR_HINT = "Try asking again.";

    private Mode mode = Mode.IDLE;
    private long since, wakeAt;
    private String wire = "idle";
    /** A non-idle wire state arrived since the wake. */
    private boolean wireSeen;
    private boolean audible, yielded, reduced;
    private String role, text;

    Mode mode() { return mode; }

    /** ms in the current mode. */
    long elapsed(long now) { return Math.max(0, now - since); }

    String wire() { return wire; }

    boolean audible() { return audible; }

    boolean yielded() { return yielded; }

    boolean reduced() { return reduced; }

    void setReduced(boolean on) { reduced = on; }

    /** Caption role ("You", "Juniper") or null for none. */
    String role() { return role; }

    /** Caption text, or null: the card is hidden. */
    String text() { return text; }

    /** The mic meter is needed (wake swell and listening only). */
    boolean micActive() {
        return mode == Mode.WAKE || mode == Mode.LISTENING;
    }

    String status() {
        switch (mode) {
            case WAKE: return "Getting ready\u2026";
            case LISTENING: return "Listening\u2026";
            case THINKING: return "Thinking\u2026";
            case SPEAKING: return "Speaking";
            case END: return "Conversation ended";
            case OFFLINE: return "Juniper is unavailable";
            case ERROR: return "Juniper couldn\u2019t answer";
            default: return "";
        }
    }

    /** "Hey Juniper" was heard. Ignored while a conversation is already showing. */
    void wake(long now) {
        if (active()) return;
        enter(Mode.WAKE, now);
        wakeAt = now;
        wireSeen = false;
        wire = "idle";
        role = text = null;
    }

    /**
     * A wire {@code state} message, with whether the reply is audible right now
     * (a fresh playback snapshot, not the last frame's: the drain rule must see
     * audio queued since). Unknown values are ignored.
     */
    void wire(String state, boolean audibleNow, long now) {
        if (!("idle".equals(state) || "listening".equals(state) || "thinking".equals(state) || "speaking".equals(state))) return;
        audible = audibleNow;
        wire = state;
        if (!"idle".equals(state)) {
            if (!active() && mode != Mode.WAKE) wakeAt = now;
            wireSeen = true;
        }
        // The swell finishes before listening; anything else cuts it short.
        if (mode == Mode.WAKE && "listening".equals(state)) return;
        apply(now);
    }

    /** Playback audible or not (polled each frame; also on flush and teardown). */
    void playback(boolean on, long now) {
        boolean was = audible;
        audible = on;
        if (was && !on && mode == Mode.SPEAKING) apply(now);
    }

    void transcript(boolean user, String t, long now) {
        if (mode == Mode.IDLE || mode == Mode.OFFLINE || mode == Mode.ERROR || t == null) return;
        if (t.isEmpty()) { role = text = null; return; }
        role = user ? YOU : JUNIPER;
        text = t;
    }

    /** {@code conversation_end}: not_configured and busy are offline; other ends with a message are errors. */
    void conversationEnd(String reason, String message, long now) {
        wire = "idle";
        audible = false;
        boolean hasMessage = message != null && !message.trim().isEmpty();
        if ("not_configured".equals(reason) || "busy".equals(reason)) {
            enter(Mode.OFFLINE, now);
            role = null;
            text = hasMessage ? message : OFFLINE_DEFAULT;
        } else if (hasMessage) {
            enter(Mode.ERROR, now);
            role = null;
            text = ERROR_HINT;
        } else if (mode != Mode.IDLE && mode != Mode.END && mode != Mode.OFFLINE && mode != Mode.ERROR) {
            enter(Mode.END, now);
        }
    }

    /** The listen socket dropped: a conversation on screen becomes offline. */
    void lost(long now) {
        wire = "idle";
        audible = false;
        if (!active() && mode != Mode.WAKE) return;
        enter(Mode.OFFLINE, now);
        role = null;
        text = OFFLINE_DEFAULT;
    }

    /** Pause or talk-back took the mic: gone now, no fade. */
    void stop(long now) {
        wire = "idle";
        audible = false;
        enter(Mode.IDLE, now);
        role = text = null;
    }

    void setYielded(boolean on) { yielded = on; }

    /** Time-driven changes; call each frame or at {@link #nextChangeMs}. */
    void tick(long now) {
        long t = now - since;
        switch (mode) {
            case WAKE:
                if (t >= WAKE_MS) {
                    if ("idle".equals(wire)) enter(Mode.LISTENING, now);
                    else apply(now);
                }
                break;
            case LISTENING:
                if (!wireSeen && now - wakeAt >= WAKE_TIMEOUT_MS) {
                    enter(Mode.END, now);
                    role = text = null;
                }
                break;
            case END:
                if (t >= END_HOLD_MS + (reduced ? 0 : FADE_MS)) stopQuietly(now);
                break;
            case OFFLINE: case ERROR:
                if (t >= NOTICE_MS + (reduced ? 0 : FADE_MS)) stopQuietly(now);
                break;
            default:
        }
    }

    /** ms until {@link #tick} could change something, or -1 if only an input can. */
    long nextChangeMs(long now) {
        long t = now - since;
        switch (mode) {
            case WAKE: return Math.max(0, WAKE_MS - t);
            case LISTENING: return wireSeen ? -1 : Math.max(0, wakeAt + WAKE_TIMEOUT_MS - now);
            case END: return Math.max(0, END_HOLD_MS + (reduced ? 0 : FADE_MS) - t);
            case OFFLINE: case ERROR:
                // The notice is still: one timer to the fade's start, then the loop runs the fade.
                if (!reduced && t < NOTICE_MS) return NOTICE_MS - t;
                return Math.max(0, NOTICE_MS + (reduced ? 0 : FADE_MS) - t);
            default: return -1;
        }
    }

    /** 1 while shown, falling to 0 over the fade. */
    float opacity(long now) {
        long hold;
        switch (mode) {
            case IDLE: return 0;
            case END: hold = END_HOLD_MS; break;
            case OFFLINE: case ERROR: hold = NOTICE_MS; break;
            default: return 1;
        }
        long t = now - since - hold;
        if (t < 0) return 1;
        if (reduced) return 0;
        return Math.max(0f, 1f - (float) t / FADE_MS);
    }

    boolean visible(long now) {
        return mode != Mode.IDLE && !yielded && opacity(now) > 0;
    }

    /** Needs a frame every vsync (the wave moves or the overlay fades). */
    boolean moving(long now) {
        if (!visible(now) || reduced) return false;
        switch (mode) {
            case WAKE: case LISTENING: case THINKING: case SPEAKING: case END: return true;
            case OFFLINE: case ERROR: return now - since >= NOTICE_MS;
            default: return false;
        }
    }

    /** A conversation is on screen (listening, thinking or speaking). */
    private boolean active() {
        return mode == Mode.LISTENING || mode == Mode.THINKING || mode == Mode.SPEAKING;
    }

    private void apply(long now) {
        Mode target;
        switch (wire) {
            case "listening": target = Mode.LISTENING; break;
            case "thinking": target = Mode.THINKING; break;
            case "speaking": target = Mode.SPEAKING; break;
            default:
                if (mode == Mode.IDLE || mode == Mode.END || mode == Mode.OFFLINE || mode == Mode.ERROR) return;
                target = Mode.END;
        }
        // Don't flip away from the reply while it is still audibly draining.
        if (mode == Mode.SPEAKING && audible && target != Mode.SPEAKING) return;
        if (target != mode) enter(target, now);
    }

    private void stopQuietly(long now) {
        enter(Mode.IDLE, now);
        role = text = null;
    }

    private void enter(Mode m, long now) {
        mode = m;
        since = now;
    }
}
