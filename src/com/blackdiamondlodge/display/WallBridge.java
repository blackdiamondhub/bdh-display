package com.blackdiamondlodge.display;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Remote sign-in (1.18): which page may talk to {@link RemoteSignin}, and what it may say.
 *
 * <p>When a hub page finishes loading in the top frame, MainActivity makes a
 * message channel and posts one end to the WebView's main frame with the hub's
 * origin as the target (WebView.postWebMessage): Chromium delivers it only to
 * the top-level document, and only if that document's origin is the hub's. An
 * app's iframe (another port, another origin) never gets it, and the page can't
 * name a destination. Each new document bumps the generation: a port handed to
 * an earlier document is dead, so a replaced page can't keep using it.
 *
 * <p>Plain Java so test/ can run it. Call it from the UI thread.
 */
final class WallBridge {
    /** The first message, carrying the port. The page takes the port only from it. */
    static final String HELLO = "bdh-wall:v1";

    private int generation;
    private int offered = -1;

    /** A new document started in the top frame: every port handed out before is dead. */
    synchronized int pageStarted() {
        generation++;
        offered = -1;
        return generation;
    }

    /**
     * A top-frame page finished loading at {@code pageUrl}. Returns the generation
     * to hand its port out under, or -1: not the hub origin, or this document
     * already has one (onPageFinished can come twice).
     */
    synchronized int offer(String hubUrl, String pageUrl) {
        if (!RemoteSignin.sameOrigin(hubUrl, pageUrl) || offered == generation) return -1;
        offered = generation;
        return generation;
    }

    /**
     * Whether a message on the port handed out under {@code gen} (or a reply to it)
     * still belongs to the page showing: the same document, still the hub origin.
     */
    synchronized boolean current(int gen, String hubUrl, String topUrl) {
        return gen >= 0 && gen == generation && offered == gen && RemoteSignin.sameOrigin(hubUrl, topUrl);
    }

    /**
     * Thread-safe, for the worker: whether the document the port was handed out
     * under {@code gen} is still the one showing. A new document (navigation,
     * reload) bumps the generation first, so work queued for the old one stops.
     */
    synchronized boolean alive(int gen) {
        return gen >= 0 && gen == generation && offered == gen;
    }

    /** A request from the page. Only these two exist; nothing names a URL. */
    static final class Msg {
        final String type, grant, code, csrf;

        private Msg(String type, String grant, String code, String csrf) {
            this.type = type;
            this.grant = grant;
            this.code = code;
            this.csrf = csrf;
        }
    }

    static final String REDEEM = "redeem", ENROL = "enrol";
    private static final int MAX = 1024;

    /** The page's message, checked; null for anything else. */
    static Msg parse(String data) {
        if (data == null || data.length() > MAX || !data.trim().startsWith("{")) return null;
        String t = field(data, "t");
        if (REDEEM.equals(t)) {
            String grant = field(data, "grant");
            return grant != null && RemoteSignin.TOKEN.matcher(grant).matches() ? new Msg(REDEEM, grant, null, null) : null;
        }
        if (ENROL.equals(t)) {
            String code = field(data, "code"), csrf = field(data, "csrf");
            return code != null && RemoteSignin.TOKEN.matcher(code).matches() && csrf != null
                    && RemoteSignin.CSRF.matcher(csrf).matches() ? new Msg(ENROL, null, code, csrf) : null;
        }
        return null;
    }

    /** A plain string field (letters, digits, - and _ only: every value the page sends is a token). */
    private static String field(String json, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([A-Za-z0-9_-]{1,200})\"").matcher(json);
        return m.find() ? m.group(1) : null;
    }

    /** First message on the port: whether this screen is set up for remote sign-in with this hub. */
    static String hello(boolean enrolled) {
        return "{\"t\":\"hello\",\"enrolled\":" + enrolled + "}";
    }

    /** The answer to a request ({@code result}: a {@link RemoteSignin#pageResult} object). */
    static String reply(String type, String result) {
        return "{\"t\":\"" + (ENROL.equals(type) ? "enrolled" : "result") + "\",\"r\":" + result + "}";
    }

    static final String CHECKED_IN = "{\"t\":\"checkedIn\"}";

    /**
     * The hub's speaker ticket for the page (1.24, hub #597), or null if it isn't one. The page
     * sends it on its own alerts socket so the hub knows that socket belongs to this enrolled
     * screen's top-level page. The ticket is a {@link RemoteSignin#SPEAKER} token, so it needs no
     * escaping.
     */
    static String speaker(String ticket) {
        if (ticket == null || !RemoteSignin.SPEAKER.matcher(ticket).matches()) return null;
        return "{\"t\":\"speaker\",\"ticket\":\"" + ticket + "\"}";
    }
}
