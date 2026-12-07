package com.blackdiamondlodge.display;

import java.nio.charset.StandardCharsets;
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
 * own uid). Input is {@code logcat -d -v threadtime -v epoch -v uid}, which Android 9 prints for an
 * ordinary (unprivileged) app with a blank uid column:
 * {@code          1796600000.884        8968  9038 W Adreno-GSL: <gsl_ldd_control:548>: ioctl ... errno 71}
 * (a privileged reader would see the uid there, with no ':' after it in threadtime). Tests build their
 * lines with a port of the AOSP formatter ({@code test/.../AospLogcat.java}), never a hand-written guess.
 *
 * <p>Provenance: a line counts only if its tag is on the allowlist below at that priority or higher,
 * its pid is the one being scanned (and its uid, when printed, ours), and its text matches that tag's kind pattern.
 * Tags written by the page or by this app ({@code chromium}, {@code cr_*}, {@code Console},
 * {@code BDHDisplay}, ...) never count, whatever they say: page script must not be able to fake or
 * hide a fault. A tombstone ({@code DEBUG} F, written by crash_dump for our uid) counts only when its
 * header names the scanned pid and either the crashed thread is a GPU thread or a backtrace frame is in
 * the vendor EGL/GLES driver.
 *
 * <p>Rereads: a high-water mark. Every line older than the newest line already processed is skipped,
 * and lines at exactly that millisecond are told apart by (pid, tid, tag, message hash). Nothing an
 * ordinary burst of lines can flush: a line read twice (overlapping {@code -T} reads, a reread after a
 * failed read) counts once. Logcat prints the merged buffers in time order; a line that arrives late
 * with an older timestamp is missed rather than double counted.
 *
 * <p>Age: a fault line counts as {@link Batch#faults} (actionable: sent to the hub) only if its own
 * logcat time is at or after {@code actionableFromMs} ({@link #actionableFrom}: within the last sample
 * interval plus slack, and not before the screen last became eligible). Older ones, such as a backlog
 * after failed reads or lines logged while the screen was off, go to {@link Batch#stale}: diagnostics
 * for {@code /status} only, never sent as fault lines.
 */
final class FaultScanner {
    static final String EGL_SWAP = "egl_swap", SF_DIED = "sf_died", GSL_PROTO = "gsl_proto",
            GPU_THREAD_CRASH = "gpu_thread_crash";
    /** Keys kept for lines at the high-water millisecond (only lines of that one ms go in). */
    static final int SAME_MS_KEEP = 4096;

    /**
     * epoch "sec.mmm", an optional uid (number, or a passwd name of at most 5 characters), pid, tid,
     * priority, tag, message. With {@code -v threadtime} Android's liblog (pie logprint.c,
     * FORMAT_THREADTIME) replaces the ':' after the uid with a space; other formats keep it. Both are
     * accepted.
     *
     * <p>The uid column is blank for an ordinary app: logd sends the uid only to privileged readers
     * (root, system, the log group; pie LogBufferElement.cpp, {@code hdr_size = privileged ? v4 : v3}),
     * liblog then sets it to -1 and {@code -v uid} prints six spaces. logd also gives an unprivileged
     * reader only its own uid's lines (LogBuffer.cpp {@code !privileged && getUid() != uid}). So a blank
     * uid is accepted as ours (no extra filter); a uid that is printed and isn't ours is rejected.
     */
    static final Pattern LINE = Pattern.compile(
            "^\\s*(\\d{9,11})\\.(\\d{3})\\s+(?:(\\S+?)(?::\\s*|\\s+))?(\\d+)\\s+(\\d+)\\s+([VDIWEF])\\s(.*?)\\s*: (.*)$");
    /** {@link Line#uid} when the uid column was blank (an unprivileged reader). */
    static final int UID_BLANK = -1;

    /**
     * Whether the log read works: it completed, at least one line parsed and this pid's probe line was
     * found. A read that returned lines of which none parsed is never ok, whatever else it says.
     */
    static boolean logOk(LogReader.Result rd, Batch b) {
        return rd != null && rd.ok() && b != null && b.parsed > 0 && b.probeSeen;
    }

    /**
     * A read that didn't complete ({@code rd} not ok: non-zero exit, timeout, too big) is never fault
     * evidence, whatever it printed: its fault lines move to {@link Batch#unread} (diagnostics for
     * {@code /status} only), so the sample sends 0 fault lines and no kinds, and {@link #logOk} is false.
     * Returns true if the read failed.
     */
    static boolean quarantine(LogReader.Result rd, Batch b) {
        if (rd != null && rd.ok()) return false;
        b.unread += b.faults + b.stale;
        b.faults = 0;
        b.stale = 0;
        b.kinds.clear();
        return true;
    }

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
        int uid, pid, tid;
        char prio;
        String tag, msg;
    }

    /** What one {@link #scan} found. */
    static final class Batch {
        /** New (not reread) lines of the scanned pid. */
        int lines;
        /** New fault lines inside the actionable window, and their kinds (what the sample reports). */
        int faults;
        final Set<String> kinds = new LinkedHashSet<>();
        /** New fault lines older than the actionable window: diagnostics only, never acted on. */
        int stale;
        /**
         * Fault lines (actionable or stale) from a read that didn't complete (logcat exited non-zero,
         * timed out or overflowed): diagnostics only, see {@link #quarantine}.
         */
        int unread;
        /** Whether {@code probe} was among the scanned pid's lines (proves the read works). */
        boolean probeSeen;
        /** Log lines in the read that parsed / didn't parse (logcat's "--------- beginning of" dividers and blank lines excluded). */
        int parsed, parseFail;
    }

    private final int uid;
    /** The newest line time processed, and the keys of the lines at exactly that time. */
    private long hwMs;
    private final Set<String> atHw = new HashSet<>();
    /** crash_dump writer pid -> crashed pid, for tombstones still being read. */
    private final Map<Integer, Integer> tombs = new HashMap<>();
    private final Set<Integer> tombsCounted = new HashSet<>();

    FaultScanner(int uid, long startMs) {
        this.uid = uid;
        this.hwMs = startMs;
    }

    /** The {@code -T} start for the next read (inclusive): the high-water mark. */
    long since() {
        return Math.max(0, hwMs);
    }

    /**
     * The earliest logcat time (epoch ms) a fault line may have to be actionable now: within
     * {@code windowMs} of now, and not before the screen became eligible ({@code eligibleSinceUptime},
     * -1 if it isn't eligible now: then nothing is actionable). The uptime is mapped to the wall clock
     * at the time of the read.
     */
    static long actionableFrom(long wallNow, long uptimeNow, long eligibleSinceUptime, long windowMs) {
        if (eligibleSinceUptime < 0 || eligibleSinceUptime > uptimeNow) return Long.MAX_VALUE;
        return Math.max(wallNow - windowMs, wallNow - (uptimeNow - eligibleSinceUptime));
    }

    /**
     * The batch was classified with the cutoff of eligibility generation {@code snapGen}. If the
     * generation is no longer {@code genNow} (the screen went off, lost focus, slept...), its
     * actionable faults no longer match the flags the sample reports: they become stale (diagnostics)
     * and the sample sends 0. Returns true if it moved anything.
     */
    static boolean settle(Batch b, long snapGen, long genNow) {
        if (snapGen == genNow || b.faults == 0) return false;
        b.stale += b.faults;
        b.faults = 0;
        b.kinds.clear();
        return true;
    }

    static Line parse(String raw) {
        if (raw == null) return null;
        Matcher m = LINE.matcher(raw);
        if (!m.matches()) return null;
        Integer u = m.group(3) == null ? Integer.valueOf(UID_BLANK) : uidOf(m.group(3));
        if (u == null) return null;
        Line l = new Line();
        l.ms = Long.parseLong(m.group(1)) * 1000 + Long.parseLong(m.group(2));
        l.uid = u;
        l.pid = Integer.parseInt(m.group(4));
        l.tid = Integer.parseInt(m.group(5));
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

    /** Scans with every new fault actionable (the previous run's inherited scan). */
    Batch scan(List<String> raw, int pid, String probe) {
        return scan(raw, pid, probe, Long.MIN_VALUE);
    }

    /**
     * Scans {@code raw} (one logcat read) for lines of {@code pid}. A line older than the high-water
     * mark, or already seen at it, is skipped. {@code probe}: a message this app logged just before the
     * read, or null. {@code actionableFromMs}: see {@link #actionableFrom}.
     */
    Batch scan(List<String> raw, int pid, String probe, long actionableFromMs) {
        Batch b = new Batch();
        for (String r : raw) {
            if (r == null || r.trim().isEmpty() || r.startsWith("--------- ")) continue;
            Line l = parse(r);
            if (l == null) {
                b.parseFail++;
                continue;
            }
            b.parsed++;
            if (!ours(l)) continue;
            if (probe != null && l.pid == pid && l.msg.endsWith(probe)) b.probeSeen = true;
            if (!fresh(l)) continue;
            String kind = kind(l, pid);
            if (l.pid == pid) b.lines++;
            if (kind == null) continue;
            if (l.ms >= actionableFromMs) {
                b.faults++;
                b.kinds.add(kind);
            } else {
                b.stale++;
            }
        }
        return b;
    }

    /** A blank uid (logd already limited the read to our uid) or our own printed uid. */
    private boolean ours(Line l) {
        return l.uid == UID_BLANK || l.uid == uid;
    }

    /** True the first time a line is seen; moves the high-water mark. */
    private boolean fresh(Line l) {
        if (l.ms < hwMs) return false;
        String key = l.pid + "|" + l.tid + "|" + l.tag + "|" + RenderCrypto.sha256hex(l.msg.getBytes(StandardCharsets.UTF_8));
        if (l.ms > hwMs) {
            hwMs = l.ms;
            atHw.clear();
        }
        if (atHw.size() >= SAME_MS_KEEP && !atHw.contains(key)) return false; // pathological: drop, never recount
        return atHw.add(key);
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
