package com.blackdiamondlodge.display;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Plain-JVM tests (no JUnit); run by build.sh. The display never shows a secret-looking query
 * value (bdh-app-voice#47): the class of names, not only {@code screen}. The vectors are
 * test/fixtures/logredact_vectors.json, shared with bdh-sdk and the hub MCP.
 */
public final class LogRedactTest {
    private static int passed;
    private static final String FAKE = "Zm9vYmFyLmZha2UtdmFsdWU6ODAwMA";
    private static final String M = LogRedact.MARK;

    static final String VECTORS = "test/fixtures/logredact_vectors.json";

    public static void main(String[] args) throws Exception {
        // The shared vectors: a byte copy of bdh-sdk's bdh_sdk/testing/logredact_vectors.json.
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) new Json(read(new File(VECTORS))).value();
        eq("fixture fake", data.get("fake"), FAKE);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> cases = (List<Map<String, Object>>) data.get("cases");
        eq("fixture size", cases.size() >= 30, true);
        for (Map<String, Object> c : cases) {
            String in = fill((String) c.get("in")), out = fill((String) c.get("out"));
            eq("redact " + c.get("name"), LogRedact.redact(in), out);
            eq("idempotent " + c.get("name"), LogRedact.redact(out), out);
            eq("no fake " + c.get("name"), out.contains(FAKE), false);
        }
        eq("null", LogRedact.redact((String) null), null);
        for (String n : new String[] {"screen", "id_token", "%73creen", "Client-Secret", "api_key", "apiKey",
                "X-Amz-Signature", "api%255Fkey", "sessionId", "%74oken"}) {
            eq("secret " + n, LogRedact.secretName(n), true);
        }
        for (String n : new String[] {"display", "signal", "pinned", "keyboard", "author", "screens_page",
                "zip_code", "X-Amz-Date", "authority", "a+b"}) {
            eq("benign " + n, LogRedact.secretName(n), false);
        }
        eq("unquote keeps +", LogRedact.unquote("a+b%2Bc%zz%e2%82%ac"), "a+b+c%zz\u20ac");
        String plain = "intent lights.on took 120 ms ? not a query";
        eq("cheap path", LogRedact.redact(plain) == plain, true);
        // /status as JSON (org.json leaves ? & = alone)
        String status = "{\"listen\":{\"state\":\"listening ws://h:9110/voice/api/listen?display=x&v=1.22&screen=" + FAKE + "\"}}";
        String clean = new String(LogRedact.redact(status.getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8);
        eq("status json", clean, "{\"listen\":{\"state\":\"listening ws://h:9110/voice/api/listen?display=x&v=1.22&screen=" + M + "\"}}");
        eq("text types", LogRedact.isText("text/plain; charset=utf-8") && LogRedact.isText("application/json; charset=utf-8")
                && !LogRedact.isText("image/jpeg"), true);

        // The persisted files: scrubbed on every start, before anything serves them. No marker
        // is trusted, so a file restored or written by an older build after a start is scrubbed
        // again on the next one.
        File dir = Files.createTempDirectory("logredact").toFile();
        File log = new File(dir, "bdh.log"), old = new File(dir, "bdh.log.1");
        write(log, "2026-12-16 I listen: listening ws://h:9110/voice/api/listen?display=x&v=1.21&screen=" + FAKE + "\nkept line\n");
        write(old, "2026-12-15 I listen: connecting ws://h:9110/voice/api/listen?display=x&v=1.21&screen=" + FAKE + "\n");
        eq("scrub", LogRedact.scrubAll(log, old), true);
        eq("scrubbed current", read(log).contains(FAKE), false);
        eq("scrubbed previous", read(old).contains(FAKE), false);
        eq("kept text", read(log).contains("screen=" + M + "\nkept line\n"), true);
        eq("no marker written", dir.list().length, 2);
        eq("no temp left", new File(dir, "bdh.log.scrub").exists(), false);
        write(log, "2026-12-17 I listen: listening ws://h/voice/api/listen?screen=" + FAKE + "\n");  // after a downgrade
        write(old, "restored /x?sig=" + FAKE + "\n");
        eq("every start", LogRedact.scrubAll(log, old), true);
        eq("rescrubbed current", read(log), "2026-12-17 I listen: listening ws://h/voice/api/listen?screen=" + M + "\n");
        eq("rescrubbed previous", read(old), "restored /x?sig=" + M + "\n");
        eq("absent files", LogRedact.scrubAll(new File(dir, "none"), new File(dir, "none.1")), true);

        // Fail closed: a file that can be neither rewritten nor deleted is reported.
        File stuck = new File(dir, "stuck");
        stuck.mkdir();
        write(new File(stuck, "child"), "x");
        eq("withheld when stuck", LogRedact.scrubAll(log, stuck), false);
        // ...and an unreadable one is deleted rather than left
        File bad = new File(dir, "bad");
        bad.mkdir();
        eq("deleted when unreadable", LogRedact.scrubAll(bad) && !bad.exists(), true);

        // /logs/file: a byte tail that starts mid-line drops that partial line, so a cut name
        // ("een=" of "screen=") can't carry its value out.
        File t = new File(dir, "tail.log");
        String first = "2026-12-17 I listen: listening ws://h/voice/api/listen?display=x&screen=" + FAKE;
        String second = "2026-12-17 I next line\n";
        write(t, first + "\n" + second);
        String cut = "een=" + FAKE + "\n" + second;  // the tail starts inside "screen"
        String got = new String(LogRedact.tail(t, cut.getBytes(StandardCharsets.UTF_8).length), StandardCharsets.UTF_8);
        eq("cut name dropped", got, second);
        eq("partial line value gone", got.contains(FAKE), false);
        int whole = (first + "\n" + second).getBytes(StandardCharsets.UTF_8).length;
        eq("whole file", new String(LogRedact.tail(t, whole), StandardCharsets.UTF_8),
                first.replace(FAKE, M) + "\n" + second);
        eq("more than the file", new String(LogRedact.tail(t, whole + 100), StandardCharsets.UTF_8),
                first.replace(FAKE, M) + "\n" + second);
        eq("tail on a line boundary", new String(LogRedact.tail(t, second.length()), StandardCharsets.UTF_8), second);
        eq("one long cut line", LogRedact.tail(t, 10).length, 0);
        eq("absent tail", LogRedact.tail(new File(dir, "none"), 100).length, 0);
        // an unredacted line in the file is redacted on the way out, too
        write(t, "x\n/x?api_key=" + FAKE + "\n");
        eq("tail redacts", new String(LogRedact.tail(t, 100), StandardCharsets.UTF_8), "x\n/x?api_key=" + M + "\n");
        // The two-file tail is one contiguous run: older lines only when the current file fits whole.
        File older = new File(dir, "two.log.1"), current = new File(dir, "two.log");
        write(older, "o1\no2 /x?token=" + FAKE + "\n");
        write(current, "c1 partial-start\nc2\n");
        int curLen = (int) current.length();
        eq("cut current, no older", new String(LogRedact.tail(curLen - 3, older, current), StandardCharsets.UTF_8), "c2\n");
        int oldLen = (int) older.length();
        eq("whole current, older from a line start", new String(LogRedact.tail(curLen + oldLen - 3, older, current),
                StandardCharsets.UTF_8), "o2 /x?token=" + M + "\nc1 partial-start\nc2\n");
        eq("whole current, older cut", new String(LogRedact.tail(curLen + oldLen - 4, older, current),
                StandardCharsets.UTF_8), "c1 partial-start\nc2\n");
        eq("exact current", new String(LogRedact.tail(curLen, older, current), StandardCharsets.UTF_8), "c1 partial-start\nc2\n");
        eq("no current", new String(LogRedact.tail(100, older, new File(dir, "none")), StandardCharsets.UTF_8),
                "o1\no2 /x?token=" + M + "\n");
        System.out.println("LogRedactTest: " + passed + " passed");
    }

    private static void write(File f, String s) throws Exception {
        Files.write(f.toPath(), s.getBytes(StandardCharsets.UTF_8));
    }

    private static String read(File f) throws Exception {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    private static String fill(String s) {
        return s.replace("{F}", FAKE).replace("{M}", M);
    }

    /** Just enough JSON for the fixture: objects, arrays, strings, numbers, true/false/null. */
    static final class Json {
        private final String s;
        private int i;

        Json(String s) { this.s = s; }

        Object value() {
            ws();
            char c = s.charAt(i);
            if (c == '{') {
                Map<String, Object> m = new LinkedHashMap<>();
                i++;
                ws();
                if (s.charAt(i) == '}') { i++; return m; }
                while (true) {
                    ws();
                    String k = str();
                    ws();
                    expect(':');
                    m.put(k, value());
                    ws();
                    if (s.charAt(i) == ',') { i++; continue; }
                    expect('}');
                    return m;
                }
            }
            if (c == '[') {
                List<Object> l = new ArrayList<>();
                i++;
                ws();
                if (s.charAt(i) == ']') { i++; return l; }
                while (true) {
                    l.add(value());
                    ws();
                    if (s.charAt(i) == ',') { i++; continue; }
                    expect(']');
                    return l;
                }
            }
            if (c == '"') return str();
            if (s.startsWith("true", i)) { i += 4; return Boolean.TRUE; }
            if (s.startsWith("false", i)) { i += 5; return Boolean.FALSE; }
            if (s.startsWith("null", i)) { i += 4; return null; }
            int j = i;
            while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
            if (j == i) throw new IllegalArgumentException("bad JSON at " + j);
            return Double.valueOf(s.substring(j, i));
        }

        private String str() {
            expect('"');
            StringBuilder b = new StringBuilder();
            while (true) {
                char c = s.charAt(i++);
                if (c == '"') return b.toString();
                if (c != '\\') { b.append(c); continue; }
                char e = s.charAt(i++);
                switch (e) {
                    case 'n': b.append('\n'); break;
                    case 't': b.append('\t'); break;
                    case 'r': b.append('\r'); break;
                    case 'b': b.append('\b'); break;
                    case 'f': b.append('\f'); break;
                    case 'u': b.append((char) Integer.parseInt(s.substring(i, i + 4), 16)); i += 4; break;
                    default: b.append(e); // " \ /
                }
            }
        }

        private void ws() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        }

        private void expect(char c) {
            if (s.charAt(i) != c) throw new IllegalArgumentException("expected " + c + " at " + i);
            i++;
        }
    }

    private static void eq(String what, Object got, Object want) {
        if (got == null ? want != null : !got.equals(want)) {
            System.err.println("FAIL " + what + ": got <" + got + "> want <" + want + ">");
            System.exit(1);
        }
        passed++;
    }
}
