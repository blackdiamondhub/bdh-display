package com.blackdiamondlodge.display;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * Plain-JVM tests (no JUnit); run by build.sh. Exits non-zero on the first failure.
 *
 * <p>1.24 (hub #597): a speech clip that fails to load must not put its signed URL in any log.
 * These drive DebugLog's real entry points (the ones MainActivity's WebView callbacks call) and
 * check the text each sink actually got: logcat (the android.util.Log test stub), the ring buffer
 * the debug server serves, and the file on disk. Checking a helper's return value isn't enough:
 * 1.24's first cut redacted the HTTP-error path but logged the console message raw.
 */
public final class DebugLogTest {
    private static int passed;

    private static final String KEY = "3f9a1c0be47d22a8c6d19e05b7f4a3c2d8e1f6a0b9c47d3e2f1a0b9c8d7e6f50";
    private static final String QUERY = "exp=1767225600&sig=Zq3xY_secretSIGvalue-9";
    private static final String CLIP = "http://192.168.1.179:8000/speech/clip/" + KEY + ".mp3?" + QUERY;
    private static final String REL = "/speech/clip/" + KEY + ".mp3?" + QUERY;
    /** What a log line may show of the clip. */
    private static final String SHOWN = "/speech/clip/" + KEY.substring(0, 12) + "...";
    /** None of these may appear in any sink. */
    private static final String[] SECRET = {
        "sig=Zq3", "secretSIGvalue", "exp=", "1767225600", KEY.substring(0, 13), ".mp3?", QUERY,
    };

    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("dlog").toFile();
        DebugLog.init(dir);

        // The failed-media cases, through the same calls MainActivity makes.
        // 1. Chromium's console error for a failed <audio>/fetch (message and source both carry it).
        DebugLog.console("E", "error", "GET " + CLIP + " 404 (Not Found)", CLIP, 0);
        // 2. The page's own error, with the relative path the hub sends.
        DebugLog.console("W", "warning", "speaker: play failed NotSupportedError " + REL, "http://192.168.1.179:8000/static/hub/speaker.js?v=7", 41);
        // 3. WebViewClient.onReceivedHttpError and onReceivedError for the sub-resource.
        DebugLog.httpError(404, "GET", CLIP, false);
        DebugLog.netError(-6, "net::ERR_CONNECTION_REFUSED", CLIP);
        // 4. Any other line that happens to carry one (an exception text, a navigation).
        DebugLog.w("player: java.io.IOException: " + CLIP + " (gone)");
        DebugLog.i("page started " + LogRedact.url(CLIP));
        // 5. A non-clip console source with a secret query: path only, and redact() still applies.
        DebugLog.console("I", "log", "ok token=abc123secret", "http://hub:8000/apps/x/?token=abc123secret#k=1", 3);

        List<String> ring = DebugLog.recent(50);
        String file = new String(Files.readAllBytes(new File(dir, "bdh.log").toPath()), StandardCharsets.UTF_8);
        List<String> logcat = android.util.Log.snapshot();

        eq("ring has every line", ring.size() >= 7, true);
        for (String sink : new String[]{"ring", "file", "logcat"}) {
            String text = "ring".equals(sink) ? String.join("\n", ring)
                    : "file".equals(sink) ? file : String.join("\n", logcat);
            for (String s : SECRET) noneOf(sink, text, s);
            noneOf(sink, text, "abc123secret");
            noneOf(sink, text, "?v=7");          // a console source is logged as a path
            noneOf(sink, text, "#k=1");
            has(sink, text, "js error: GET http://192.168.1.179:8000" + SHOWN + " 404 (Not Found) @http://192.168.1.179:8000" + SHOWN + ":0");
            has(sink, text, "js warning: speaker: play failed NotSupportedError " + SHOWN + " @http://192.168.1.179:8000/static/hub/speaker.js:41");
            has(sink, text, "http 404 GET http://192.168.1.179:8000" + SHOWN);
            has(sink, text, "net error -6 net::ERR_CONNECTION_REFUSED http://192.168.1.179:8000" + SHOWN);
            has(sink, text, "player: java.io.IOException: http://192.168.1.179:8000" + SHOWN + " (gone)");
            has(sink, text, "page started http://192.168.1.179:8000" + SHOWN);
            has(sink, text, "js log: ok token=[redacted] @http://hub:8000/apps/x/:3");
        }

        // The line formatter on its own: short keys, a key with no extension, several clips in one line.
        eq("short key", LogRedact.line("/speech/clip/abc.mp3?sig=x"), "/speech/clip/abc...");
        eq("bare key", LogRedact.line("/speech/clip/" + KEY), "/speech/clip/" + KEY.substring(0, 12) + "...");
        eq("two clips", LogRedact.line("a " + REL + " b " + REL),
                "a " + SHOWN + " b " + SHOWN);
        eq("quoted", LogRedact.line("src=\"" + REL + "\" ok"), "src=\"" + SHOWN + "\" ok");
        eq("no clip", LogRedact.line("plain line"), "plain line");
        eq("idempotent", LogRedact.line(LogRedact.line(CLIP)), LogRedact.line(CLIP));

        System.out.println("DebugLogTest: " + passed + " passed");
    }

    private static void noneOf(String sink, String text, String needle) {
        if (text.contains(needle)) {
            List<String> hits = new ArrayList<>();
            for (String l : text.split("\n")) if (l.contains(needle)) hits.add(l);
            throw new AssertionError(sink + " leaks '" + needle + "': " + hits);
        }
        passed++;
    }

    private static void has(String sink, String text, String needle) {
        if (!text.contains(needle)) throw new AssertionError(sink + " lacks '" + needle + "':\n" + text);
        passed++;
    }

    private static void eq(String what, Object got, Object want) {
        if (want == null ? got != null : !want.equals(got)) {
            throw new AssertionError(what + ": got " + got + ", want " + want);
        }
        passed++;
    }
}
