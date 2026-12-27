package com.blackdiamondlodge.display;

import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Thread-safe ring buffer of log lines, mirrored to a rotating file so history survives restarts. */
final class DebugLog {
    private static final String TAG = "BDHDisplay";
    private static final int MAX_LINES = 3000;
    private static final long MAX_FILE_BYTES = 2L * 1024 * 1024;

    static final class Entry {
        final long seq;
        final String line;
        Entry(long seq, String line) { this.seq = seq; this.line = line; }
    }

    private static final ArrayDeque<Entry> buf = new ArrayDeque<>();
    private static final SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US);
    private static File file, oldFile;
    private static OutputStream out;
    private static long seq;
    private static String lastMsg;
    private static int repeats;
    /** The persisted files may hold unredacted lines from before 1.22: never serve or extend them. */
    private static boolean fileWithheld;

    private DebugLog() { }

    /**
     * Opens the persisted log. Lines written before 1.22 (or by a downgraded build) may hold
     * the listen URL's screen id, so both files are scrubbed (or deleted) on every start,
     * before the debug server starts. If neither works, the files are withheld (fail closed).
     */
    static synchronized void init(File dir) {
        file = new File(dir, "bdh.log");
        oldFile = new File(dir, "bdh.log.1");
        new File(dir, "bdh.log.redacted-1").delete();  // an earlier 1.22 build's marker; not trusted
        if (!LogRedact.scrubAll(file, oldFile)) {
            fileWithheld = true;
            out = null;
            Log.w(TAG, "log files could not be scrubbed or deleted; withheld");
            return;
        }
        openFile();
    }

    static synchronized boolean fileWithheld() { return fileWithheld; }

    static void i(String m) { add("I", m); }
    static void w(String m) { add("W", m); }
    static void e(String m) { add("E", m); }

    // The WebView's log paths (1.24, hub #597). MainActivity calls these and nothing else, so the
    // JVM test (DebugLogTest) drives the same code a failed speech clip request takes.

    /** WebChromeClient.onConsoleMessage. */
    static void console(String lvl, String level, String message, String sourceId, int lineNumber) {
        add(lvl, LogRedact.console(level, message, sourceId, lineNumber));
    }

    /** WebViewClient.onReceivedHttpError. */
    static void httpError(int status, String method, String url, boolean mainFrame) {
        w(LogRedact.httpError(status, method, url, mainFrame));
    }

    /** WebViewClient.onReceivedError for a sub-resource. */
    static void netError(int code, CharSequence description, String url) {
        w(LogRedact.netError(code, description, url));
    }

    /** Test hook: forget the ring buffer and the repeat state (the file stays as it is). */
    static synchronized void resetForTest() {
        buf.clear();
        lastMsg = null;
        repeats = 0;
    }

    static synchronized void add(String level, String m) {
        // Every sink (logcat, the ring buffer, the file) gets the redacted line only.
        m = LogRedact.line(m);
        String key = level + m;
        if (key.equals(lastMsg)) { repeats++; return; }
        if (repeats > 0) append("I", "(previous message repeated " + repeats + " more times)");
        lastMsg = key;
        repeats = 0;
        append(level, m);
    }

    private static void append(String level, String m) {
        if ("E".equals(level)) Log.e(TAG, m); else if ("W".equals(level)) Log.w(TAG, m); else Log.i(TAG, m);
        String line = fmt.format(new Date()) + " " + level + " " + m;
        buf.addLast(new Entry(++seq, line));
        while (buf.size() > MAX_LINES) buf.removeFirst();
        if (out == null) return;
        try {
            out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            if (file.length() > MAX_FILE_BYTES) {
                out.close();
                oldFile.delete();
                file.renameTo(oldFile);
                openFile();
            }
        } catch (IOException ex) {
            out = null;
            Log.w(TAG, "log file write failed: " + ex);
        }
    }

    private static void openFile() {
        if (fileWithheld) { out = null; return; }
        try {
            out = new FileOutputStream(file, true);
        } catch (IOException ex) {
            out = null;
            Log.w(TAG, "log file open failed: " + ex);
        }
    }

    static synchronized long lastSeq() { return seq; }

    /** Lines with seq &gt; since, newest last, at most n. */
    static synchronized List<Entry> since(long since, int n) {
        List<Entry> r = new ArrayList<>();
        for (Entry e : buf) if (e.seq > since) r.add(e);
        return r.size() > n ? new ArrayList<>(r.subList(r.size() - n, r.size())) : r;
    }

    /** Newest-first lines for the on-screen dialog. */
    static synchronized List<String> recent(int n) {
        List<String> r = new ArrayList<>();
        java.util.Iterator<Entry> it = buf.descendingIterator();
        while (it.hasNext() && r.size() < n) r.add(it.next().line);
        return r;
    }

    /** The last {@code bytes} of the persisted log (previous + current file), including earlier runs. */
    static synchronized byte[] fileTail(int bytes) {
        if (fileWithheld) return "log file withheld: it could not be scrubbed\n".getBytes(StandardCharsets.UTF_8);
        try {
            // Whole, contiguous lines only, redacted: a cut first line could hide a name.
            return LogRedact.tail(bytes, oldFile, file);
        } catch (IOException ex) {
            return ("read failed: " + ex).getBytes(StandardCharsets.UTF_8);
        }
    }
}
