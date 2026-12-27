package com.blackdiamondlodge.display;

/** Plain-JVM tests for WallBridge: which document may use the sign-in port, and what it may send. */
public class WallBridgeTest {
    static int passed;

    public static void main(String[] args) {
        String hub = "http://192.168.1.179:8000/";
        String grant = "AbCdEfGhIjKlMnOpQrStUvWxYz012345";
        String csrf = "csrfTOKENcsrfTOKEN1234";

        // Only a top-frame page on the hub origin is offered a port, once per document.
        WallBridge b = new WallBridge();
        int g1 = b.pageStarted();
        eq("app port page not offered", b.offer(hub, "http://192.168.1.179:9100/cameras/"), -1);
        eq("other host not offered", b.offer(hub, "http://192.168.1.180:8000/"), -1);
        eq("other scheme not offered", b.offer(hub, "https://192.168.1.179:8000/"), -1);
        eq("about:blank not offered", b.offer(hub, "about:blank"), -1);
        eq("hub page offered", b.offer(hub, "http://192.168.1.179:8000/settings/wall-screens/"), g1);
        eq("second finish not offered again", b.offer(hub, "http://192.168.1.179:8000/"), -1);
        eq("current", b.current(g1, hub, "http://192.168.1.179:8000/settings/"), true);
        // The top frame went somewhere else without a new page start (shouldn't happen): not current.
        eq("top frame elsewhere", b.current(g1, hub, "http://evil.example/"), false);
        eq("no url", b.current(g1, hub, null), false);

        // A replaced document: the old port is dead, even before the new one is offered.
        int g2 = b.pageStarted();
        eq("old port dead after page start", b.current(g1, hub, "http://192.168.1.179:8000/"), false);
        eq("new page not current until offered", b.current(g2, hub, "http://192.168.1.179:8000/"), false);
        eq("new page offered", b.offer(hub, "http://192.168.1.179:8000/"), g2);
        eq("new port current", b.current(g2, hub, "http://192.168.1.179:8000/"), true);
        eq("old port still dead", b.current(g1, hub, "http://192.168.1.179:8000/"), false);
        // A non-hub document in between: nothing is current.
        int g3 = b.pageStarted();
        eq("non-hub page", b.offer(hub, "http://example.com/"), -1);
        eq("nothing current on it", b.current(g3, hub, "http://example.com/"), false);
        eq("never negative", b.current(-1, hub, "http://192.168.1.179:8000/"), false);
        // The worker's fence: alive only while the document it was queued for is showing.
        int g4 = b.pageStarted();
        eq("alive before offer", b.alive(g4), false);
        eq("offered", b.offer(hub, "http://192.168.1.179:8000/"), g4);
        eq("alive", b.alive(g4), true);
        eq("old generation not alive", b.alive(g2), false);
        b.pageStarted();
        eq("dead after the next page start", b.alive(g4), false);
        eq("alive never negative", b.alive(-1), false);

        // Messages: the two requests, checked; nothing else; no destination field is ever read.
        WallBridge.Msg m = WallBridge.parse("{\"t\":\"redeem\",\"grant\":\"" + grant + "\"}");
        eq("redeem", m != null && m.type.equals("redeem") && m.grant.equals(grant), true);
        m = WallBridge.parse("{\"t\":\"enrol\",\"code\":\"" + grant + "\",\"csrf\":\"" + csrf + "\"}");
        eq("enrol", m != null && m.type.equals("enrol") && m.code.equals(grant) && m.csrf.equals(csrf), true);
        eq("short grant", WallBridge.parse("{\"t\":\"redeem\",\"grant\":\"abc\"}"), null);
        eq("grant with junk", WallBridge.parse("{\"t\":\"redeem\",\"grant\":\"" + grant + "';x\"}"), null);
        eq("enrol without csrf", WallBridge.parse("{\"t\":\"enrol\",\"code\":\"" + grant + "\"}"), null);
        eq("unknown type", WallBridge.parse("{\"t\":\"post\",\"url\":\"http://evil/\",\"grant\":\"" + grant + "\"}"), null);
        eq("not json", WallBridge.parse(grant), null);
        eq("null", WallBridge.parse(null), null);
        StringBuilder big = new StringBuilder("{\"t\":\"redeem\",\"grant\":\"" + grant + "\",\"x\":\"");
        while (big.length() < 2000) big.append('a');
        eq("too long", WallBridge.parse(big.append("\"}").toString()), null);
        // Extra fields (a "url", a "hub") change nothing: the hub is always the app's own.
        m = WallBridge.parse("{\"t\":\"redeem\",\"hub\":\"http://evil/\",\"grant\":\"" + grant + "\"}");
        eq("extra fields ignored", m != null && m.grant.equals(grant), true);

        eq("hello", WallBridge.hello(true), "{\"t\":\"hello\",\"enrolled\":true}");
        eq("reply redeem", WallBridge.reply("redeem", "{\"ok\":true}"), "{\"t\":\"result\",\"r\":{\"ok\":true}}");
        eq("reply enrol", WallBridge.reply("enrol", "{\"ok\":false}"), "{\"t\":\"enrolled\",\"r\":{\"ok\":false}}");

        // 1.24: the speaker ticket goes to the page only if it is ticket-shaped (no escaping needed).
        String ticket = "eyJkIjoiYWJjIiwicyI6IjEyMyJ9:1vXyZa:AbC_dEf-0123456789abcdefghij";
        eq("speaker", WallBridge.speaker(ticket), "{\"t\":\"speaker\",\"ticket\":\"" + ticket + "\"}");
        eq("speaker null", WallBridge.speaker(null), null);
        eq("speaker quote", WallBridge.speaker(ticket + "\"},{\"t\":\"x"), null);
        eq("speaker script", WallBridge.speaker("</script><script>alert(1)</script>aaaaaaaa"), null);
        eq("speaker short", WallBridge.speaker("abc"), null);
        eq("speaker long", WallBridge.speaker("a".repeat(513)), null);
        // A page can't send one back: the port only accepts enrol and redeem.
        eq("speaker not accepted", WallBridge.parse(WallBridge.speaker(ticket)), null);

        System.out.println("WallBridgeTest: " + passed + " passed");
    }

    private static void eq(String what, Object got, Object want) {
        if (want == null ? got != null : !want.equals(got)) {
            throw new AssertionError(what + ": got " + got + ", want " + want);
        }
        passed++;
    }
}
