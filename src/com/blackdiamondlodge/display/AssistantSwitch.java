package com.blackdiamondlodge.display;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The hub's voice assistant switch as the display sees it (1.16). Off means
 * the display doesn't open its mic for the voice app at all: no listen
 * socket, no wake-word streaming. It only covers the assistant; doorbell
 * talk-back ({@link TalkSession}) opens the mic as before.
 *
 * The page tells the display at once ({@code BDHDisplay.assistantEnabled}),
 * the hub's kiosk API every discovery, and the voice app with
 * {@code {"type":"config","listen":false,"assistant_off":true}}. Pure Java
 * (no Android APIs) so it runs in the JVM tests.
 */
final class AssistantSwitch {
    private static final Pattern KIOSK =
            Pattern.compile("\"assistant\"\\s*:\\s*\\{[^{}]*\"enabled\"\\s*:\\s*(true|false)");

    private volatile boolean off;

    /** Records the switch; true if that changed it. */
    boolean set(boolean enabled) {
        boolean was = off;
        off = !enabled;
        return was != off;
    }

    boolean off() {
        return off;
    }

    /** Whether the wake-word listen socket may open the mic. */
    boolean allowsListen() {
        return !off;
    }

    /** Doorbell talk-back is not the assistant: always allowed. */
    boolean allowsTalk() {
        return true;
    }

    /**
     * The switch from {@code /display/api/kiosk/}, e.g.
     * {@code {"apps": {...}, "assistant": {"enabled": false}}}; null from hubs
     * without one.
     */
    static Boolean fromKiosk(String json) {
        if (json == null) return null;
        Matcher m = KIOSK.matcher(json);
        return m.find() ? Boolean.valueOf(m.group(1)) : null;
    }

    /** The voice app's message says the assistant is switched off. */
    static boolean offMessage(String json) {
        return "config".equals(ListenTarget.field(json, "type"))
                && Boolean.TRUE.equals(ListenTarget.bool(json, "assistant_off"));
    }

    /**
     * Whether a listen socket may open the mic, given the app's first text
     * message: only after its {@code hello}. A refusal ({@code config} with
     * {@code listen:false}, e.g. switched off) or anything else means the
     * mic is never opened, so not a single frame is captured for it.
     */
    static boolean opensMic(String firstMessage) {
        return "hello".equals(ListenTarget.field(firstMessage, "type"));
    }
}
