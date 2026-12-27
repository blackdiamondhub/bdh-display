package com.blackdiamondlodge.display;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Remote sign-in (1.18): an admin signs this screen in from the hub's Settings.
 *
 * <p>The hub sends the page's own socket a one-use grant; the page hands it to
 * this app over the message port only the top-level hub page gets ({@link WallBridge}),
 * and this class posts it to the hub with the
 * screen's credential, the WebView's own session cookie and its CSRF token. The
 * hub signs that session in and rotates it; the new cookie is installed for the
 * hub's origin only. The credential (a random secret made here when an admin set
 * the screen up) never reaches page script, and is sent only to the hub origin it
 * was made for. The page can't choose where anything is posted.
 *
 * <p>Plain Java (no Android APIs) so test/ can run it against a fake hub. Call it
 * off the UI thread: it does blocking HTTP.
 */
final class RemoteSignin {
    static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{20,100}");
    static final Pattern CSRF = Pattern.compile("[A-Za-z0-9_-]{16,128}");
    static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{8,64}");
    static final Pattern SECRET = Pattern.compile("[A-Za-z0-9_-]{32,128}");
    /** A Django signed value (base64url payload, ':' timestamp, ':' signature; '.' = compressed). */
    static final Pattern SPEAKER = Pattern.compile("[A-Za-z0-9_.:-]{20,512}");

    static final String CHECK_IN = "/wall-screens/device/check-in/";
    static final String REDEEM = "/wall-screens/device/redeem/";
    static final String ENROL = "/wall-screens/device/enrol/";

    static final String K_ID = "wall_id", K_SECRET = "wall_secret", K_ORIGIN = "wall_origin";

    /** The app's preferences (SharedPreferences "bdh"). */
    interface Store {
        String get(String key);

        /** Writes all of them at once (durably); a null value removes the key. False if the write failed. */
        boolean put(Map<String, String> values);
    }

    /** The WebView's cookie jar (CookieManager). */
    /**
     * Whether the page that asked is still the one showing (MainActivity: the
     * document generation its port was handed out under). Checked on the worker
     * before any request and again before a sign-in cookie is installed.
     */
    interface Fence {
        boolean ok();
    }

    private static boolean gone(Fence f) {
        return f != null && !f.ok();
    }

    static final String GONE = "page gone";

    interface Cookies {
        /** The Cookie header value for {@code url}, or null. */
        String get(String url);

        /** Installs one Set-Cookie header value for {@code url}. */
        void set(String url, String setCookie);

        void flush();
    }

    static final class Reply {
        final int status;
        final String body;
        final List<String> setCookies;
        /** The page went while the hub answered: its cookies were not installed. */
        boolean fenced;

        Reply(int status, String body, List<String> setCookies) {
            this.status = status;
            this.body = body;
            this.setCookies = setCookies;
        }
    }

    private final Store store;
    private final Cookies cookies;
    private final SecureRandom random;
    private final String version;
    private volatile String csrf;
    private volatile String csrfOrigin;
    int timeoutMs = 10_000;

    RemoteSignin(Store store, Cookies cookies, SecureRandom random, String version) {
        this.store = store;
        this.cookies = cookies;
        this.random = random;
        this.version = version == null ? "" : version.replaceAll("[^0-9A-Za-z._-]", "");
    }

    /** "http://host:port" (lower case, default port dropped) of an http(s) URL, or null. */
    static String origin(String url) {
        if (url == null) return null;
        try {
            URI u = new URI(url.trim());
            String scheme = u.getScheme() == null ? null : u.getScheme().toLowerCase(Locale.ROOT);
            String host = u.getHost() == null ? null : u.getHost().toLowerCase(Locale.ROOT);
            if (host == null || host.isEmpty() || !("http".equals(scheme) || "https".equals(scheme))) return null;
            if (u.getRawUserInfo() != null) return null;
            int port = u.getPort();
            if (port == ("http".equals(scheme) ? 80 : 443)) port = -1;
            return scheme + "://" + host + (port == -1 ? "" : ":" + port);
        } catch (Exception e) {
            return null;
        }
    }

    static boolean sameOrigin(String a, String b) {
        String oa = origin(a);
        return oa != null && oa.equals(origin(b));
    }

    static String token(SecureRandom r, int bytes) {
        byte[] b = new byte[bytes];
        r.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    /** A string value from a flat JSON object, still JSON-escaped (safe inside "..."), or null. */
    static String jsonString(String json, String key) {
        if (json == null) return null;
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"((?:[^\"\\\\\\u0000-\\u001f]|\\\\.)*)\"")
                .matcher(json);
        return m.find() ? m.group(1).replace("\u2028", "\\u2028").replace("\u2029", "\\u2029") : null;
    }

    static boolean jsonTrue(String json, String key) {
        return json != null && Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*true\\b").matcher(json).find();
    }

    /** What the page is told: built here from known fields, never the hub's raw body. */
    static String pageResult(boolean ok, String name, String reason, String error) {
        StringBuilder sb = new StringBuilder("{\"ok\":").append(ok);
        if (name != null) sb.append(",\"name\":\"").append(name).append('"');
        if (reason != null && reason.matches("[a-z_]{1,20}")) sb.append(",\"reason\":\"").append(reason).append('"');
        if (error != null) sb.append(",\"error\":\"").append(error.replaceAll("[^A-Za-z0-9 _-]", "")).append('"');
        return sb.append('}').toString();
    }

    // ---- The credential ----------------------------------------------------------

    /** Whether this screen is set up for remote sign-in with the hub at {@code hubUrl}. */
    boolean enrolledFor(String hubUrl) {
        return credential(hubUrl) != null;
    }

    /** "BDH-Screen id:secret" for the hub at {@code hubUrl}, or null (also used by RenderClient). */
    String credential(String hubUrl) {
        String id = store.get(K_ID), secret = store.get(K_SECRET), o = store.get(K_ORIGIN);
        if (id == null || secret == null || o == null || !ID.matcher(id).matches()
                || !SECRET.matcher(secret).matches() || !o.equals(origin(hubUrl))) return null;
        return "BDH-Screen " + id + ":" + secret;
    }

    void forget() {
        java.util.HashMap<String, String> m = new java.util.HashMap<>();
        m.put(K_ID, null);
        m.put(K_SECRET, null);
        m.put(K_ORIGIN, null);
        store.put(m);
        csrf = null;
    }

    // ---- Calls to the hub -----------------------------------------------------------

    /** Result of a check-in: whether it worked and whether the session cookie changed. */
    static final class CheckIn {
        final boolean ok, cookieChanged, forgotten;
        /** The page went first: nothing was installed, kept or forgotten. */
        boolean fenced;
        /**
         * The hub's speaker ticket for this session (1.24, hub #597), or null. Opaque: a Django
         * signed value bound to this screen and the session the check-in just bound. It is handed
         * to the page only over the main-frame port, and never logged.
         */
        String speaker;

        CheckIn(boolean ok, boolean cookieChanged, boolean forgotten) {
            this.ok = ok;
            this.cookieChanged = cookieChanged;
            this.forgotten = forgotten;
        }

        static CheckIn gone() {
            CheckIn c = new CheckIn(false, false, false);
            c.fenced = true;
            return c;
        }
    }

    /**
     * On each hub page load: ties the WebView's session to this screen and gets
     * the CSRF token for later posts. A 401 means the screen was removed at the
     * hub: the credential is forgotten. Null if the screen isn't set up for this hub.
     */
    CheckIn checkIn(String hubUrl) {
        return checkIn(hubUrl, null);
    }

    /**
     * As {@link #checkIn(String)}, for the page behind {@code fence}: if that page
     * has gone (before the call or while the hub answered), no cookie is installed,
     * the CSRF token isn't kept and the credential isn't forgotten; the next page's
     * own check-in does that work.
     */
    CheckIn checkIn(String hubUrl, Fence fence) {
        String auth = credential(hubUrl);
        if (auth == null) return null;
        if (gone(fence)) return CheckIn.gone();
        String o = origin(hubUrl);
        String before = cookies.get(o + "/");
        Reply r = post(o, CHECK_IN, "{\"version\":\"" + version + "\"}", auth, null, fence);
        if (r.fenced) return CheckIn.gone();
        if (r.status == 401) {
            forget();
            return new CheckIn(false, false, true);
        }
        String token = r.status == 200 ? jsonString(r.body, "csrf") : null;
        if (token == null || !CSRF.matcher(token).matches()) return new CheckIn(false, false, false);
        csrf = token;
        csrfOrigin = o;
        String after = cookies.get(o + "/");
        CheckIn c = new CheckIn(true, before == null ? after != null : !before.equals(after), false);
        String speaker = jsonString(r.body, "speaker");
        c.speaker = speaker != null && SPEAKER.matcher(speaker).matches() ? speaker : null;
        return c;
    }

    /**
     * Redeems a grant the page was sent. Returns the JSON object the page is
     * given ({@code BDHWallScreen.result}).
     */
    String redeem(String hubUrl, String grant) {
        return redeem(hubUrl, grant, null);
    }

    /**
     * As {@link #redeem(String, String)}, for the page behind {@code fence}: nothing
     * is sent once that page has gone, and the signed-in cookie isn't installed if
     * it went while the hub answered (the hub ends that sign-in at the next check-in).
     */
    String redeem(String hubUrl, String grant, Fence fence) {
        if (grant == null || !TOKEN.matcher(grant).matches()) return pageResult(false, null, null, "bad");
        String auth = credential(hubUrl);
        if (auth == null) return pageResult(false, null, null, "not set up");
        if (gone(fence)) return pageResult(false, null, null, GONE);
        String o = origin(hubUrl);
        if (csrf == null || !o.equals(csrfOrigin)) {
            CheckIn c = checkIn(hubUrl, fence);
            if (c != null && c.fenced) return pageResult(false, null, null, GONE);
            if (c == null || !c.ok) return pageResult(false, null, null, "check-in failed");
            if (gone(fence)) return pageResult(false, null, null, GONE);
        }
        String body = "{\"grant\":\"" + grant + "\"}";
        Reply r = post(o, REDEEM, body, auth, csrf, fence);
        if (r.status == 403 && !r.fenced) {
            // The CSRF token went stale (a sign-in or out elsewhere rotated it): once more.
            CheckIn c = checkIn(hubUrl, fence);
            if (c != null && c.fenced) return pageResult(false, null, null, GONE);
            if (c == null || !c.ok) return pageResult(false, null, null, "check-in failed");
            if (gone(fence)) return pageResult(false, null, null, GONE);
            r = post(o, REDEEM, body, auth, csrf, fence);
        }
        if (r.fenced) {
            csrf = null;
            return pageResult(false, null, null, GONE);
        }
        if (r.status == 401) {
            forget();
            return pageResult(false, null, null, "not set up");
        }
        if (r.status == 200 && jsonTrue(r.body, "ok")) {
            csrf = null; // login() rotated it; the next page load checks in again
            return pageResult(true, jsonString(r.body, "name"), jsonString(r.body, "reason"), null);
        }
        String err = jsonString(r.body, "error");
        return pageResult(false, null, null, err != null ? err : "http " + r.status);
    }

    /**
     * Sets this screen up: makes the secret, posts it with the one-use code the
     * page got from Settings and the page's CSRF token, and keeps it on success.
     * Returns the JSON object the page is given ({@code BDHWallScreen.enrolled}).
     */
    String enrol(String hubUrl, String code, String pageCsrf) {
        return enrol(hubUrl, code, pageCsrf, null);
    }

    /**
     * As {@link #enrol(String, String, String)}, for the page behind {@code fence}:
     * nothing is sent once that page has gone, and if it went while the hub answered,
     * no cookie is installed and the credential isn't kept (the hub's entry for it
     * can't check in; Remove it in Settings and set the screen up again).
     */
    String enrol(String hubUrl, String code, String pageCsrf, Fence fence) {
        String o = origin(hubUrl);
        if (o == null || code == null || !TOKEN.matcher(code).matches() || pageCsrf == null
                || !CSRF.matcher(pageCsrf).matches()) return pageResult(false, null, null, "bad");
        if (gone(fence)) return pageResult(false, null, null, GONE);
        String secret = token(random, 32);
        Reply r = post(o, ENROL, "{\"code\":\"" + code + "\",\"secret\":\"" + secret + "\",\"version\":\""
                + version + "\"}", null, pageCsrf, fence);
        if (r.fenced) return pageResult(false, null, null, GONE);
        String id = r.status == 200 && jsonTrue(r.body, "ok") ? jsonString(r.body, "id") : null;
        if (id == null || !ID.matcher(id).matches()) {
            String err = jsonString(r.body, "error");
            return pageResult(false, null, null, err != null ? err : "http " + r.status);
        }
        java.util.HashMap<String, String> m = new java.util.HashMap<>();
        m.put(K_ID, id);
        m.put(K_SECRET, secret);
        m.put(K_ORIGIN, o);
        store.put(m);
        csrf = null;
        return pageResult(true, jsonString(r.body, "name"), null, null);
    }

    /**
     * One POST to the hub origin with the WebView's cookies; Set-Cookie headers
     * from it are installed for that origin only. Never follows redirects.
     */
    Reply post(String origin, String path, String json, String auth, String csrfToken) {
        return post(origin, path, json, auth, csrfToken, null);
    }

    /** As above; if the page behind {@code fence} went while the hub answered, no cookie is installed. */
    Reply post(String origin, String path, String json, String auth, String csrfToken, Fence fence) {
        HttpURLConnection c = null;
        String url = origin + path;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setUseCaches(false);
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("Accept", "application/json");
            c.setRequestProperty("Referer", origin + "/");
            c.setRequestProperty("User-Agent", "BDHDisplay/" + version);
            String jar = cookies.get(origin + "/");
            if (jar != null && !jar.isEmpty()) c.setRequestProperty("Cookie", jar);
            if (auth != null) c.setRequestProperty("Authorization", auth);
            if (csrfToken != null) c.setRequestProperty("X-CSRFToken", csrfToken);
            byte[] out = json.getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(out.length);
            c.getOutputStream().write(out);
            int status = c.getResponseCode();
            List<String> set = new ArrayList<>();
            for (Map.Entry<String, List<String>> e : c.getHeaderFields().entrySet()) {
                if (e.getKey() != null && e.getKey().equalsIgnoreCase("Set-Cookie")) set.addAll(e.getValue());
            }
            InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
            String body = read(in);
            if (gone(fence)) {
                Reply r = new Reply(status, body, new ArrayList<>());
                r.fenced = true;
                return r;
            }
            for (String v : set) cookies.set(origin + "/", v);
            if (!set.isEmpty()) cookies.flush();
            return new Reply(status, body, set);
        } catch (Exception e) {
            return new Reply(0, "", new ArrayList<>());
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static String read(InputStream in) throws java.io.IOException {
        if (in == null) return "";
        try (InputStream s = in) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[2048];
            for (int n; (n = s.read(buf)) > 0 && b.size() < 16_384; ) b.write(buf, 0, n);
            return new String(b.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
