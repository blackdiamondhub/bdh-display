package com.blackdiamondlodge.display;

/**
 * When the assistant overlay steps aside for the page (1.23, issue #18). Pure
 * Java so it runs in the JVM tests. UI thread.
 *
 * <p>Two takeovers hide the overlay (its state is kept and it comes back as it
 * is when they close):
 * <ul>
 * <li>An alert (hub alerts.js {@code bdh:alert-show} / {@code bdh:alert-close},
 * which a voice "show" also uses). It belongs to its document: a new page load
 * resets it.</li>
 * <li>A voice-opened screen: the hub's voice "open" navigates through
 * {@code /hub/api/assist/<ticket>/}, which redirects to the app page. That
 * ticket URL is the explicit signal. The yield lasts while that page is up
 * (reloads included) and ends when the page goes elsewhere or the conversation
 * is over.</li>
 * </ul>
 * Any other page load (a reload, the screensaver's return home, a hub update's
 * self-reload) does not hide the overlay.
 */
final class OverlayYield {
    static final String ASSIST_PREFIX = "/hub/api/assist/";

    private boolean alert, action, awaitingLand;
    private String actionPath;

    /** The overlay should be hidden. */
    boolean yielded() {
        return alert || action;
    }

    boolean alert() { return alert; }

    boolean action() { return action; }

    /** The page's alert opened or closed. */
    void alert(boolean on) {
        alert = on;
    }

    /**
     * A main-frame load started (or redirected). The outgoing document's alert
     * is gone. {@code conversation}: the overlay is showing a conversation.
     */
    void pageStarted(String url, boolean conversation) {
        alert = false;
        if (isAssistOpen(url)) {
            assistRequested(conversation);
            return;
        }
        if (action && !awaitingLand && !samePath(path(url), actionPath)) {
            action = false;
            actionPath = null;
        }
    }

    /**
     * The main frame requested a ticket URL (a voice "open"). WebView reports a
     * server redirect to {@link #pageStarted} with the final URL only, so the
     * kiosk passes the request itself here, before the landing page starts.
     */
    void assistRequested(boolean conversation) {
        if (!conversation) return;
        action = true;
        awaitingLand = true;
        actionPath = null;
    }

    /** A main-frame load finished: the first page after the ticket is the action screen. */
    void pageFinished(String url) {
        if (action && awaitingLand && !isAssistOpen(url)) {
            awaitingLand = false;
            actionPath = path(url);
        }
    }

    /** The overlay went idle: a voice-opened screen no longer hides the next conversation. */
    void conversationOver() {
        action = false;
        awaitingLand = false;
        actionPath = null;
    }

    static boolean isAssistOpen(String url) {
        String p = path(url);
        return p != null && p.startsWith(ASSIST_PREFIX);
    }

    /** The path of an absolute or relative URL (no query or fragment), or null. */
    static String path(String url) {
        if (url == null) return null;
        String u = url;
        int cut = u.indexOf('#');
        if (cut >= 0) u = u.substring(0, cut);
        cut = u.indexOf('?');
        if (cut >= 0) u = u.substring(0, cut);
        int scheme = u.indexOf("://");
        if (scheme >= 0) {
            int slash = u.indexOf('/', scheme + 3);
            u = slash < 0 ? "/" : u.substring(slash);
        }
        return u.isEmpty() ? "/" : u;
    }

    private static boolean samePath(String a, String b) {
        if (a == null || b == null) return false;
        return trim(a).equals(trim(b));
    }

    private static String trim(String p) {
        return p.length() > 1 && p.endsWith("/") ? p.substring(0, p.length() - 1) : p;
    }
}
