package android.util;

import java.util.ArrayList;
import java.util.List;

/**
 * Test-only stand-in for android.util.Log (never packaged: build.sh compiles test/ only into
 * out/test). Records what DebugLog sends to logcat so a test can check that sink's text too.
 */
public final class Log {
    public static final List<String> lines = new ArrayList<>();

    private Log() { }

    private static synchronized int put(String level, String tag, String msg) {
        lines.add(level + "/" + tag + ": " + msg);
        return 0;
    }

    public static int i(String tag, String msg) { return put("I", tag, msg); }
    public static int w(String tag, String msg) { return put("W", tag, msg); }
    public static int e(String tag, String msg) { return put("E", tag, msg); }
    public static int d(String tag, String msg) { return put("D", tag, msg); }

    public static synchronized List<String> snapshot() { return new ArrayList<>(lines); }
    public static synchronized void clear() { lines.clear(); }
}
