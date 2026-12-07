package com.blackdiamondlodge.display;

import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Plain-JVM tests for {@link RenderClient} against a fake hub that follows the hub's protocol. */
public final class RenderClientTest {
    private static int passed;
    static final String ORIGIN = "http://hub:8000";
    static final String ID = "0123456789abcdef";
    static final String CRED = "BDH-Screen " + ID + ":" + "s".repeat(43);
    static final String BOOT = "00000000-0000-4000-8000-000000000001";

    static final class Prefs implements RemoteSignin.Store {
        final Map<String, String> m = new HashMap<>();
        int writes;
        /** Every write fails (disk full, commit() false). */
        boolean failWrites;
        /** Only the write that stores the agreed key fails. */
        boolean failKeySave;
        public String get(String k) { return m.get(k); }
        public boolean put(Map<String, String> v) {
            if (failWrites) return false;
            if (failKeySave && v.get(RenderClient.K_KEY) != null) return false;
            writes++;
            for (Map.Entry<String, String> e : v.entrySet()) {
                if (e.getValue() == null) m.remove(e.getKey()); else m.put(e.getKey(), e.getValue());
            }
            return true;
        }
    }

    /** A fake hub: key agreement (first key stays; same pub retried gets the same answer), signed replies. */
    static final class Hub implements RenderClient.Http {
        final SecureRandom r = new SecureRandom();
        byte[] kioskPub, hubPub, key;
        String lastNonce;
        boolean loseNextReply, badSig, sigForOtherSeq, noSig, notFound;
        boolean restart = true;
        int keyCalls;
        String status401;
        final List<String> bodies = new ArrayList<>();
        final List<Map<String, String>> headers = new ArrayList<>();
        Prefs seenPrefs;

        public RenderClient.Reply post(String url, Map<String, String> h, byte[] body) throws IOException {
            headers.add(h);
            String text = new String(body, StandardCharsets.UTF_8);
            bodies.add(text);
            try {
                if (url.equals(ORIGIN + RenderClient.KEY_PATH)) return key(h, text);
                if (url.equals(ORIGIN + RenderClient.SAMPLE_PATH)) return sample(h, body, text);
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException(e);
            }
            return new RenderClient.Reply(404, "{}".getBytes(), null);
        }

        RenderClient.Reply key(Map<String, String> h, String text) throws Exception {
            keyCalls++;
            if (!CRED.equals(h.get("Authorization"))) return json(401, "{\"ok\": false, \"error\": \"unknown screen\"}", null);
            Matcher m = Pattern.compile("\"pub\":\"([A-Za-z0-9_-]+)\"").matcher(text);
            byte[] pub = m.find() ? RenderCrypto.unb64url(m.group(1)) : null;
            PublicKey kp = RenderCrypto.decodePoint(pub);
            if (kp == null) return json(400, "{\"ok\": false, \"error\": \"bad_key\"}", null);
            if (kioskPub != null) {
                if (!java.util.Arrays.equals(kioskPub, pub)) return json(409, "{\"ok\": false, \"error\": \"key_set\"}", null);
            } else {
                KeyPair e = RenderCrypto.generate(r);
                hubPub = RenderCrypto.encodePoint(e.getPublic());
                key = RenderCrypto.derive(e.getPrivate(), kp, ID, pub, hubPub);
                kioskPub = pub; // committed before the reply goes out
            }
            if (loseNextReply) {
                loseNextReply = false;
                throw new IOException("reply lost");
            }
            return json(200, "{\"ok\": true, \"pub\": \"" + RenderCrypto.b64url(hubPub) + "\"}", null);
        }

        RenderClient.Reply sample(Map<String, String> h, byte[] body, String text) {
            if (notFound) return json(404, "<html>Not Found</html>", null);
            if (status401 != null) return json(401, "{\"ok\": false, \"error\": \"" + status401 + "\"}", null);
            String auth = h.get("Authorization");
            Matcher seq = Pattern.compile("\"seq\":(\\d+),\"ts\":(\\d+)").matcher(text);
            if (!seq.find()) return json(400, "{\"ok\": false, \"error\": \"schema\"}", null);
            long s = Long.parseLong(seq.group(1)), ts = Long.parseLong(seq.group(2));
            String want = "BDH-Render " + ID + ":" + RenderCrypto.requestMac(key, "POST", RenderClient.SAMPLE_PATH, body, BOOT, s, ts);
            if (!want.equals(auth)) return json(401, "{\"ok\": false, \"error\": \"bad_sig\"}", null);
            lastNonce = RenderCrypto.b64url(java.util.Arrays.copyOf(RenderCrypto.hmac(key, body), 16));
            String out = "{\"restart_frozen\": " + restart + ", \"hub_nonce\": \"" + lastNonce + "\"}";
            byte[] ob = out.getBytes(StandardCharsets.UTF_8);
            Map<String, String> rh = new HashMap<>();
            String sig = RenderCrypto.responseMac(key, BOOT, sigForOtherSeq ? s + 1 : s, ob);
            if (badSig) sig = sig.substring(0, 63) + (sig.charAt(63) == '0' ? '1' : '0');
            if (!noSig) rh.put("x-bdh-sig", sig);
            return new RenderClient.Reply(200, ob, rh);
        }

        static RenderClient.Reply json(int status, String body, Map<String, String> h) {
            return new RenderClient.Reply(status, body.getBytes(StandardCharsets.UTF_8), h);
        }
    }

    static RenderClient.Sample sample(long measuredAt) {
        RenderClient.Sample s = new RenderClient.Sample();
        s.bootId = BOOT;
        s.uptimeS = 3600;
        s.screenOn = true;
        s.visible = true;
        s.frameAgeS = 1L;
        s.mainStallS = 0L;
        s.faultLines = 2;
        s.faultKinds = new LinkedHashSet<>(java.util.Arrays.asList("gsl_proto", "egl_swap"));
        s.logOk = true;
        s.logLines = 40;
        s.measuredAt = measuredAt;
        return s;
    }

    static String nonceIn(String body) {
        Matcher m = Pattern.compile("\"hub_nonce\":(null|\"([^\"]*)\")").matcher(body);
        return m.find() ? m.group(2) : "missing";
    }

    public static void main(String[] args) throws Exception {
        bodyShape();
        keyAgreement();
        samples();
        restartGate();
        storeFailures();
        errorCodes();
        urlHttp();
        System.out.println("RenderClientTest: " + passed + " passed");
    }

    static void bodyShape() {
        // Exactly the body whose MAC is the shared hub vector (RenderCryptoTest.BODY_N).
        eq("body", RenderClient.body(sample(0), 8, 1796600030L, "AAAAAAAAAAAAAAAAAAAAAA", 1500), RenderCryptoTest.BODY_N);
        RenderClient.Sample u = sample(0);
        u.screenOn = null;
        u.visible = null;
        u.frameAgeS = null;
        u.mainStallS = null;
        u.faultKinds = null;
        u.faultLines = 5000;
        String b = RenderClient.body(u, 1, 1, null, 0);
        eq("unknowns are null", b.contains("\"screen_on\":null,\"visible\":null,\"frame_age_s\":null,\"main_stall_s\":null"), true);
        eq("no nonce is null", b.contains("\"hub_nonce\":null"), true);
        eq("empty kinds", b.contains("\"fault_kinds\":[]"), true);
        eq("fault lines capped at the hub's max", b.contains("\"fault_lines\":1000,"), true);
        eq("bools are JSON bools", b.contains("\"fault_inherited\":false,\"log_ok\":true"), true);
    }

    static void keyAgreement() {
        Prefs p = new Prefs();
        Hub hub = new Hub();
        RenderClient c = new RenderClient(p, hub, new SecureRandom());
        eq("not enrolled", c.ensureKey(ORIGIN, null, 0), "not_enrolled");
        eq("no key, no send", c.send(ORIGIN, CRED, sample(0), 0, 1), "no_key");

        // The hub commits the key, the reply is lost, the kiosk retries with the same public key.
        hub.loseNextReply = true;
        eq("lost reply", c.ensureKey(ORIGIN, CRED, 0), "key: IOException");
        eq("key pair kept for the retry", p.get(RenderClient.K_PEND_PRIV) != null, true);
        String firstPub = hub.bodies.get(hub.bodies.size() - 1);
        // A new process (new client, same prefs) retries.
        RenderClient c2 = new RenderClient(p, hub, new SecureRandom());
        eq("retry", c2.ensureKey(ORIGIN, CRED, 0), "ok");
        eq("same public key resent", hub.bodies.get(hub.bodies.size() - 1), firstPub);
        eq("same key on both sides", RenderCrypto.hex(RenderCrypto.unb64url(p.get(RenderClient.K_KEY))), RenderCrypto.hex(hub.key));
        eq("pending pair dropped", p.get(RenderClient.K_PEND_PRIV), null);
        eq("key bound to the screen", p.get(RenderClient.K_KEY_FOR), ID);
        eq("only the screen credential was sent", hub.headers.get(hub.headers.size() - 1).get("Authorization"), CRED);
        eq("the key never crosses the wire", String.join("\n", hub.bodies).contains(p.get(RenderClient.K_KEY)), false);
        int calls = hub.keyCalls;
        eq("already keyed", c2.ensureKey(ORIGIN, CRED, 0), "ok");
        eq("no second agreement", hub.keyCalls, calls);

        // A different key pair for the same screen gets 409 and changes nothing.
        Prefs q = new Prefs();
        RenderClient other = new RenderClient(q, hub, new SecureRandom());
        eq("different pub", other.ensureKey(ORIGIN, CRED, 0), "key: 409 key_set");
        eq("no key from a 409", q.get(RenderClient.K_KEY), null);

        // Enrolled again under another id: the old key is dropped and a new one agreed.
        Prefs r = new Prefs();
        r.m.put(RenderClient.K_KEY, RenderCrypto.b64url(new byte[32]));
        r.m.put(RenderClient.K_KEY_FOR, "fedcba9876543210");
        Hub h2 = new Hub();
        RenderClient re = new RenderClient(r, h2, new SecureRandom());
        eq("re-enrolled", re.ensureKey(ORIGIN, CRED, 0), "ok");
        eq("new key for the new id", r.get(RenderClient.K_KEY_FOR), ID);
        eq("new key matches hub", RenderCrypto.hex(RenderCrypto.unb64url(r.get(RenderClient.K_KEY))), RenderCrypto.hex(h2.key));

        // A bad hub public key is never used.
        Prefs s = new Prefs();
        RenderClient bad = new RenderClient(s, (url, hd, body) ->
                Hub.json(200, "{\"ok\": true, \"pub\": \"" + RenderCrypto.b64url(new byte[65]) + "\"}", null), new SecureRandom());
        eq("off-curve hub key", bad.ensureKey(ORIGIN, CRED, 0), "key: bad_hub_key");
        eq("no key stored", s.get(RenderClient.K_KEY), null);
    }

    static void samples() {
        Prefs p = new Prefs();
        Hub hub = new Hub();
        RenderClient c = new RenderClient(p, hub, new SecureRandom());
        c.ensureKey(ORIGIN, CRED, 0);
        int writesBefore = p.writes;

        // First sample after the key: no nonce yet.
        eq("send 1", c.send(ORIGIN, CRED, sample(1000), 2500, 1796600000L), "ok");
        String b1 = hub.bodies.get(hub.bodies.size() - 1);
        eq("first sample has no nonce", nonceIn(b1), null);
        eq("seq 1", b1.contains("\"seq\":1,"), true);
        eq("age from uptime", b1.contains("\"age_ms\":1500,"), true);
        eq("seq stored before send", p.writes > writesBefore, true);
        String n1 = hub.lastNonce;
        eq("verified nonce kept", c.nonce(), n1);

        // The next sample echoes the verified reply's nonce.
        eq("send 2", c.send(ORIGIN, CRED, sample(3000), 3000, 1796600030L), "ok");
        String b2 = hub.bodies.get(hub.bodies.size() - 1);
        eq("echoes nonce", nonceIn(b2), n1);
        eq("seq 2", b2.contains("\"seq\":2,"), true);
        String n2 = hub.lastNonce;

        // Unverified replies change nothing: bad signature, a signature for another seq, none at all.
        hub.restart = false;
        hub.badSig = true;
        eq("bad sig", c.send(ORIGIN, CRED, sample(4000), 4000, 1796600060L), "unsigned_reply");
        hub.badSig = false;
        hub.sigForOtherSeq = true;
        eq("sig for another seq", c.send(ORIGIN, CRED, sample(4000), 4000, 1796600060L), "unsigned_reply");
        hub.sigForOtherSeq = false;
        hub.noSig = true;
        eq("no sig", c.send(ORIGIN, CRED, sample(4000), 4000, 1796600060L), "unsigned_reply");
        hub.noSig = false;
        eq("nonce from an unverified reply never used", c.nonce(), n2);
        eq("an unverified reply turns the kill path off", c.restartFrozen(4000), false);
        eq("send after unverified", c.send(ORIGIN, CRED, sample(5000), 5000, 1796600090L), "ok");
        eq("echoes the last verified nonce", nonceIn(hub.bodies.get(hub.bodies.size() - 1)), n2);
        eq("verified restart_frozen off", c.restartFrozen(5000), false);
        hub.restart = true;

        // Seq survives a process restart (same prefs); a new boot starts again at 1.
        RenderClient again = new RenderClient(p, hub, new SecureRandom());
        eq("restart send", again.send(ORIGIN, CRED, sample(6000), 6000, 1796600120L), "ok");
        String b3 = hub.bodies.get(hub.bodies.size() - 1);
        eq("seq continues across processes", b3.contains("\"seq\":7,"), true);
        eq("a new process has no nonce", nonceIn(b3), null);
        eq("next seq for a new boot", again.nextSeq("99999999-0000-4000-8000-000000000001"), 1L);
        eq("next seq for the old boot again", again.nextSeq(BOOT), 1L);

        // Measurement too old or in the future: not sent (age_ms must fit the hub's 0..60000).
        int n = hub.bodies.size();
        eq("stale measurement", c.send(ORIGIN, CRED, sample(0), 60_001, 1), "stale_measurement");
        eq("future measurement", c.send(ORIGIN, CRED, sample(10), 5, 1), "stale_measurement");
        RenderClient.Sample nb = sample(0);
        nb.bootId = "";
        eq("no boot id", c.send(ORIGIN, CRED, nb, 0, 1), "no_boot_id");
        eq("nothing sent", hub.bodies.size(), n);

        // Errors are reported with the hub's reason, cleaned.
        hub.status401 = "bad_sig";
        eq("401", c.send(ORIGIN, CRED, sample(0), 0, 1), "401 bad_sig");
        // The hub lost our key: try a fresh agreement, at most every 10 min; keep the key if refused.
        hub.status401 = "no_key";
        eq("401 no_key", c.send(ORIGIN, CRED, sample(0), 0, 1), "401 no_key");
        String keyBefore = p.get(RenderClient.K_KEY);
        int kc = hub.keyCalls;
        eq("rekey attempt refused", c.ensureKey(ORIGIN, CRED, 1_000_000), "key: 409 key_set");
        eq("rekey tried", hub.keyCalls, kc + 1);
        eq("old key kept", p.get(RenderClient.K_KEY), keyBefore);
        eq("refused rekey stops retrying", c.ensureKey(ORIGIN, CRED, 2_000_000), "ok");
        eq("no further rekey", hub.keyCalls, kc + 1);
        // The hub really lost it (screen data restored): the rekey succeeds and replaces the key.
        hub.kioskPub = null;
        c.send(ORIGIN, CRED, sample(0), 0, 1);
        eq("rekey paced", c.ensureKey(ORIGIN, CRED, 1_000_001), "ok");
        eq("paced: no call within 10 min", hub.keyCalls, kc + 1);
        eq("rekey after 10 min", c.ensureKey(ORIGIN, CRED, 1_000_000 + RenderClient.REKEY_EVERY_MS), "ok");
        eq("new key matches hub", RenderCrypto.hex(RenderCrypto.unb64url(p.get(RenderClient.K_KEY))), RenderCrypto.hex(hub.key));
        hub.status401 = null;
        eq("after rekey", c.send(ORIGIN, CRED, sample(0), 0, 1796600200L), "ok");
    }

    /**
     * Review HIGH 3: the kill path is on only right after a verified reply that says
     * restart_frozen=true. afcc7ff defaulted to on and persisted the flag.
     */
    static void restartGate() {
        Prefs p = new Prefs();
        p.m.put("restart_frozen", "1"); // what afcc7ff stored
        Hub hub = new Hub();
        RenderClient c = new RenderClient(p, hub, new SecureRandom());
        eq("no reply yet: off", c.restartFrozen(0), false);
        c.ensureKey(ORIGIN, CRED, 0);
        eq("key only: off", c.restartFrozen(0), false);
        eq("verified true", c.send(ORIGIN, CRED, sample(10_000), 10_000, 1796600000L), "ok");
        eq("verified true: on", c.restartFrozen(10_000), true);
        eq("verified true, 120 s later: on", c.restartFrozen(10_000 + RenderClient.REPLY_FRESH_MS), true);
        eq("verified true, 121 s later: off", c.restartFrozen(10_000 + 121_000), false);
        eq("clock before the send: off", c.restartFrozen(9_999), false);
        // A new process (same prefs) knows nothing until its own verified reply.
        eq("new process: off", new RenderClient(p, hub, new SecureRandom()).restartFrozen(10_000), false);
        // Unsigned reply carrying true.
        c.send(ORIGIN, CRED, sample(20_000), 20_000, 1796600030L);
        hub.noSig = true;
        eq("unsigned reply", c.send(ORIGIN, CRED, sample(21_000), 21_000, 1796600031L), "unsigned_reply");
        eq("unsigned true: off", c.restartFrozen(21_000), false);
        hub.noSig = false;
        // A hub without the render endpoint (older image).
        c.send(ORIGIN, CRED, sample(30_000), 30_000, 1796600060L);
        eq("on again", c.restartFrozen(30_000), true);
        hub.notFound = true;
        eq("404 hub", c.send(ORIGIN, CRED, sample(31_000), 31_000, 1796600061L), "404");
        eq("404 hub: off", c.restartFrozen(31_000), false);
        hub.notFound = false;
        // Verified false.
        hub.restart = false;
        eq("verified false", c.send(ORIGIN, CRED, sample(40_000), 40_000, 1796600090L), "ok");
        eq("verified false: off", c.restartFrozen(40_000), false);
        hub.restart = true;
        // Transport failure after a verified true.
        c.send(ORIGIN, CRED, sample(50_000), 50_000, 1796600120L);
        RenderClient.Http down = (u, h, b) -> { throw new IOException("down"); };
        RenderClient d = new RenderClient(p, down, new SecureRandom());
        eq("down: off", d.restartFrozen(50_000), false);
        hub.status401 = "bad_sig";
        c.send(ORIGIN, CRED, sample(51_000), 51_000, 1796600121L);
        eq("error reply: off", c.restartFrozen(51_000), false);
        hub.status401 = null;
        // Never persisted.
        eq("nothing about it in prefs (beyond the stale key)", p.m.keySet().stream()
                .filter(k -> k.contains("restart") && !k.equals("restart_frozen")).count(), 0L);
    }

    /** Review MED 6: a write that fails stops the step; nothing goes out unstored. */
    static void storeFailures() {
        // The pending key pair can't be stored: no key request at all.
        Prefs p = new Prefs();
        p.failWrites = true;
        Hub hub = new Hub();
        RenderClient c = new RenderClient(p, hub, new SecureRandom());
        eq("pending pair not stored", c.ensureKey(ORIGIN, CRED, 0), "store_failed");
        eq("no HTTP without a stored pair", hub.bodies.size(), 0);

        // The agreed key can't be stored: not provisioned, the pending pair is kept, a retry (same pub)
        // ends with the same key.
        Prefs q = new Prefs();
        q.failKeySave = true;
        Hub h2 = new Hub();
        RenderClient k = new RenderClient(q, h2, new SecureRandom());
        eq("key not stored", k.ensureKey(ORIGIN, CRED, 0), "store_failed");
        eq("not provisioned", k.hasKey(ID), false);
        eq("pending kept", q.get(RenderClient.K_PEND_PUB) != null, true);
        q.failKeySave = false;
        eq("retry stores it", k.ensureKey(ORIGIN, CRED, 0), "ok");
        eq("same key as the hub", RenderCrypto.hex(RenderCrypto.unb64url(q.get(RenderClient.K_KEY))), RenderCrypto.hex(h2.key));

        // The next seq can't be stored: nothing is sent.
        int before = h2.bodies.size();
        q.failWrites = true;
        eq("seq not stored", k.send(ORIGIN, CRED, sample(0), 0, 1796600000L), "store_failed");
        eq("no HTTP without a stored seq", h2.bodies.size(), before);
        eq("nextSeq reports the failure", k.nextSeq(BOOT), -1L);
        q.failWrites = false;
        eq("sends once writes work", k.send(ORIGIN, CRED, sample(0), 0, 1796600000L), "ok");

        // Re-enrolled, and the old key can't be wiped: stop.
        Prefs r = new Prefs();
        r.m.put(RenderClient.K_KEY, RenderCrypto.b64url(new byte[32]));
        r.m.put(RenderClient.K_KEY_FOR, "fedcba9876543210");
        r.failWrites = true;
        Hub h3 = new Hub();
        eq("old key not wiped", new RenderClient(r, h3, new SecureRandom()).ensureKey(ORIGIN, CRED, 0), "store_failed");
        eq("no HTTP", h3.bodies.size(), 0);
    }

    /** Review MED 8: status shows only HTTP codes and allowlisted protocol codes, never reply text. */
    static void errorCodes() {
        Prefs p = new Prefs();
        Hub hub = new Hub();
        RenderClient c = new RenderClient(p, hub, new SecureRandom());
        c.ensureKey(ORIGIN, CRED, 0);
        hub.status401 = "<img src=x onerror=alert(1)> token=abc";
        eq("hostile error text", c.send(ORIGIN, CRED, sample(0), 0, 1), "401 other");
        eq("hostile text not in status", c.last().contains("img") || c.last().contains("token"), false);
        hub.status401 = "replay";
        eq("allowlisted", c.send(ORIGIN, CRED, sample(0), 0, 1), "401 replay");
        hub.status401 = null;
        for (String e : new String[]{"bad_key", "key_set", "no_vault", "too_big", "no_auth", "no_key", "schema",
                "bad_sig", "clock", "retired_boot", "replay", "bad", "forbidden"}) {
            eq("code " + e, RenderClient.code(e), e);
        }
        eq("hub's 'unknown screen'", RenderClient.code("unknown screen"), "unknown_screen");
        eq("unknown code", RenderClient.code("Traceback (most recent call last)"), "other");
        eq("near miss", RenderClient.code("replay "), "other");
        eq("null", RenderClient.code(null), null);
        // The key endpoint's errors go through the same list.
        Prefs q = new Prefs();
        RenderClient k = new RenderClient(q, (u, h, b) -> Hub.json(401, "{\"ok\": false, \"error\": \"unknown screen\"}", null), new SecureRandom());
        eq("key: unknown screen", k.ensureKey(ORIGIN, CRED, 0), "key: 401 unknown_screen");
        RenderClient k2 = new RenderClient(new Prefs(), (u, h, b) -> Hub.json(500, "{\"ok\": false, \"error\": \"Internal: /app/x.py line 3\"}", null), new SecureRandom());
        eq("key: free text", k2.ensureKey(ORIGIN, CRED, 0), "key: 500 other");
    }

    /** The real transport against a local server: headers lower-cased, error bodies read. */
    static void urlHttp() throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        final String[] seenAuth = new String[1];
        s.createContext("/", ex -> {
            seenAuth[0] = ex.getRequestHeaders().getFirst("Authorization");
            read(ex.getRequestBody());
            boolean err = ex.getRequestURI().getPath().endsWith("/render/");
            byte[] out = (err ? "{\"ok\": false, \"error\": \"replay\"}" : "{\"ok\": true}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("X-BDH-Sig", "abc");
            ex.sendResponseHeaders(err ? 409 : 200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        s.start();
        try {
            String base = "http://127.0.0.1:" + s.getAddress().getPort();
            RenderClient.Http h = RenderClient.urlHttp(5000);
            Map<String, String> hd = new HashMap<>();
            hd.put("Authorization", "BDH-Render x:y");
            RenderClient.Reply ok = h.post(base + RenderClient.KEY_PATH, hd, "{}".getBytes());
            eq("http 200", ok.status, 200);
            eq("header lower-cased", ok.headers.get("x-bdh-sig"), "abc");
            eq("auth header sent", seenAuth[0], "BDH-Render x:y");
            RenderClient.Reply e = h.post(base + RenderClient.SAMPLE_PATH, hd, "{}".getBytes());
            eq("http 409", e.status, 409);
            eq("error body", RemoteSignin.jsonString(e.text(), "error"), "replay");
        } finally {
            s.stop(0);
        }
    }

    static byte[] read(InputStream in) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] b = new byte[1024];
        int n;
        while ((n = in.read(b)) > 0) o.write(b, 0, n);
        return o.toByteArray();
    }

    static void eq(String what, Object got, Object want) {
        if (got == null ? want != null : !got.equals(want)) {
            System.err.println("FAIL " + what + ": got " + got + ", want " + want);
            System.exit(1);
        }
        passed++;
    }
}
