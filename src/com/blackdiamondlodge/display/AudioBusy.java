package com.blackdiamondlodge.display;

/**
 * Whether the screen's audio is in use by something an announcement must not talk over
 * (1.24, hub #597): doorbell or camera talk-back (native {@link TalkSession}) or a voice
 * assistant conversation. The wake-word listener and listen holds are not busy.
 *
 * <p>The page reads it with {@code BDHDisplay.audioBusy()} and is told of every change by a
 * {@code bdh-audio-busy} event on the main frame. Plain Java so test/ can run it.
 */
final class AudioBusy {
    private String sent = json(false, false);

    /** Sets the state. Returns the event detail to send if it differs from the last one sent, else null. */
    synchronized String set(boolean talk, boolean conversation) {
        String j = json(talk, conversation);
        if (j.equals(sent)) return null;
        sent = j;
        return j;
    }

    /** The page's view: {"talk": bool, "conversation": bool}. */
    static String json(boolean talk, boolean conversation) {
        return "{\"talk\":" + talk + ",\"conversation\":" + conversation + "}";
    }

    /** The JS that tells the main frame (evaluateJavascript runs in the top frame only). */
    static String eventJs(String detail) {
        return "window.dispatchEvent(new CustomEvent('bdh-audio-busy',{detail:" + detail + "}))";
    }
}
