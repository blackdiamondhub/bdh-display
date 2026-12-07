package com.blackdiamondlodge.display;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the graphics-driver fault lines in this app's own logcat (no READ_LOGS: an app sees only its
 * own uid). Input is {@code logcat -d -v threadtime -v epoch -v uid}, for example
 * {@code 1796600000.884 10045: 8968  9038 W Adreno-GSL: <gsl_ldd_control:548>: ioctl ... errno 71}.
 *
 * <p>Provenance: a line counts only if its tag is on the allowlist below at that priority or higher,
 * its pid is the one being scanned (and its uid ours), and its text matches that tag's kind pattern.
 * Tags written by the page or by this app ({@code chromium}, {@code cr_*}, {@code Console},
 * {@code BDHDisplay}, ...) never count, whatever they say: page script must not be able to fake or
 * hide a fault. A tombstone ({@code DEBUG} F, written by crash_dump for our uid) counts only when its
 * header names the scanned pid and either the crashed thread is a GPU thread or a backtrace frame is in
 * the vendor EGL/GLES driver.
 *
 * <p>Rereads: the cursor is (time, pid, tag, message hash) with a {@link #OVERLAP_MS} overlap and the
 * last {@link #KEEP} keys, so a line read twice (overlapping {@code -T} windows) counts once.
 */
final class FaultScanner {
    static final String EGL_SWAP = "egl_swap", SF_DIED = "sf_died", GSL_PROTO = "gsl_proto",
            GPU_THREAD_CRASH = "gpu_thread_crash";
    static final long OVERLAP_MS = 5_000;
    static final int KEEP = 512;

    /** epoch "sec.mmm", uid (number or name, then ':'), pid, tid, priority, tag, message. */
    static final Pattern LINE = Pattern.compile(
            "^\\s*(\\d{9,11})\\.(\\d{3})\\s+(\\S+?):\\s*(\\d+)\\s+(\\d+)\\s+([VDIWEF])\\s(.*?)\\s*: (.*)$");

    private static final String PRIO = "VDIWEF";

    /** tag -> {minimum priority, kind, pattern}. */
    private static final Map<String, Object[]> RULES = new HashMap<>();

    static {
        RULES.put("Adreno-GSL", new Object[]{'W', GSL_PROTO,
                Pattern.compile("ioctl fd \\d+ code 0x[0-9a-fA-F]+ .*failed: errno \\d+")});
        RULES.put("OpenGLRenderer", new Object[]{'W', EGL_SWAP,
                Pattern.compile("swapBuffers encountered EGL error \\d+")});
        RULES.put("libEGL", new Object[]{'E', EGL_SWAP,
                Pattern.compile("eglSwapBuffers\\w*(?:\\(|:| ).*(?:fail|error|EGL_BAD_)", Pattern.CASE_INSENSITIVE)});
        Pattern sf = Pattern.compile("ComposerService remote \\(surfaceflinger\\) died");
        RULES.put("SurfaceComposerClient", new Object[]{'W', SF_DIED, sf});
        RULES.put("ComposerService", new Object[]{'W', SF_DIED, sf});
    }

    private static final Pattern TOMB_HEAD = Pattern.compile(
            "^pid: (\\d+), tid: \\d+, name: (.*?)\\s+>>> com\\.blackdiamondlodge\\.display <<<$");
    private static final Pattern TOMB_FRAME = Pattern.compile(
            "^\\s*#\\d+ pc [0-9a-f]+\\s+/vendor/lib(?:64)?/(?:egl/|libgsl\\.so|libllvm-glnext)");
    /** WebView's in-process GPU thread (Chrome_InProcGpuThread, cut to 15 chars) and hwui's RenderThread. */
    private static final Pattern GPU_THREAD = Pattern.compile("^(?:RenderThread|Chrome_InProcGp.*|hwuiTask\\d*)$");

    /** One parsed logcat line. */
    static final class Line {
        long ms;
        int uid, pid;
        char prio;
        String tag, msg;
    }

    /** What one {@link #scan} found. */
    static final class Batch {
        /** New (not reread) lines of the scanned pid. */
        int lines;
        /** New fault lines and their kinds. */
        int faults;
        final Set<String> kinds = new LinkedHashSet<>();
        /** Whether {@code probe} was among the scanned pid's lines (proves the read works). */
        boolean probeSeen;
    }

    private final int uid;
    private long cursorMs;
    private final Set<String> seen = new HashSet<>();
    private final ArrayDeque<String> order = new ArrayDeque<>();
    /** crash_dump writer pid -> crashed pid, for tombstones still being read. */
    private final Map<Integer, Integer> tombs = new HashMap<>();
    private final Set<Integer> tombsCounted = new HashSet<>();

    FaultScanner(int uid, long startMs) {
        this.uid = uid;
        this.cursorMs = startMs;
    }

    /** The {@code -T} start for the next read: the last line's time minus the overlap. */
    long since() {
        return Math.max(0, cursorMs - OVERLAP_MS);
    }

    static Line parse(String raw) {
        if (raw == null) return null;
        Matcher m = LINE.matcher(raw);
        if (!m.matches()) return null;
        Integer u = uidOf(m.group(3));
        if (u == null) return null;
        Line l = new Line();
        l.ms = Long.parseLong(m.group(1)) * 1000 + Long.parseLong(m.group(2));
        l.uid = u;
        l.pid = Integer.parseInt(m.group(4));
        l.prio = m.group(6).charAt(0);
        l.tag = m.group(7);
        l.msg = m.group(8);
        return l;
    }

    /** "10045" or "u0_a45" -> 10045; system names ("root", "system") -> null: never ours. */
    static Integer uidOf(String s) {
        if (s.matches("\\d{1,9}")) return Integer.parseInt(s);
        Matcher m = Pattern.compile("u(\\d{1,3})_a(\\d{1,5})").matcher(s);
        if (m.matches()) return Integer.parseInt(m.group(1)) * 100_000 + 10_000 + Integer.parseInt(m.group(2));
        return null;
    }

    /**
     * Scans {@code raw} (one logcat read) for lines of {@code pid}. A line older than {@link #since()},
     * or already seen, is skipped. {@code probe}: a message this app logged just before the read, or null.
     */
    Batch scan(List<String> raw, int pid, String probe) {
        Batch b = new Batch();
        long floor = since();
        long newest = cursorMs;
        for (String r : raw) {
            Line l = parse(r);
            if (l == null || l.uid != uid) continue;
            if (probe != null && l.pid == pid && l.msg.endsWith(probe)) b.probeSeen = true;
            if (l.ms < floor) continue;
            String key = l.ms + "|" + l.pid + "|" + l.tag + "|" + RenderCrypto.sha256hex(l.msg.getBytes(StandardCharsets.UTF_8));
            if (!remember(key)) continue;
            newest = Math.max(newest, l.ms);
            String kind = kind(l, pid);
            if (l.pid == pid) b.lines++;
            if (kind != null) {
                b.faults++;
                b.kinds.add(kind);
            }
        }
        cursorMs = newest;
        return b;
    }

    private boolean remember(String key) {
        if (!seen.add(key)) return false;
        order.addLast(key);
        while (order.size() > KEEP) seen.remove(order.removeFirst());
        return true;
    }

    /** The fault kind of a (new) line for {@code pid}, or null. */
    private String kind(Line l, int pid) {
        if ("DEBUG".equals(l.tag)) return tomb(l, pid);
        if (l.pid != pid) return null;
        Object[] rule = RULES.get(l.tag);
        if (rule == null || PRIO.indexOf(l.prio) < PRIO.indexOf((Character) rule[0])) return null;
        return ((Pattern) rule[2]).matcher(l.msg).find() ? (String) rule[1] : null;
    }

    private String tomb(Line l, int pid) {
        if (l.prio != 'F') return null;
        Matcher h = TOMB_HEAD.matcher(l.msg);
        if (h.matches()) {
            if (Integer.parseInt(h.group(1)) != pid) {
                tombs.remove(l.pid);
                return null;
            }
            tombs.put(l.pid, pid);
            if (GPU_THREAD.matcher(h.group(2)).matches()) return count(l.pid);
            return null;
        }
        Integer target = tombs.get(l.pid);
        if (target == null || target != pid) return null;
        return TOMB_FRAME.matcher(l.msg).find() ? count(l.pid) : null;
    }

    /** A tombstone counts once, however many driver frames it has. */
    private String count(int writer) {
        return tombsCounted.add(writer) ? GPU_THREAD_CRASH : null;
    }

    static Set<String> kinds(String... k) {
        Set<String> s = new LinkedHashSet<>();
        Collections.addAll(s, k);
        return s;
    }
}
