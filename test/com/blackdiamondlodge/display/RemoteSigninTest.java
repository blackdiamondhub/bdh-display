package com.blackdiamondlodge.display;

import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Plain-JVM tests (no JUnit); run by build.sh. Exits non-zero on the first failure. */
public final class RemoteSigninTest {
    private static int passed;

    /** One request the fake hub saw. */
    static final class Seen {
        String path, auth, cookie, csrf, referer, body;
    }

    static final List<Seen> seen = new ArrayList<>();
    static final Map<String, Object[]> replies = new HashMap<>(); // path -> {status, body, set-cookie or null}

    static final class Prefs implements RemoteSignin.Store {
        final Map<String, String> m = new HashMap<>();
        public String get(String k) { return m.get(k); }
        public boolean put(Map<String, String> v) {
            for (Map.Entry<String, String> e : v.entrySet()) {
                if (e.getValue() == null) m.remove(e.getKey()); else m.put(e.getKey(), e.getValue());
            }
            return true;
        }
    }

    static final class Jar implements RemoteSignin.Cookies {
        final Map<String, String> byUrl = new HashMap<>();
        final List<String[]> installed = new ArrayList<>();
        int flushes;
        public String get(String url) { return byUrl.get(url); }
        public void set(String url, String setCookie) {
            installed.add(new String[]{url, setCookie});
            byUrl.put(url, setCookie.split(";", 2)[0]);
        }
        public void flush() { flushes++; }
    }

    public static void main(String[] args) throws Exception {
        pure();

        HttpServer hub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        hub.createContext("/", ex -> {
            Seen s = new Seen();
            s.path = ex.getRequestURI().getPath();
            s.auth = ex.getRequestHeaders().getFirst("Authorization");
            s.cookie = ex.getRequestHeaders().getFirst("Cookie");
            s.csrf = ex.getRequestHeaders().getFirst("X-CSRFToken");
            s.referer = ex.getRequestHeaders().getFirst("Referer");
            s.body = read(ex.getRequestBody());
            synchronized (seen) { seen.add(s); }
            Object[] r = replies.getOrDefault(s.path, new Object[]{404, "{}", null});
            if (r[2] != null) ex.getResponseHeaders().add("Set-Cookie", (String) r[2]);
            byte[] out = ((String) r[1]).getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders((Integer) r[0], out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        hub.start();
        String url = "http://127.0.0.1:" + hub.getAddress().getPort() + "/";
        String origin = RemoteSignin.origin(url);
        try {
            flows(url, origin);
        } finally {
            hub.stop(0);
        }
        System.out.println("RemoteSigninTest: " + passed + " passed");
    }

    static void pure() {
        eq("origin", RemoteSignin.origin("http://192.168.10.216:8000/apps/x/?a=1"), "http://192.168.10.216:8000");
        eq("origin default port", RemoteSignin.origin("HTTPS://Hub.Local:443/x"), "https://hub.local");
        eq("origin no file", RemoteSignin.origin("file:///sdcard/x.html"), null);
        eq("origin no js", RemoteSignin.origin("javascript:alert(1)"), null);
        eq("origin no userinfo", RemoteSignin.origin("http://evil@192.168.10.216:8000/"), null);
        eq("origin null", RemoteSignin.origin(null), null);
        eq("same", RemoteSignin.sameOrigin("http://h:8000/", "http://h:8000/settings/"), true);
        // The app port (an app's iframe) is another origin.
        eq("app port", RemoteSignin.sameOrigin("http://h:8000/", "http://h:9100/cameras/"), false);
        eq("scheme", RemoteSignin.sameOrigin("http://h:8000/", "https://h:8000/"), false);
        eq("host", RemoteSignin.sameOrigin("http://h:8000/", "http://h.evil:8000/"), false);
        eq("bad never same", RemoteSignin.sameOrigin("about:blank", "about:blank"), false);

        SecureRandom r = new SecureRandom();
        eq("secret shape", RemoteSignin.SECRET.matcher(RemoteSignin.token(r, 32)).matches(), true);
        eq("secrets differ", RemoteSignin.token(r, 32).equals(RemoteSignin.token(r, 32)), false);

        eq("json string", RemoteSignin.jsonString("{\"ok\":true,\"name\":\"Ren\\u00e9e \\\"R\\\"\"}", "name"),
                "Ren\\u00e9e \\\"R\\\"");
        eq("json missing", RemoteSignin.jsonString("{\"ok\":true}", "name"), null);
        eq("json true", RemoteSignin.jsonTrue("{\"ok\": true}", "ok"), true);
        eq("json false", RemoteSignin.jsonTrue("{\"ok\":false,\"x\":\"\\\"ok\\\":true\"}", "ok"), false);
        // The page gets a result built from known fields: nothing the hub sends runs as script.
        eq("page result", RemoteSignin.pageResult(true, "Stefan", "stay", null),
                "{\"ok\":true,\"name\":\"Stefan\",\"reason\":\"stay\"}");
        eq("page result cleans", RemoteSignin.pageResult(false, null, "</script>", "x');alert(1)//"),
                "{\"ok\":false,\"error\":\"xalert1\"}");
    }

    static void flows(String url, String origin) {
        Prefs prefs = new Prefs();
        Jar jar = new Jar();
        RemoteSignin rs = new RemoteSignin(prefs, jar, new SecureRandom(), "1.18");
        jar.byUrl.put(origin + "/", "sessionid=pre");

        // Not set up: no check-in, no redemption, nothing sent.
        eq("not enrolled", rs.enrolledFor(url), false);
        eq("no check-in", rs.checkIn(url), null);
        eq("no redeem", rs.redeem(url, "g".repeat(43)), "{\"ok\":false,\"error\":\"not set up\"}");
        eq("nothing sent", seen.size(), 0);

        // Set up: the code from Settings and the page's CSRF token; the secret is made here.
        replies.put(RemoteSignin.ENROL, new Object[]{200, "{\"ok\":true,\"id\":\"scr_ABCDEFGH12\",\"name\":\"Kitchen\"}", null});
        String page = rs.enrol(url, "c".repeat(43), "p".repeat(64));
        eq("enrolled result", page, "{\"ok\":true,\"name\":\"Kitchen\"}");
        Seen e = seen.get(0);
        eq("enrol path", e.path, RemoteSignin.ENROL);
        eq("enrol no auth", e.auth, null);
        eq("enrol cookie", e.cookie, "sessionid=pre");
        eq("enrol csrf", e.csrf, "p".repeat(64));
        eq("enrol referer", e.referer, origin + "/");
        String secret = prefs.get(RemoteSignin.K_SECRET);
        eq("secret kept", secret != null && RemoteSignin.SECRET.matcher(secret).matches(), true);
        eq("secret posted", e.body.contains("\"secret\":\"" + secret + "\""), true);
        eq("secret not in page result", page.contains(secret), false);
        eq("origin pinned", prefs.get(RemoteSignin.K_ORIGIN), origin);
        eq("enrolled", rs.enrolledFor(url), true);
        // The credential is for this hub only: another origin gets nothing.
        eq("other hub", rs.enrolledFor("http://10.0.0.9:8000/"), false);
        eq("other port", rs.enrolledFor(origin.replaceAll(":\\d+$", ":9100") + "/"), false);
        eq("other hub no check-in", rs.checkIn("http://10.0.0.9:8000/"), null);

        // A failed set-up keeps nothing.
        Prefs p2 = new Prefs();
        RemoteSignin rs2 = new RemoteSignin(p2, new Jar(), new SecureRandom(), "1.18");
        replies.put(RemoteSignin.ENROL, new Object[]{409, "{\"ok\":false,\"error\":\"expired\"}", null});
        eq("enrol refused", rs2.enrol(url, "c".repeat(43), "p".repeat(64)), "{\"ok\":false,\"error\":\"expired\"}");
        eq("nothing kept", p2.m.isEmpty(), true);
        eq("enrol bad code", rs2.enrol(url, "short", "p".repeat(64)), "{\"ok\":false,\"error\":\"bad\"}");

        // Check-in: credential + the WebView's cookie; the session cookie the hub sets is installed.
        seen.clear();
        replies.put(RemoteSignin.CHECK_IN, new Object[]{200, "{\"ok\":true,\"name\":\"Kitchen\",\"csrf\":\"" + "k".repeat(64) + "\"}",
                "sessionid=s1; HttpOnly; Path=/; SameSite=Lax"});
        RemoteSignin.CheckIn ci = rs.checkIn(url);
        eq("check-in ok", ci.ok, true);
        eq("cookie changed", ci.cookieChanged, true);
        eq("no speaker from an older hub", ci.speaker, null);
        eq("check-in auth", seen.get(0).auth, "BDH-Screen scr_ABCDEFGH12:" + secret);
        eq("check-in cookie", seen.get(0).cookie, "sessionid=pre");
        eq("cookie for hub origin only", jar.installed.get(jar.installed.size() - 1)[0], origin + "/");
        eq("flushed", jar.flushes > 0, true);
        replies.put(RemoteSignin.CHECK_IN, new Object[]{200, "{\"ok\":true,\"csrf\":\"" + "k".repeat(64) + "\"}", null});
        eq("cookie unchanged", rs.checkIn(url).cookieChanged, false);

        // 1.24: the hub's speaker ticket is passed on if it is ticket-shaped, else dropped.
        String ticket = "eyJkIjoiYWJjIiwicyI6IjEyMyJ9:1vXyZa:AbC_dEf-0123456789abcdefghij";
        replies.put(RemoteSignin.CHECK_IN, new Object[]{200, "{\"ok\":true,\"csrf\":\"" + "k".repeat(64)
                + "\",\"speaker\":\"" + ticket + "\"}", null});
        eq("speaker ticket", rs.checkIn(url).speaker, ticket);
        replies.put(RemoteSignin.CHECK_IN, new Object[]{200, "{\"ok\":true,\"csrf\":\"" + "k".repeat(64)
                + "\",\"speaker\":\"bad\\\"ticket</script>aaaaaaaaaaaaaaa\"}", null});
        eq("bad speaker ticket dropped", rs.checkIn(url).speaker, null);
        replies.put(RemoteSignin.CHECK_IN, new Object[]{200, "{\"ok\":true,\"csrf\":\"" + "k".repeat(64) + "\"}", null});

        // Redeem: credential + this WebView's session + CSRF; the rotated cookie is installed.
        seen.clear();
        replies.put(RemoteSignin.REDEEM, new Object[]{200, "{\"ok\":true,\"name\":\"Stefan\",\"reason\":\"manual\"}",
                "sessionid=s2; HttpOnly; Path=/; SameSite=Lax"});
        String grant = "G".repeat(43);
        eq("redeemed", rs.redeem(url, grant), "{\"ok\":true,\"name\":\"Stefan\",\"reason\":\"manual\"}");
        Seen rd = seen.get(0);
        eq("redeem path", rd.path, RemoteSignin.REDEEM);
        eq("redeem auth", rd.auth, "BDH-Screen scr_ABCDEFGH12:" + secret);
        eq("redeem session", rd.cookie, "sessionid=s1");
        eq("redeem csrf", rd.csrf, "k".repeat(64));
        eq("redeem body", rd.body, "{\"grant\":\"" + grant + "\"}");
        eq("rotated cookie installed", jar.byUrl.get(origin + "/"), "sessionid=s2");

        // A malformed grant from the page is never posted.
        seen.clear();
        eq("bad grant", rs.redeem(url, "x\";alert(1)//aaaaaaaaaaaaaaaaaaaaa"), "{\"ok\":false,\"error\":\"bad\"}");
        eq("bad grant not sent", seen.size(), 0);

        // After a sign-in the CSRF token is stale: the next redemption checks in first.
        seen.clear();
        replies.put(RemoteSignin.REDEEM, new Object[]{409, "{\"ok\":false,\"error\":\"redeemed\"}", null});
        eq("refused", rs.redeem(url, grant), "{\"ok\":false,\"error\":\"redeemed\"}");
        eq("checked in first", seen.get(0).path, RemoteSignin.CHECK_IN);

        // A stale CSRF token (403): check in again and retry once.
        seen.clear();
        replies.put(RemoteSignin.REDEEM, new Object[]{403, "<html>CSRF</html>", null});
        eq("403 twice", rs.redeem(url, grant), "{\"ok\":false,\"error\":\"http 403\"}");
        eq("403 retried once", seen.size(), 3); // redeem 403 -> check-in -> redeem 403: done

        // Removed at the hub: 401 forgets the credential.
        replies.put(RemoteSignin.CHECK_IN, new Object[]{401, "{\"ok\":false,\"error\":\"unknown screen\"}", null});
        RemoteSignin.CheckIn gone = rs.checkIn(url);
        eq("forgotten", gone.forgotten, true);
        eq("no credential left", prefs.get(RemoteSignin.K_SECRET), null);
        eq("not enrolled after", rs.enrolledFor(url), false);

        fenced(url, origin);

        // Hub down: no crash, a plain failure.
        RemoteSignin down = new RemoteSignin(new Prefs(), new Jar(), new SecureRandom(), "1.18");
        down.timeoutMs = 1000;
        eq("down", down.enrol("http://127.0.0.1:1/", "c".repeat(43), "p".repeat(64)), "{\"ok\":false,\"error\":\"http 0\"}");
    }

    /** Native work is fenced by the document that asked (WallBridge generation). */
    static void fenced(String url, String origin) {
        Prefs prefs = new Prefs();
        Jar jar = new Jar();
        RemoteSignin rs = new RemoteSignin(prefs, jar, new SecureRandom(), "1.18");
        jar.byUrl.put(origin + "/", "sessionid=pre");
        replies.put(RemoteSignin.ENROL, new Object[]{200, "{\"ok\":true,\"id\":\"scr_ABCDEFGH12\",\"name\":\"Kitchen\"}", null});
        replies.put(RemoteSignin.CHECK_IN, new Object[]{200, "{\"ok\":true,\"csrf\":\"" + "k".repeat(64) + "\"}",
                "sessionid=s1; HttpOnly; Path=/"});
        replies.put(RemoteSignin.REDEEM, new Object[]{200, "{\"ok\":true,\"name\":\"Stefan\",\"reason\":\"stay\"}",
                "sessionid=signed; HttpOnly; Path=/"});
        String grant = "F".repeat(43);

        // The page navigates after set-up is queued but before the worker runs: nothing is sent.
        WallBridge b = new WallBridge();
        b.pageStarted();
        int gen = b.offer(url, url + "settings/");
        RemoteSignin.Fence fence = () -> b.alive(gen);
        b.pageStarted();
        seen.clear();
        eq("enrol fenced", rs.enrol(url, "c".repeat(43), "p".repeat(64), fence), "{\"ok\":false,\"error\":\"page gone\"}");
        eq("enrol fenced sends nothing", seen.size(), 0);
        eq("enrol fenced keeps nothing", prefs.m.isEmpty(), true);

        // Set up from a page that stays.
        WallBridge b2 = new WallBridge();
        b2.pageStarted();
        int g2 = b2.offer(url, url);
        eq("enrol live", rs.enrol(url, "c".repeat(43), "p".repeat(64), () -> b2.alive(g2)),
                "{\"ok\":true,\"name\":\"Kitchen\"}");

        // Redemption queued, then the page navigates before the worker runs: nothing is sent.
        int g3 = b2.offer(url, url); // already offered for this document
        eq("one port per document", g3, -1);
        b2.pageStarted();
        seen.clear();
        eq("redeem fenced", rs.redeem(url, grant, () -> b2.alive(g2)), "{\"ok\":false,\"error\":\"page gone\"}");
        eq("redeem fenced sends nothing", seen.size(), 0);
        eq("pre-login cookie kept", jar.byUrl.get(origin + "/"), "sessionid=pre");

        // The page navigates while the hub answers: the signed-in cookie is not installed.
        int g4 = b2.offer(url, url);
        int[] calls = {0};
        RemoteSignin.Fence flips = () -> {
            if (seen.stream().anyMatch(x -> RemoteSignin.REDEEM.equals(x.path))) b2.pageStarted();
            calls[0]++;
            return b2.alive(g4);
        };
        seen.clear();
        int installed = jar.installed.size();
        eq("redeem fenced late", rs.redeem(url, grant, flips), "{\"ok\":false,\"error\":\"page gone\"}");
        eq("late: redeem was sent", seen.stream().filter(x -> RemoteSignin.REDEEM.equals(x.path)).count(), 1L);
        eq("late: no signed-in cookie", jar.installed.stream().noneMatch(c -> c[1].startsWith("sessionid=signed")), true);
        eq("late: jar not signed in", "sessionid=signed".equals(jar.byUrl.get(origin + "/")), false);
        eq("late: checked fence", calls[0] >= 2, true);

        // Control: the same redemption from a page that stays installs the cookie.
        int g6 = b2.offer(url, url);   // the new document's port
        eq("redeem live", rs.redeem(url, grant, () -> b2.alive(g6)), "{\"ok\":true,\"name\":\"Stefan\",\"reason\":\"stay\"}");
        eq("live: signed-in cookie", jar.byUrl.get(origin + "/"), "sessionid=signed");

        inFlight(url, origin);
    }

    /** A fence that flips (the page navigates) once the hub has seen {@code n} requests to {@code path}. */
    static RemoteSignin.Fence navigatesAfter(WallBridge b, int gen, String path, int n) {
        return () -> {
            long got;
            synchronized (seen) { got = seen.stream().filter(x -> path.equals(x.path)).count(); }
            if (got >= n) b.pageStarted();
            return b.alive(gen);
        };
    }

    static long sent(String path) {
        synchronized (seen) { return seen.stream().filter(x -> path.equals(x.path)).count(); }
    }

    /** The page navigates while a set-up or check-in is with the hub: no cookie or credential side effect. */
    static void inFlight(String url, String origin) {
        String gone = "{\"ok\":false,\"error\":\"page gone\"}";
        String grant = "F".repeat(43);

        // Set-up: the hub answers ok (with a cookie) after the page has gone.
        Prefs p1 = new Prefs();
        Jar j1 = new Jar();
        RemoteSignin r1 = new RemoteSignin(p1, j1, new SecureRandom(), "1.18");
        replies.put(RemoteSignin.ENROL, new Object[]{200, "{\"ok\":true,\"id\":\"scr_ABCDEFGH12\",\"name\":\"Kitchen\"}",
                "csrftoken=rot; Path=/"});
        WallBridge b1 = new WallBridge();
        b1.pageStarted();
        int g1 = b1.offer(url, url + "settings/");
        seen.clear();
        eq("enrol in flight", r1.enrol(url, "c".repeat(43), "p".repeat(64), navigatesAfter(b1, g1, RemoteSignin.ENROL, 1)), gone);
        eq("enrol in flight: was sent", sent(RemoteSignin.ENROL), 1L);
        eq("enrol in flight: no credential kept", p1.m.isEmpty(), true);
        eq("enrol in flight: not set up", r1.enrolledFor(url), false);
        eq("enrol in flight: no cookie installed", j1.installed.isEmpty(), true);
        // Control: the same set-up from a page that stays keeps the credential and the cookie.
        int g1b = b1.offer(url, url + "settings/");
        eq("enrol stays", r1.enrol(url, "c".repeat(43), "p".repeat(64), () -> b1.alive(g1b)),
                "{\"ok\":true,\"name\":\"Kitchen\"}");
        eq("enrol stays: credential kept", r1.enrolledFor(url), true);
        eq("enrol stays: cookie installed", j1.byUrl.get(origin + "/"), "csrftoken=rot");
        replies.put(RemoteSignin.ENROL, new Object[]{200, "{\"ok\":true,\"id\":\"scr_ABCDEFGH12\",\"name\":\"Kitchen\"}", null});

        // Redemption's first check-in: the page goes while the hub answers it.
        Prefs p2 = new Prefs();
        Jar j2 = new Jar();
        RemoteSignin r2 = new RemoteSignin(p2, j2, new SecureRandom(), "1.18");
        r2.enrol(url, "c".repeat(43), "p".repeat(64));   // no CSRF token yet: redeem checks in first
        j2.byUrl.put(origin + "/", "sessionid=pre");
        replies.put(RemoteSignin.CHECK_IN, new Object[]{200, "{\"ok\":true,\"csrf\":\"" + "k".repeat(64) + "\"}",
                "sessionid=c1; HttpOnly; Path=/"});
        replies.put(RemoteSignin.REDEEM, new Object[]{200, "{\"ok\":true,\"name\":\"Stefan\",\"reason\":\"stay\"}",
                "sessionid=signed; HttpOnly; Path=/"});
        WallBridge b2 = new WallBridge();
        b2.pageStarted();
        int g2 = b2.offer(url, url);
        seen.clear();
        int before = j2.installed.size();
        eq("check-in in flight", r2.redeem(url, grant, navigatesAfter(b2, g2, RemoteSignin.CHECK_IN, 1)), gone);
        eq("check-in in flight: was sent", sent(RemoteSignin.CHECK_IN), 1L);
        eq("check-in in flight: no redeem", sent(RemoteSignin.REDEEM), 0L);
        eq("check-in in flight: no cookie installed", j2.installed.size(), before);
        eq("check-in in flight: jar unchanged", j2.byUrl.get(origin + "/"), "sessionid=pre");
        eq("check-in in flight: credential kept", r2.enrolledFor(url), true);
        // Its CSRF token wasn't kept either: the next page's redemption checks in again.
        int g2b = b2.offer(url, url);
        seen.clear();
        eq("next page redeems", r2.redeem(url, grant, () -> b2.alive(g2b)), "{\"ok\":true,\"name\":\"Stefan\",\"reason\":\"stay\"}");
        eq("next page checked in first", sent(RemoteSignin.CHECK_IN), 1L);
        eq("next page signed in", j2.byUrl.get(origin + "/"), "sessionid=signed");

        // Redemption's retry check-in (after a 403): the page goes while the hub answers it.
        r2.checkIn(url);                                   // a CSRF token in hand: redeem posts first
        replies.put(RemoteSignin.REDEEM, new Object[]{403, "{\"ok\":false,\"error\":\"csrf\"}", null});
        replies.put(RemoteSignin.CHECK_IN, new Object[]{200, "{\"ok\":true,\"csrf\":\"" + "m".repeat(64) + "\"}",
                "sessionid=c2; HttpOnly; Path=/"});
        b2.pageStarted();
        int g3 = b2.offer(url, url);
        eq("retry: fresh document", g3 >= 0, true);
        seen.clear();
        before = j2.installed.size();
        eq("retry check-in in flight", r2.redeem(url, grant, navigatesAfter(b2, g3, RemoteSignin.CHECK_IN, 1)), gone);
        eq("retry: one redeem, one check-in", sent(RemoteSignin.REDEEM) + "/" + sent(RemoteSignin.CHECK_IN), "1/1");
        eq("retry: no cookie installed", j2.installed.size(), before);
        eq("retry: no c2 cookie", "sessionid=c2".equals(j2.byUrl.get(origin + "/")), false);

        // The page-load check-in: a 401 that arrives after the page went doesn't forget the credential...
        replies.put(RemoteSignin.CHECK_IN, new Object[]{401, "{\"ok\":false}", null});
        int g4 = b2.offer(url, url);
        seen.clear();
        RemoteSignin.CheckIn c4 = r2.checkIn(url, navigatesAfter(b2, g4, RemoteSignin.CHECK_IN, 1));
        eq("load check-in in flight", c4.fenced + "/" + c4.forgotten, "true/false");
        eq("load check-in in flight: credential kept", r2.enrolledFor(url), true);
        // ...and the next page's own check-in does.
        int g5 = b2.offer(url, url);
        RemoteSignin.CheckIn c5 = r2.checkIn(url, () -> b2.alive(g5));
        eq("next load check-in forgets", c5.forgotten, true);
        eq("next load: not set up", r2.enrolledFor(url), false);

        replies.put(RemoteSignin.CHECK_IN, new Object[]{200, "{\"ok\":true,\"csrf\":\"" + "k".repeat(64) + "\"}",
                "sessionid=s1; HttpOnly; Path=/"});
        replies.put(RemoteSignin.REDEEM, new Object[]{200, "{\"ok\":true,\"name\":\"Stefan\",\"reason\":\"stay\"}",
                "sessionid=signed; HttpOnly; Path=/"});
    }

    static String read(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void eq(String what, Object got, Object want) {
        if (got == null ? want != null : !got.equals(want)) {
            System.err.println("FAIL " + what + ": got " + got + ", want " + want);
            System.exit(1);
        }
        passed++;
    }
}
