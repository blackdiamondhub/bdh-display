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
 * <li>A voice-opened screen. The hub's voice "open" navigates through
 * {@code /hub/api/assist/<ticket>/?nav=1}; a redeemed ticket redirects to the
 * page with the {@link #MARKER} fragment, a refused one back to where the
 * screen was (no marker). WebView reports a server redirect to onPageStarted
 * with the final URL only (fragment included, checked on the Android 9 Connect
 * display), so the marker on the landing URL is the one positive signal that a
 * voice "open" succeeded: an ordinary load that supersedes the ticket request,
 * and a refused ticket, carry none. The yield lasts while that page is up
 * (reloads included) and ends when the page goes elsewhere or the conversation
 * is over. The kiosk strips the marker once the page has loaded.</li>
 * </ul>
 * Any other page load (a reload, the screensaver's return home, a hub update's
 * self-reload) does not hide the overlay.
 */
final class OverlayYield {
    /** The fragment the hub's ticket redirect adds to a whole-page voice "open". */
    static final String MARKER = "#bdh-assist";

    private boolean alert, action;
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
     * Returns true when this is a voice-opened page that now hides the overlay.
     */
    boolean pageStarted(String url, boolean conversation) {
        alert = false;
        String p = path(url);
        if (conversation && hasMarker(url) && p != null) {
            action = true;
            actionPath = p;
            return true;
        }
        if (action && !samePath(p, actionPath)) {
            action = false;
            actionPath = null;
        }
        return false;
    }

    /** The overlay went idle: a voice-opened screen no longer hides the next conversation. */
    void conversationOver() {
        action = false;
        actionPath = null;
    }

    /** The URL ends in the hub's voice-open marker fragment. */
    static boolean hasMarker(String url) {
        return url != null && url.endsWith(MARKER);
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
