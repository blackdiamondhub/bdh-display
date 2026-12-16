package com.blackdiamondlodge.display;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Plain-JVM tests (no JUnit); run by build.sh. The display never shows a secret-looking query
 * value (bdh-app-voice#47): the class of names, not only {@code screen}. The vectors match
 * bdh_sdk's tests/test_logredact.py.
 */
public final class LogRedactTest {
    private static int passed;
    private static final String FAKE = "Zm9vYmFyLmZha2UtdmFsdWU6ODAwMA";
    private static final String M = LogRedact.MARK;

    public static void main(String[] args) throws Exception {
        String[][] vectors = {
            {"\"WebSocket /voice/api/listen?display=192.168.1.99&v=1.21&screen=" + FAKE + "\" [accepted]",
             "\"WebSocket /voice/api/listen?display=192.168.1.99&v=1.21&screen=" + M + "\" [accepted]"},
            {"listening ws://192.168.1.10:9110/voice/api/listen?display=192.168.1.99&v=1.21&screen=AbC%3A9_z.-q",
             "listening ws://192.168.1.10:9110/voice/api/listen?display=192.168.1.99&v=1.21&screen=" + M},
            {"/x?sig=" + FAKE + "&code=" + FAKE + "&pin=1234&otp=987654", "/x?sig=" + M + "&code=" + M + "&pin=" + M + "&otp=" + M},
            {"/x?session=" + FAKE + ";ticket=" + FAKE, "/x?session=" + M + ";ticket=" + M},
            {"/x?pwd=" + FAKE + "&jwt=" + FAKE, "/x?pwd=" + M + "&jwt=" + M},
            {"/x?token=" + FAKE, "/x?token=" + M},
            {"/x?access_token=" + FAKE + "&a=1", "/x?access_token=" + M + "&a=1"},
            {"/x?api_key=" + FAKE, "/x?api_key=" + M},
            {"/x?apiKey=" + FAKE, "/x?apiKey=" + M},
            {"/x?X-Amz-Signature=" + FAKE + "&X-Amz-Date=20261216", "/x?X-Amz-Signature=" + M + "&X-Amz-Date=20261216"},
            {"/x?client_secret=" + FAKE, "/x?client_secret=" + M},
            {"/x?Password=" + FAKE + "&passwd=" + FAKE, "/x?Password=" + M + "&passwd=" + M},
            {"/x?credential=" + FAKE + "&auth=" + FAKE + "&hmac=" + FAKE, "/x?credential=" + M + "&auth=" + M + "&hmac=" + M},
            {"/x?SCREEN=" + FAKE, "/x?SCREEN=" + M},
            {"/x?%74oken=" + FAKE, "/x?%74oken=" + M},
            {"/login?next=%2Fcb%3Ftoken%3D" + FAKE + "%26x%3D1", "/login?next=%2Fcb%3Ftoken%3D" + M + "%26x%3D1"},
            {"/login?next=%2Fcb%3Fa%3D1%26sig%3D" + FAKE, "/login?next=%2Fcb%3Fa%3D1%26sig%3D" + M},
            {"/login?next=%2fcb%3ftoken%3d" + FAKE, "/login?next=%2fcb%3ftoken%3d" + M},
            {"/x?token=" + FAKE + "#frag", "/x?token=" + M + "#frag"},
            {"GET /x?token=" + FAKE + " HTTP/1.1", "GET /x?token=" + M + " HTTP/1.1"},
            {"url='/x?token=" + FAKE + "'", "url='/x?token=" + M + "'"},
            {"<a href=\"/x?token=" + FAKE + "\">", "<a href=\"/x?token=" + M + "\">"},
            {"/voice/api/listen?display=192.168.1.99&v=1.21", "/voice/api/listen?display=192.168.1.99&v=1.21"},
            {"/x?token=&a=1", "/x?token=&a=1"},
            {"/x?page=2&sort=name", "/x?page=2&sort=name"},
            {"token=abc without a separator", "token=abc without a separator"},
            {"plain text", "plain text"},
            {"", ""},
        };
        for (String[] v : vectors) {
            eq("redact " + v[0], LogRedact.redact(v[0]), v[1]);
            eq("idempotent " + v[0], LogRedact.redact(v[1]), v[1]);
        }
        eq("null", LogRedact.redact((String) null), null);
        eq("names", LogRedact.secretName("id_token") && LogRedact.secretName("%73creen")
                && LogRedact.secretName("Client-Secret") && !LogRedact.secretName("display")
                && !LogRedact.secretName("signal") && !LogRedact.secretName("pinned"), true);

        // /status as JSON (org.json leaves ? & = alone)
        String status = "{\"listen\":{\"state\":\"listening ws://h:9110/voice/api/listen?display=x&v=1.22&screen=" + FAKE + "\"}}";
        String clean = new String(LogRedact.redact(status.getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8);
        eq("status json", clean, "{\"listen\":{\"state\":\"listening ws://h:9110/voice/api/listen?display=x&v=1.22&screen=" + M + "\"}}");
        eq("text types", LogRedact.isText("text/plain; charset=utf-8") && LogRedact.isText("application/json; charset=utf-8")
                && !LogRedact.isText("image/jpeg"), true);

        // The persisted files from before 1.22: scrubbed once, before anything serves them.
        File dir = Files.createTempDirectory("logredact").toFile();
        File log = new File(dir, "bdh.log"), old = new File(dir, "bdh.log.1"), marker = new File(dir, "bdh.log.redacted-1");
        write(log, "2026-12-16 I listen: listening ws://h:9110/voice/api/listen?display=x&v=1.21&screen=" + FAKE + "\nkept line\n");
        write(old, "2026-12-15 I listen: connecting ws://h:9110/voice/api/listen?display=x&v=1.21&screen=" + FAKE + "\n");
        eq("scrub", LogRedact.scrubOnce(marker, log, old), true);
        eq("scrubbed current", read(log).contains(FAKE), false);
        eq("scrubbed previous", read(old).contains(FAKE), false);
        eq("kept text", read(log).contains("screen=" + M + "\nkept line\n"), true);
        eq("marker", marker.exists(), true);
        eq("no temp left", new File(dir, "bdh.log.scrub").exists(), false);
        write(log, "after " + FAKE + "\n");  // a later line (already redacted by DebugLog) isn't rescanned
        eq("once", LogRedact.scrubOnce(marker, log, old) && read(log).startsWith("after "), true);
        eq("absent files", LogRedact.scrubOnce(new File(dir, "m2"), new File(dir, "none"), new File(dir, "none.1")), true);

        // Fail closed: a file that can be neither rewritten nor deleted is reported.
        File stuck = new File(dir, "stuck");
        stuck.mkdir();
        write(new File(stuck, "child"), "x");
        File m3 = new File(dir, "m3");
        eq("withheld when stuck", LogRedact.scrubOnce(m3, stuck), false);
        eq("no marker when stuck", m3.exists(), false);
        // ...and an unreadable one is deleted rather than left
        File bad = new File(dir, "bad");
        bad.mkdir();
        eq("deleted when unreadable", LogRedact.scrubOnce(new File(dir, "m4"), bad) && !bad.exists(), true);

        System.out.println("LogRedactTest: " + passed + " passed");
    }

    private static void write(File f, String s) throws Exception {
        Files.write(f.toPath(), s.getBytes(StandardCharsets.UTF_8));
    }

    private static String read(File f) throws Exception {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    private static void eq(String what, Object got, Object want) {
        if (got == null ? want != null : !got.equals(want)) {
            System.err.println("FAIL " + what + ": got <" + got + "> want <" + want + ">");
            System.exit(1);
        }
        passed++;
    }
}
