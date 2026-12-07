package com.blackdiamondlodge.display;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Signed render telemetry to the hub (wallscreens render endpoints; protocol in {@link RenderCrypto}).
 * Runs on the {@code render-tx} thread only; pure Java so the plain-JVM tests drive it with a fake hub.
 *
 * <ul>
 *   <li><b>Key.</b> Agreed once per enrolled screen with the screen credential. The key pair is stored
 *   before the request and kept until a valid reply arrives, so a lost reply is retried with the same
 *   public key and ends in the same key (the hub answers a repeat with the same public key).</li>
 *   <li><b>Seq.</b> Per kernel boot, stored before each send, so a restarted process never reuses one.</li>
 *   <li><b>Reply.</b> Used only when its {@code X-BDH-Sig} verifies: then its {@code hub_nonce} is
 *   echoed by the next sample (the hub's freshness proof) and its {@code restart_frozen} is remembered
 *   in memory with the uptime of the send. {@link #restartFrozen(long)} is true only for a verified
 *   {@code true} at most {@link #REPLY_FRESH_MS} old: no reply, an unsigned or bad reply, an error, a
 *   hub without the endpoint, or a new process all mean "off". It is never persisted.</li>
 *   <li><b>Storage.</b> Every write is a {@code commit()} whose result is checked: if the key pair, the
 *   key or the next seq can't be stored, nothing is sent ({@code store_failed}).</li>
 *   <li><b>Status text.</b> {@link #last()} is built only from fixed words, HTTP status codes and the
 *   hub's allowlisted error codes ({@link #ERRORS}); any other reply text shows as {@code other}.</li>
 * </ul>
 */
final class RenderClient {
    static final String KEY_PATH = "/wall-screens/device/render-key/";
    static final String SAMPLE_PATH = "/wall-screens/device/render/";
    static final Pattern NONCE = Pattern.compile("[A-Za-z0-9_-]{22}");
    static final Pattern BOOT = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    /** After the hub says it has no key for us, try a fresh agreement at most this often. */
    static final long REKEY_EVERY_MS = 10 * 60_000;
    /** A verified restart_frozen=true allows a kill for this long after its send (the hub's nonce window). */
    static final long REPLY_FRESH_MS = 120_000;
    /** The hub's protocol error codes that /status may show; anything else is "other". */
    static final Set<String> ERRORS = new java.util.HashSet<>(java.util.Arrays.asList(
            "bad_key", "key_set", "no_vault", "too_big", "no_auth", "no_key", "schema", "bad_sig", "clock",
            "retired_boot", "replay", "unknown_screen", "bad", "forbidden"));

    // prefs keys
    static final String K_KEY = "render_key", K_KEY_FOR = "render_key_for",
            K_PEND_PRIV = "render_pend_priv", K_PEND_PUB = "render_pend_pub", K_PEND_FOR = "render_pend_for",
            K_SEQ = "render_seq", K_SEQ_BOOT = "render_seq_boot";

    interface Http {
        Reply post(String url, Map<String, String> headers, byte[] body) throws IOException;
    }

    static final class Reply {
        final int status;
        final byte[] body;
        /** Header names in lower case. */
        final Map<String, String> headers;

        Reply(int status, byte[] body, Map<String, String> headers) {
            this.status = status;
            this.body = body == null ? new byte[0] : body;
            this.headers = headers == null ? new HashMap<String, String>() : headers;
        }

        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    /** One measurement, sent as a v1 sample. Nullable fields mean "unknown". */
    static final class Sample {
        String bootId;
        long uptimeS;
        Boolean screenOn, visible;
        Long frameAgeS, mainStallS;
        int faultLines;
        Set<String> faultKinds;
        boolean faultInherited, logOk;
        int logLines, stallKills;
        /** uptimeMillis when measured; age_ms is counted from here to the send. */
        long measuredAt;
    }

    private final RemoteSignin.Store store;
    private final Http http;
    private final SecureRandom random;
    private volatile String nonce;
    private volatile String last = "idle";
    private volatile String lastBody;
    private boolean hubLostKey;
    private long lastRekey = Long.MIN_VALUE / 2;
    /** The last verified reply's restart_frozen and the uptime its request was sent at (memory only). */
    private volatile boolean verifiedRestart;
    private volatile long verifiedAt = Long.MIN_VALUE / 2;

    RenderClient(RemoteSignin.Store store, Http http, SecureRandom random) {
        this.store = store;
        this.http = http;
        this.random = random;
    }

    /**
     * The hub's "Restart frozen screens", as the kill path may use it at uptime {@code now}: true only
     * when the latest reply was verified, said true, and was sent at most {@link #REPLY_FRESH_MS} ago.
     */
    boolean restartFrozen(long now) {
        return verifiedRestart && now >= verifiedAt && now - verifiedAt <= REPLY_FRESH_MS;
    }

    /** Any outcome other than a verified reply: the kill path is off until the next one. */
    private String fail(String why) {
        verifiedRestart = false;
        return last = why;
    }

    /** An allowlisted hub error code, or "other" (never free text from a reply). */
    static String code(String err) {
        if (err == null) return null;
        String e = "unknown screen".equals(err) ? "unknown_screen" : err;
        return ERRORS.contains(e) ? e : "other";
    }

    String nonce() { return nonce; }
    String last() { return last; }
    String lastBody() { return lastBody; }
    boolean hasKey(String screenId) {
        return screenId != null && screenId.equals(store.get(K_KEY_FOR)) && key() != null;
    }

    private byte[] key() {
        byte[] k = RenderCrypto.unb64url(store.get(K_KEY));
        return k != null && k.length == RenderCrypto.KEY_BYTES ? k : null;
    }

    /** "BDH-Screen id:secret" -> id, or null. */
    static String screenId(String credential) {
        if (credential == null || !credential.startsWith("BDH-Screen ")) return null;
        int c = credential.indexOf(':');
        return c < 0 ? null : credential.substring("BDH-Screen ".length(), c);
    }

    // ---- The key -----------------------------------------------------------------------

    /**
     * Makes sure there is a render key for the screen in {@code credential}. Returns "ok" or why not.
     * {@code now}: uptimeMillis (rekey pacing).
     */
    String ensureKey(String origin, String credential, long now) {
        String id = screenId(credential);
        if (origin == null || id == null) return fail("not_enrolled");
        if (hasKey(id) && !(hubLostKey && now - lastRekey >= REKEY_EVERY_MS)) return "ok";
        if (!hasKey(id) && store.get(K_KEY) != null) {
            // Enrolled again (another screen id): the old key belongs to a screen the hub forgot.
            Map<String, String> m = new HashMap<>();
            m.put(K_KEY, null);
            m.put(K_KEY_FOR, null);
            if (!store.put(m)) return fail("store_failed");
            nonce = null;
        }
        boolean rekey = hasKey(id);
        if (rekey) lastRekey = now;
        try {
            PrivateKey priv;
            byte[] pub;
            if (id.equals(store.get(K_PEND_FOR)) && store.get(K_PEND_PRIV) != null && store.get(K_PEND_PUB) != null) {
                priv = RenderCrypto.privateFromPkcs8(RenderCrypto.unb64url(store.get(K_PEND_PRIV)));
                pub = RenderCrypto.unb64url(store.get(K_PEND_PUB));
            } else {
                KeyPair kp = RenderCrypto.generate(random);
                priv = kp.getPrivate();
                pub = RenderCrypto.encodePoint(kp.getPublic());
                Map<String, String> m = new HashMap<>();
                m.put(K_PEND_PRIV, RenderCrypto.b64url(priv.getEncoded()));
                m.put(K_PEND_PUB, RenderCrypto.b64url(pub));
                m.put(K_PEND_FOR, id);
                // Before the request: a lost reply must retry with this same pair. Not stored, not sent.
                if (!store.put(m)) return fail("store_failed");
            }
            Map<String, String> h = new HashMap<>();
            h.put("Authorization", credential);
            h.put("Content-Type", "application/json");
            Reply r = http.post(origin + KEY_PATH, h,
                    ("{\"pub\":\"" + RenderCrypto.b64url(pub) + "\"}").getBytes(StandardCharsets.UTF_8));
            String body = r.text();
            if (r.status == 200 && RemoteSignin.jsonTrue(body, "ok")) {
                PublicKey hub = RenderCrypto.decodePoint(RenderCrypto.unb64url(RemoteSignin.jsonString(body, "pub")));
                if (hub == null) return fail("key: bad_hub_key");
                byte[] hubPub = RenderCrypto.encodePoint(hub);
                byte[] k = RenderCrypto.derive(priv, hub, id, pub, hubPub);
                Map<String, String> m = new HashMap<>();
                m.put(K_KEY, RenderCrypto.b64url(k));
                m.put(K_KEY_FOR, id);
                m.put(K_PEND_PRIV, null);
                m.put(K_PEND_PUB, null);
                m.put(K_PEND_FOR, null);
                if (!store.put(m)) return fail("store_failed"); // the pending pair (if kept) retries
                nonce = null;
                hubLostKey = false;
                return last = "ok";
            }
            String err = RemoteSignin.jsonString(body, "error");
            // A rekey that the hub refuses (it still has our key after all) keeps the current key.
            if (rekey && r.status == 409) hubLostKey = false;
            return fail("key: " + r.status + (err == null ? "" : " " + code(err)));
        } catch (Exception e) {
            return fail("key: " + e.getClass().getSimpleName());
        }
    }

    // ---- Samples ---------------------------------------------------------------------

    /** The next seq for {@code boot}, stored before it is used; -1 if it can't be stored. */
    long nextSeq(String boot) {
        long seq = 1;
        if (boot.equals(store.get(K_SEQ_BOOT))) {
            try {
                seq = Long.parseLong(store.get(K_SEQ)) + 1;
            } catch (Exception ignored) {
            }
        }
        Map<String, String> m = new HashMap<>();
        m.put(K_SEQ_BOOT, boot);
        m.put(K_SEQ, String.valueOf(seq));
        return store.put(m) ? seq : -1;
    }

    /** The v1 body, keys in a fixed order (the hub checks the exact key set and the types). */
    static String body(Sample s, long seq, long ts, String hubNonce, long ageMs) {
        StringBuilder b = new StringBuilder(400);
        b.append("{\"v\":1,\"boot_id\":\"").append(s.bootId).append('"')
                .append(",\"seq\":").append(seq)
                .append(",\"ts\":").append(ts)
                .append(",\"hub_nonce\":").append(hubNonce == null ? "null" : "\"" + hubNonce + "\"")
                .append(",\"age_ms\":").append(ageMs)
                .append(",\"uptime_s\":").append(Math.max(0, s.uptimeS))
                .append(",\"screen_on\":").append(s.screenOn)
                .append(",\"visible\":").append(s.visible)
                .append(",\"frame_age_s\":").append(s.frameAgeS == null ? "null" : String.valueOf(Math.max(0, s.frameAgeS)))
                .append(",\"main_stall_s\":").append(s.mainStallS == null ? "null" : String.valueOf(Math.max(0, s.mainStallS)))
                .append(",\"fault_lines\":").append(Math.max(0, Math.min(1000, s.faultLines)))
                .append(",\"fault_kinds\":[");
        int i = 0;
        if (s.faultKinds != null) {
            for (String k : s.faultKinds) b.append(i++ == 0 ? "" : ",").append('"').append(k).append('"');
        }
        b.append("],\"fault_inherited\":").append(s.faultInherited)
                .append(",\"log_ok\":").append(s.logOk)
                .append(",\"log_lines\":").append(Math.max(0, s.logLines))
                .append(",\"stall_kills\":").append(Math.max(0, s.stallKills))
                .append('}');
        return b.toString();
    }

    /**
     * Signs and sends one sample. {@code nowUptime}: uptimeMillis at send (age_ms), {@code nowEpochS}:
     * the wall clock (only the hub's replay window and the signature use it). Returns "ok" or why not.
     */
    String send(String origin, String credential, Sample s, long nowUptime, long nowEpochS) {
        String id = screenId(credential);
        byte[] key = key();
        if (origin == null || id == null) return fail("not_enrolled");
        if (key == null || !id.equals(store.get(K_KEY_FOR))) return fail("no_key");
        if (s.bootId == null || !BOOT.matcher(s.bootId).matches()) return fail("no_boot_id");
        long age = nowUptime - s.measuredAt;
        if (age < 0 || age > 60_000) return fail("stale_measurement");
        long seq = nextSeq(s.bootId);
        if (seq < 0) return fail("store_failed");
        String hubNonce = nonce;
        byte[] body = body(s, seq, nowEpochS, hubNonce, age).getBytes(StandardCharsets.UTF_8);
        lastBody = new String(body, StandardCharsets.UTF_8);
        Map<String, String> h = new HashMap<>();
        h.put("Authorization", RenderCrypto.SCHEME + " " + id + ":"
                + RenderCrypto.requestMac(key, "POST", SAMPLE_PATH, body, s.bootId, seq, nowEpochS));
        h.put("Content-Type", "application/json");
        Reply r;
        try {
            r = http.post(origin + SAMPLE_PATH, h, body);
        } catch (Exception e) {
            return fail("send: " + e.getClass().getSimpleName());
        }
        String text = r.text();
        if (r.status != 200) {
            String err = RemoteSignin.jsonString(text, "error");
            if (r.status == 401 && "no_key".equals(err)) hubLostKey = true;
            return fail(r.status + (err == null ? "" : " " + code(err)));
        }
        String sig = r.headers.get("x-bdh-sig");
        if (!RenderCrypto.macEquals(sig, RenderCrypto.responseMac(key, s.bootId, seq, r.body))) {
            return fail("unsigned_reply");
        }
        verifiedRestart = RemoteSignin.jsonTrue(text, "restart_frozen");
        verifiedAt = nowUptime;
        String n = RemoteSignin.jsonString(text, "hub_nonce");
        nonce = n != null && NONCE.matcher(n).matches() ? n : null;
        return last = "ok";
    }

    // ---- HTTP ------------------------------------------------------------------------

    /** The real transport: plain HttpURLConnection, no redirects, short timeouts. */
    static Http urlHttp(final int timeoutMs) {
        return (url, headers, body) -> {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            try {
                c.setInstanceFollowRedirects(false);
                c.setUseCaches(false);
                c.setConnectTimeout(timeoutMs);
                c.setReadTimeout(timeoutMs);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                for (Map.Entry<String, String> e : headers.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
                c.setFixedLengthStreamingMode(body.length);
                try (OutputStream o = c.getOutputStream()) {
                    o.write(body);
                }
                int status = c.getResponseCode();
                Map<String, String> h = new HashMap<>();
                for (Map.Entry<String, java.util.List<String>> e : c.getHeaderFields().entrySet()) {
                    if (e.getKey() != null && !e.getValue().isEmpty()) {
                        h.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue().get(0));
                    }
                }
                InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
                return new Reply(status, in == null ? new byte[0] : readMax(in, 8192), h);
            } finally {
                c.disconnect();
            }
        };
    }

    private static byte[] readMax(InputStream in, int max) throws IOException {
        try (InputStream s = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[2048];
            int n;
            while ((n = s.read(buf)) > 0 && out.size() < max) out.write(buf, 0, Math.min(n, max - out.size()));
            return out.toByteArray();
        }
    }
}
