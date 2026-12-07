package com.blackdiamondlodge.display;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Plain-JVM tests for {@link FaultScanner}. The fault lines are verbatim from the 2026-12-06 incident. */
public final class FaultScannerTest {
    private static int passed;
    static final int UID = 10045;
    /** Which reader the fixtures are printed for; main() runs every section in both. */
    static AospLogcat.Reader mode = AospLogcat.DEFAULT;

    /**
     * A plain threadtime line ("12-06 12:10:24.884  8968  9038 W Tag: msg", as captured on the screen)
     * re-printed exactly as Android 9 prints it for `-v threadtime -v epoch -v uid` ({@link AospLogcat}).
     */
    static String tt(String line) {
        return tt(line, UID);
    }

    static String tt(String line, int uid) {
        // MM-DD HH:MM:SS.mmm pid tid P Tag: msg
        String[] p = line.trim().split("\\s+", 6);
        String[] md = p[0].split("-");
        String[] hms = p[1].split("[:.]");
        long s = LocalDateTime.of(2026, Integer.parseInt(md[0]), Integer.parseInt(md[1]), Integer.parseInt(hms[0]),
                Integer.parseInt(hms[1]), Integer.parseInt(hms[2])).toEpochSecond(ZoneOffset.ofHours(-8));
        int cut = p[5].indexOf(": ");
        String tag = p[5].substring(0, cut).trim(), msg = p[5].substring(cut + 2);
        return AospLogcat.threadtimeEpochUid(mode, s * 1000 + Integer.parseInt(hms[3]), uid, Integer.parseInt(p[2]),
                Integer.parseInt(p[3]), p[4].charAt(0), tag, msg);
    }

    static long ms(String threadtime) {
        String e = tt(threadtime).trim().split("\\s+")[0];
        return Long.parseLong(e.replace(".", ""));
    }

    static List<String> lines(String... tt) {
        List<String> out = new ArrayList<>();
        for (String l : tt) out.add(tt(l));
        return out;
    }

    // ---- verbatim lines (2026-12-05/06, MI display) ----
    static final String GSL = "12-06 12:10:24.884  8968  9038 W Adreno-GSL: <gsl_ldd_control:548>: ioctl fd 121 code 0x400c0907 (IOCTL_KGSL_DEVICE_WAITTIMESTAMP_CTXTID) failed: errno 71 Protocol error";
    static final String GSL_SNAP = "12-06 12:10:24.884  8968  9038 W Adreno-GSL: <log_gpu_snapshot:457>: panel.gpuSnapshotPath is not set.not generating user snapshot";
    static final String GSL_CMD = "12-06 12:28:10.964  8968  9038 W Adreno-GSL: <gsl_ldd_control:548>: ioctl fd 120 code 0xc040094a (IOCTL_KGSL_GPU_COMMAND) failed: errno 71 Protocol error";
    static final String SWAP = "12-06 14:02:17.282  8968  8065 W OpenGLRenderer: swapBuffers encountered EGL error 12301 on 0x7c90b57280, halting rendering...";
    static final String SF = "12-06 14:02:17.284  8968  8006 W SurfaceComposerClient: ComposerService remote (surfaceflinger) died [0x7cc2ea6e20]";
    static final String EGL_DISC = "12-06 14:02:17.286  8968  8065 W libEGL  : EGLNativeWindowType 0x7cc2e6d010 disconnect failed";
    static final String PIPE = "12-06 14:02:17.287  8968  8065 E OpenGLRenderer: Display event receiver pipe was closed or an error occurred.  events=0x9";

    public static void main(String[] args) {
        fixtureFormat();
        format();
        parseFailures();
        // Every section in the format the screen produces (the default) and in the privileged one.
        for (AospLogcat.Reader m : new AospLogcat.Reader[]{AospLogcat.DEFAULT, AospLogcat.Reader.PRIVILEGED}) {
            mode = m;
            int before = passed;
            parsing();
            kinds();
            provenance();
            rereads();
            burst();
            age();
            generationRace();
            tombstones();
            replay();
            System.out.println("FaultScannerTest [" + m + "]: " + (passed - before) + " passed");
        }
        mode = AospLogcat.DEFAULT;
        System.out.println("FaultScannerTest: " + passed + " passed");
    }

    /**
     * The class test for fixture formats. Fixtures are printed for {@link AospLogcat#DEFAULT}, which
     * must be the reader logd sees when this app runs logcat: an ordinary app uid with its own gid and
     * app groups (inet, everybody, its shared gid), never root, system or log. 1.19 and 1.20 printed
     * every fixture for a privileged reader, a format the screen never produces. A test that needs the
     * uid column must ask for {@link AospLogcat.Reader#PRIVILEGED} by name.
     */
    static void fixtureFormat() {
        AospLogcat.Reader app = AospLogcat.readerFor(UID, UID, 3003, 9997, 50045);
        eq("this app is an unprivileged log reader", app, AospLogcat.Reader.APP);
        eq("fixtures default to what this app gets", AospLogcat.DEFAULT, app);
        eq("system is privileged", AospLogcat.readerFor(1000, 1000), AospLogcat.Reader.PRIVILEGED);
        eq("log group is privileged", AospLogcat.readerFor(UID, UID, 1007), AospLogcat.Reader.PRIVILEGED);
        eq("root is privileged", AospLogcat.readerFor(0, 0), AospLogcat.Reader.PRIVILEGED);
        // And the default output really has no uid in it.
        String d = AospLogcat.threadtimeEpochUid(1796606431876L, UID, 4245, 4245, 'I', "BDHRender", "probe 5");
        eq("default line has no uid", d.contains(String.valueOf(UID)), false);
        eq("default line = unprivileged line", d,
                AospLogcat.threadtimeEpochUid(AospLogcat.Reader.APP, 1796606431876L, UID, 4245, 4245, 'I', "BDHRender", "probe 5"));
    }

    /**
     * The Android 9 format itself (AOSP pie logprint.c): threadtime drops the ':' after the uid. 1.19's
     * pattern required it, so on the screen nothing parsed, the probe was never seen and log_ok stayed
     * false. The golden string pins AospLogcat to the C format strings.
     */
    static void format() {
        // What the screen prints for this app (logd gave it no uid: logprint.c prints six spaces).
        String real = AospLogcat.threadtimeEpochUid(1796606431876L, 10045, 4245, 4245, 'I', "BDHRender", "probe 5");
        eq("golden pie line (app reader)", real, "         1796606431.876        4245  4245 I BDHRender: probe 5");
        // What a privileged reader would get: the uid, its ':' turned into a space by threadtime.
        String priv = AospLogcat.threadtimeEpochUid(AospLogcat.Reader.PRIVILEGED, 1796606431876L, 10045, 4245, 4245, 'I',
                "BDHRender", "probe 5");
        eq("golden pie line (privileged reader)", priv, "         1796606431.876 10045  4245  4245 I BDHRender: probe 5");
        FaultScanner.Line pl = FaultScanner.parse(priv);
        eq("privileged format parses", pl != null, true);
        eq("privileged format uid", pl.uid, 10045);
        eq("privileged format pid/tid", pl.pid + "/" + pl.tid, "4245/4245");
        FaultScanner.Line l = FaultScanner.parse(real);
        eq("real format parses", l != null, true);
        eq("real format uid is blank", l.uid, FaultScanner.UID_BLANK);
        eq("real format pid/tid", l.pid + "/" + l.tid, "4245/4245");
        eq("real format tag", l.tag, "BDHRender");
        eq("real format msg", l.msg, "probe 5");
        eq("real format ms", l.ms, 1796606431876L);
        eq("named uid prints as a name", AospLogcat.threadtimeEpochUid(AospLogcat.Reader.PRIVILEGED, 0, 10005, 1, 1, 'I', "T", "m").contains(" u0_a5     1 "), true);
        eq("long uid name prints as a number", AospLogcat.threadtimeEpochUid(AospLogcat.Reader.PRIVILEGED, 0, 10045, 1, 1, 'I', "T", "m").contains(" 10045     1 "), true);
        // Formats that keep the ':' (not threadtime) still parse.
        eq("colon after uid", FaultScanner.parse("1796606431.876 10045: 4245  4245 I BDHRender: probe 5").pid, 4245);

        // log_ok: the read completed and this pid's probe was found in a real-format read.
        List<String> read = Arrays.asList(
                AospLogcat.threadtimeEpochUid(1796606431800L, 10045, 4245, 4260, 'W', "android.os.Debug", "failed to get memory consumption info: -1"),
                real);
        FaultScanner.Batch b = new FaultScanner(UID, 0).scan(read, 4245, "probe 5");
        eq("real format: probe seen", b.probeSeen, true);
        eq("real format: lines counted", b.lines, 2);
        eq("log_ok true", FaultScanner.logOk(new LogReader.Result(read, LogReader.OK), b), true);
        eq("log_ok false when logcat failed", FaultScanner.logOk(new LogReader.Result(read, LogReader.ERROR), b), false);
        FaultScanner.Batch none = new FaultScanner(UID, 0).scan(read, 4245, "probe 6");
        eq("log_ok false without the probe", FaultScanner.logOk(new LogReader.Result(read, LogReader.OK), none), false);

        // A failed read is never fault evidence, even when it printed a valid probe and a GPU fault.
        String gsl = AospLogcat.threadtimeEpochUid(1796606431900L, UID, 4245, 4300, 'W', "Adreno-GSL",
                "<gsl_ldd_control:548>: ioctl fd 121 code 0x400c0907 (IOCTL_KGSL_DEVICE_WAITTIMESTAMP_CTXTID) failed: errno 71 Protocol error");
        String probe = AospLogcat.threadtimeEpochUid(1796606431950L, UID, 4245, 4245, 'I', "BDHRender", "probe 7");
        List<String> both = Arrays.asList(gsl, probe);
        // Control: the same output from a completed read is a fault and log_ok.
        LogReader.Result okRead = new LogReader.Result(both, LogReader.OK);
        FaultScanner.Batch good = new FaultScanner(UID, 0).scan(both, 4245, "probe 7", 0);
        eq("control: quarantine leaves an ok read", FaultScanner.quarantine(okRead, good), false);
        eq("control: fault counted", good.faults, 1);
        eq("control: kind", String.join(",", good.kinds), FaultScanner.GSL_PROTO);
        eq("control: log_ok", FaultScanner.logOk(okRead, good), true);
        for (String st : new String[]{LogReader.ERROR, LogReader.TIMEOUT, LogReader.TOO_BIG}) {
            LogReader.Result bad = new LogReader.Result(both, st);
            FaultScanner.Batch fb = new FaultScanner(UID, 0).scan(both, 4245, "probe 7", 0);
            eq(st + ": probe parsed", fb.probeSeen, true);
            eq(st + ": quarantined", FaultScanner.quarantine(bad, fb), true);
            eq(st + ": fault_lines 0", fb.faults, 0);
            eq(st + ": fault_kinds empty", fb.kinds.isEmpty(), true);
            eq(st + ": stale 0", fb.stale, 0);
            eq(st + ": kept as diagnostics", fb.unread, 1);
            eq(st + ": log_ok false", FaultScanner.logOk(bad, fb), false);
        }
        // Old faults from a failed read are diagnostics too (not stale, which /status reports apart).
        FaultScanner.Batch old = new FaultScanner(UID, 0).scan(both, 4245, "probe 7", Long.MAX_VALUE);
        eq("old: stale before", old.stale, 1);
        FaultScanner.quarantine(new LogReader.Result(both, LogReader.ERROR), old);
        eq("old: unread", old.unread + "/" + old.stale + "/" + old.faults, "1/0/0");
        // The previous-run scan reads the same format: a blank-uid fault of the old pid counts.
        FaultScanner.Batch prev = new FaultScanner(UID, 0).scan(Arrays.asList(gsl), 4245, null);
        eq("previous run: blank-uid fault counted", prev.faults, 1);
    }

    /**
     * Lines read but none parsed is never log_ok, even with exit 0: it is what 1.19 and 1.20 did on
     * the screen, shown in /status as log_parse_fail. logcat's dividers and blank lines are not lines.
     */
    static void parseFailures() {
        List<String> alien = Arrays.asList("--------- beginning of main",
                "12-06 12:10:20.000  4245  4245 I BDHRender: probe 7", "", "something else entirely");
        FaultScanner.Batch b = new FaultScanner(UID, 0).scan(alien, 4245, "probe 7");
        eq("none parsed", b.parsed, 0);
        eq("parse failures counted (dividers and blanks excluded)", b.parseFail, 2);
        eq("log_ok false when nothing parsed", FaultScanner.logOk(new LogReader.Result(alien, LogReader.OK), b), false);
        // A batch that claims the probe but parsed nothing (a future bug) still isn't ok.
        b.probeSeen = true;
        eq("log_ok needs a parsed line", FaultScanner.logOk(new LogReader.Result(alien, LogReader.OK), b), false);
        // Control: the same read with one real-format probe line parses and is ok.
        List<String> mixed = new ArrayList<>(alien);
        mixed.add(AospLogcat.threadtimeEpochUid(1796606431950L, UID, 4245, 4245, 'I', "BDHRender", "probe 7"));
        FaultScanner.Batch m = new FaultScanner(UID, 0).scan(mixed, 4245, "probe 7");
        eq("control: parsed", m.parsed + "/" + m.parseFail, "1/2");
        eq("control: log_ok", FaultScanner.logOk(new LogReader.Result(mixed, LogReader.OK), m), true);
    }

    static void parsing() {        FaultScanner.Line l = FaultScanner.parse(tt(GSL));
        eq("parse pid", l.pid, 8968);
        eq("parse uid", l.uid, mode == AospLogcat.Reader.PRIVILEGED ? UID : FaultScanner.UID_BLANK);
        eq("parse prio", l.prio, 'W');
        eq("parse tag", l.tag, "Adreno-GSL");
        eq("parse ms", l.ms, ms(GSL));
        eq("parse padded tag", FaultScanner.parse(tt(EGL_DISC)).tag, "libEGL");
        eq("uid name", FaultScanner.uidOf("u0_a45"), 10045);
        eq("uid numeric", FaultScanner.uidOf("10045"), 10045);
        eq("uid system name", FaultScanner.uidOf("root"), null);
        eq("threadtime without epoch/uid is not parsed", FaultScanner.parse(GSL), null);
        eq("garbage", FaultScanner.parse("--------- beginning of main"), null);
        eq("null", FaultScanner.parse(null), null);
    }

    static FaultScanner.Batch one(String line, int pid) {
        return new FaultScanner(UID, 0).scan(lines(line), pid, null);
    }

    static void kinds() {
        eq("gsl_proto", one(GSL, 8968).kinds.contains(FaultScanner.GSL_PROTO), true);
        eq("gsl_proto gpu command", one(GSL_CMD, 8968).faults, 1);
        eq("gsl snapshot line is not a fault", one(GSL_SNAP, 8968).faults, 0);
        eq("egl_swap", one(SWAP, 8968).kinds.contains(FaultScanner.EGL_SWAP), true);
        eq("sf_died", one(SF, 8968).kinds.contains(FaultScanner.SF_DIED), true);
        eq("sf_died under ComposerService", one(SF.replace("SurfaceComposerClient", "ComposerService"), 8968).faults, 1);
        eq("libEGL W disconnect is not a fault", one(EGL_DISC, 8968).faults, 0);
        eq("libEGL E swap", one("12-06 14:02:17.286  8968  8065 E libEGL  : eglSwapBuffersWithDamageKHR:1395 error 300d (EGL_BAD_SURFACE)", 8968).kinds
                .contains(FaultScanner.EGL_SWAP), true);
        eq("libEGL W swap is below E", one("12-06 14:02:17.286  8968  8065 W libEGL  : eglSwapBuffersWithDamageKHR:1395 error 300d (EGL_BAD_SURFACE)", 8968).faults, 0);
        eq("other OpenGLRenderer E is not a fault", one(PIPE, 8968).faults, 0);
        eq("Adreno-GSL at I is below W", one(GSL.replace(" W Adreno-GSL", " I Adreno-GSL"), 8968).faults, 0);
        eq("Adreno banner", one("12-06 14:08:56.367  8968  8968 I Adreno  : QUALCOMM build          : ec0ba81, I046fbfb8e4", 8968).faults, 0);
        FaultScanner.Batch all = new FaultScanner(UID, 0).scan(lines(GSL, GSL_SNAP, SWAP, SF, EGL_DISC, PIPE), 8968, null);
        eq("burst count", all.faults, 3);
        eq("burst kinds", all.kinds.toString(), "[gsl_proto, egl_swap, sf_died]");
        eq("burst lines", all.lines, 6);
    }

    static void provenance() {
        // The same text under page, WebView or app tags never counts.
        String msg = GSL.substring(GSL.indexOf("<gsl_ldd"));
        for (String tag : new String[]{"chromium", "cr_AwContents", "Console", "BDHDisplay", "WebViewFactory", "Adreno"}) {
            eq("tag " + tag, one("12-06 12:10:24.884  8968  9038 E " + tag + ": " + msg, 8968).faults, 0);
            eq("swap text under " + tag, one("12-06 14:02:17.282  8968  8065 E " + tag + ": " + SWAP.substring(SWAP.indexOf("swapBuffers")), 8968).faults, 0);
        }
        // A console line that quotes a whole fault line (what page script could write).
        eq("quoted line", one("12-06 12:10:24.884  8968  8968 I chromium: [INFO:CONSOLE(1)] \"" + GSL + "\"", 8968).faults, 0);
        // Our own prev-logcat dump re-logs the old lines under BDHDisplay.
        eq("own dump", one("12-06 13:50:43.000  7995  8100 W BDHDisplay: " + GSL, 7995).faults, 0);
        eq("other pid", one(GSL, 1234).faults, 0);
        // A printed uid (privileged format) that isn't ours is rejected; ours, or a blank one, counts.
        AospLogcat.Reader was = mode;
        mode = AospLogcat.Reader.PRIVILEGED;
        eq("other uid", new FaultScanner(UID, 0).scan(Arrays.asList(tt(GSL, 10046)), 8968, null).faults, 0);
        eq("system uid", new FaultScanner(UID, 0).scan(Arrays.asList(tt(GSL, 0)), 8968, null).faults, 0);
        eq("named uid that is ours (u0_a5: short enough to print as a name)", new FaultScanner(10005, 0).scan(Arrays.asList(tt(GSL, 10005)), 8968, null).faults, 1);
        eq("printed uid that is ours", new FaultScanner(UID, 0).scan(Arrays.asList(tt(GSL, UID)), 8968, null).faults, 1);
        mode = AospLogcat.Reader.APP;
        eq("blank uid is ours (logd filtered the read)", new FaultScanner(UID, 0).scan(Arrays.asList(tt(GSL, 10046)), 8968, null).faults, 1);
        mode = was;
        // The probe proves the read sees this pid's own lines.
        FaultScanner.Batch p = new FaultScanner(UID, 0).scan(lines("12-06 12:10:20.000  8968  9100 I BDHRender: probe 7"), 8968, "probe 7");
        eq("probe seen", p.probeSeen, true);
        eq("probe other pid", new FaultScanner(UID, 0).scan(lines("12-06 12:10:20.000  1111  9100 I BDHRender: probe 7"), 8968, "probe 7").probeSeen, false);
    }

    static void rereads() {
        FaultScanner s = new FaultScanner(UID, 0);
        List<String> a = lines(GSL, GSL_SNAP, "12-06 12:10:28.176  8968  9038 W Adreno-GSL: <gsl_ldd_control:548>: ioctl fd 121 code 0x400c0907 (IOCTL_KGSL_DEVICE_WAITTIMESTAMP_CTXTID) failed: errno 71 Protocol error");
        eq("first read", s.scan(a, 8968, null).faults, 2);
        eq("since = the high-water mark (logcat -T is inclusive)", s.since(), ms("12-06 12:10:28.176  8968  9038 W x: y"));
        eq("same read again", s.scan(a, 8968, null).faults, 0);
        List<String> b = new ArrayList<>(a.subList(1, 3));
        b.add(tt(GSL_CMD));
        FaultScanner.Batch o = s.scan(b, 8968, null);
        eq("overlapping read counts only the new line", o.faults, 1);
        eq("overlapping read new lines", o.lines, 1);
        // A line older than the window can't come back as new (e.g. after the keys were rotated out).
        eq("older than window", s.scan(lines(GSL.replace("12:10:24.884", "12:10:24.885")), 8968, null).faults, 0);
        // Two identical texts at different times are two lines.
        FaultScanner t = new FaultScanner(UID, 0);
        eq("same text, other time", t.scan(lines(GSL, GSL.replace("12:10:24.884", "12:10:24.990")), 8968, null).faults, 2);
        // Many reads of the same tail never inflate the count.
        FaultScanner u = new FaultScanner(UID, 0);
        int total = 0;
        for (int i = 0; i < 20; i++) total += u.scan(lines(GSL, GSL_CMD), 8968, null).faults;
        eq("20 rereads", total, 2);
    }

    /**
     * Round 2 H5: the cutoff and the screen flags come from one eligibility generation. An off-then-on
     * between classifying the batch and building the sample sends 0 actionable faults (kept as stale).
     */
    static void generationRace() {
        long fault = ms(GSL), wall = fault + 5_000, up = 2_000_000;
        StallPolicy p = new StallPolicy();
        StallPolicyTest.set(p, up - 600_000, true, true);       // on and in front for 10 minutes
        StallPolicy.Snapshot snap = p.snapshot();
        eq("snapshot on", snap.screenOn, Boolean.TRUE);
        eq("snapshot front", snap.inFront, Boolean.TRUE);
        eq("snapshot eligible since", snap.eligibleSince, up - 600_000);
        FaultScanner s = new FaultScanner(UID, 0);
        FaultScanner.Batch b = s.scan(lines(GSL), 8968, null,
                FaultScanner.actionableFrom(wall, up, snap.eligibleSince, 45_000));
        eq("classified actionable", b.faults, 1);
        // Off, then on again, after classification and before the sample is built.
        p.event(up + 100, StallPolicy.DISPLAY, false);
        p.event(up + 200, StallPolicy.DISPLAY, true);
        eq("screen looks the same", p.eligible(), Boolean.TRUE);
        eq("settled", FaultScanner.settle(b, snap.gen, p.generation()), true);
        eq("race: sample sends 0", b.faults, 0);
        eq("race: no kinds", b.kinds.isEmpty(), true);
        eq("race: kept as stale", b.stale, 1);
        // Control: no change in between keeps the fault.
        StallPolicy q = new StallPolicy();
        StallPolicyTest.set(q, up - 600_000, true, true);
        StallPolicy.Snapshot qs = q.snapshot();
        FaultScanner.Batch c = new FaultScanner(UID, 0).scan(lines(GSL), 8968, null,
                FaultScanner.actionableFrom(wall, up, qs.eligibleSince, 45_000));
        eq("control: unchanged", FaultScanner.settle(c, qs.gen, q.generation()), false);
        eq("control: counts", c.faults, 1);
        // A snapshot taken while off has no cutoff and off flags.
        StallPolicy o = new StallPolicy();
        StallPolicyTest.set(o, 0, false, true);
        StallPolicy.Snapshot os = o.snapshot();
        eq("off snapshot", os.eligibleSince, -1L);
        eq("off flag", os.screenOn, Boolean.FALSE);
    }

    static String at(String line, String time) {
        return line.replace(line.substring(6, 18), time);
    }

    /**
     * Review HIGH 4: a fault, then more ordinary lines than afcc7ff's 512-key FIFO in the same second,
     * then an overlapping reread of all of it. afcc7ff counted the fault again (its key was evicted).
     */
    static void burst() {
        FaultScanner s = new FaultScanner(UID, 0);
        List<String> first = new ArrayList<>();
        first.add(tt(GSL));
        for (int i = 0; i < 700; i++) {
            String t = String.format("12:10:24.%03d", 885 + i / 8);
            first.add(tt(at("12-06 12:10:24.884  8968  9100 I chromium: [INFO:CONSOLE(1)] \"tick " + i + "\"", t)));
        }
        eq("burst: first read", s.scan(first, 8968, null).faults, 1);
        // The next read starts at the high-water mark but the kernel buffer returns everything again
        // (as after a failed read with an older -T), plus one new fault.
        List<String> again = new ArrayList<>(first);
        again.add(tt(GSL_CMD));
        FaultScanner.Batch b = s.scan(again, 8968, null);
        eq("burst: reread counts only the new fault", b.faults, 1);
        eq("burst: reread kinds", b.kinds.toString(), "[gsl_proto]");
        eq("burst: reread lines", b.lines, 1);
        // Two distinct lines in the very same millisecond (other tid) are both counted, once.
        FaultScanner t = new FaultScanner(UID, 0);
        List<String> same = lines(GSL, GSL.replace("  8968  9038 ", "  8968  9039 "));
        eq("same ms, two threads", t.scan(same, 8968, null).faults, 2);
        eq("same ms, reread", t.scan(same, 8968, null).faults, 0);
        // Thousands of rereads of a long tail never inflate the count.
        FaultScanner u = new FaultScanner(UID, 0);
        int total = 0;
        for (int i = 0; i < 5; i++) total += u.scan(again, 8968, null).faults;
        eq("burst: 5 full rereads", total, 2);
    }

    /** Review HIGH 5: only faults logged inside the actionable window count; older ones are stale. */
    static void age() {
        long gsl = ms(GSL);
        // actionableFrom: the window, and never before the screen became eligible.
        long wall = gsl + 10_000, up = 900_000;
        eq("window", FaultScanner.actionableFrom(wall, up, 0, 45_000), wall - 45_000);
        eq("eligible recently", FaultScanner.actionableFrom(wall, up, up - 5_000, 45_000), wall - 5_000);
        eq("not eligible", FaultScanner.actionableFrom(wall, up, -1, 45_000), Long.MAX_VALUE);
        eq("eligible in the future (clock bug)", FaultScanner.actionableFrom(wall, up, up + 1, 45_000), Long.MAX_VALUE);

        // Collector recovers after failed reads: three cycles return nothing (timeouts), then one read
        // returns the 2-minute backlog plus a fresh fault. The backlog is stale, the fresh one counts,
        // and the read after that is normal.
        FaultScanner s = new FaultScanner(UID, 0);
        for (int i = 0; i < 3; i++) eq("failed read " + i, s.scan(new ArrayList<String>(), 8968, null, 0).faults, 0);
        long now = ms(GSL_CMD) + 2_000; // 12:28:12.964
        List<String> backlog = lines(GSL, at(GSL, "12:27:00.000"), GSL_CMD);
        FaultScanner.Batch b = s.scan(backlog, 8968, null, FaultScanner.actionableFrom(now, 1_000_000, 0, 45_000));
        eq("backlog: fresh fault counts", b.faults, 1);
        eq("backlog: old faults stale", b.stale, 2);
        List<String> next = new ArrayList<>(backlog);
        next.add(tt(at(GSL, "12:28:40.000")));
        FaultScanner.Batch n = s.scan(next, 8968, null, FaultScanner.actionableFrom(now + 30_000, 1_030_000, 0, 45_000));
        eq("after recovery: only the new line", n.faults, 1);
        eq("after recovery: nothing stale again", n.stale, 0);

        // Faults logged while the screen was off, then a healthy wake: eligible since the wake, so the
        // off-time faults are stale even though they are inside the 45 s window.
        FaultScanner w = new FaultScanner(UID, 0);
        long wake = ms(GSL) + 20_000;            // screen on 20 s after the fault
        long read = wake + 10_000;               // first read 10 s after the wake
        long upRead = 5_000_000, upWake = upRead - 10_000;
        FaultScanner.Batch wb = w.scan(lines(GSL, GSL_SNAP, at(GSL, "12:10:30.000")), 8968, null,
                FaultScanner.actionableFrom(read, upRead, upWake, 45_000));
        eq("off-time faults don't count", wb.faults, 0);
        eq("off-time faults are stale", wb.stale, 2);
        // While the screen is off nothing is actionable at all.
        FaultScanner x = new FaultScanner(UID, 0);
        FaultScanner.Batch xb = x.scan(lines(GSL), 8968, null, FaultScanner.actionableFrom(read, upRead, -1, 45_000));
        eq("screen off: stale", xb.stale, 1);
        eq("screen off: not counted", xb.faults, 0);
    }

    static final String[] TOMB_GPU = {
            "12-06 13:50:32.006  6006  6081 F libc    : Fatal signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 0x3 in tid 6081 (RenderThread), pid 6006 (ndlodge.display)",
            "12-06 13:50:32.143  7857  7857 F DEBUG   : pid: 6006, tid: 6081, name: RenderThread  >>> com.blackdiamondlodge.display <<<",
            "12-06 13:50:32.183  7857  7857 F DEBUG   :     #00 pc 000000000024a080  /vendor/lib64/egl/libGLESv2_adreno.so (EsxMemPool::PruneBusyList()+104)",
            "12-06 13:50:32.183  7857  7857 F DEBUG   :     #01 pc 0000000000249d1c  /vendor/lib64/egl/libGLESv2_adreno.so (EsxMemPool::WaitForOneFreeBuffer()+68)",
            "12-06 13:50:32.183  7857  7857 F DEBUG   :     #09 pc 0000000000017dd4  /system/lib64/libEGL.so (eglSwapBuffersWithDamageKHR+624)",
    };
    static final String[] TOMB_GPU_THREAD = {
            "12-06 12:13:50.924  5914  5914 F DEBUG   : pid: 8968, tid: 9036, name: Chrome_InProcGp  >>> com.blackdiamondlodge.display <<<",
            "12-06 12:13:50.955  5914  5914 F DEBUG   :     #00 pc 00000000034a87b0  /system/app/MonoChrome/lib/arm64/libmonochrome_64.so",
    };
    static final String[] TOMB_JNI = {
            "12-05 13:33:50.741  4840  4840 F DEBUG   : pid: 11707, tid: 11707, name: ndlodge.display  >>> com.blackdiamondlodge.display <<<",
            "12-05 13:33:50.741  4840  4840 F DEBUG   : Abort message: 'indirect_reference_table.cc:59] JNI ERROR (app bug): attempt to use stale WeakGlobal 0x383 (should be 0x4000383)'",
            "12-05 13:33:50.745  4840  4840 F DEBUG   :     #00 pc 00000000000220ac  /system/lib64/libc.so (abort+116)",
            "12-05 13:33:50.745  4840  4840 F DEBUG   :     #01 pc 00000000004641c4  /system/lib64/libart.so (art::Runtime::Abort(char const*)+1196)",
    };
    static final String[] TOMB_VIZ = {
            "12-05 13:45:33.682  4932  4999 F libc    : Fatal signal 4 (SIGILL), code 1 (ILL_ILLOPC), fault addr 0x7ca2fe7200 in tid 4999 (VizWebView), pid 4932 (ndlodge.display)",
            "12-05 13:45:33.778  8878  8878 F DEBUG   : pid: 4932, tid: 4999, name: VizWebView  >>> com.blackdiamondlodge.display <<<",
            "12-05 13:45:33.816  8878  8878 F DEBUG   :     #00 pc 000000000857c200  /system/app/MonoChrome/lib/arm64/libmonochrome_64.so",
    };

    static void tombstones() {
        FaultScanner.Batch g = new FaultScanner(UID, 0).scan(lines(TOMB_GPU), 6006, null);
        eq("RenderThread tombstone with driver frames counts once", g.faults, 1);
        eq("RenderThread tombstone kind", g.kinds.toString(), "[gpu_thread_crash]");
        eq("GPU thread tombstone", new FaultScanner(UID, 0).scan(lines(TOMB_GPU_THREAD), 8968, null).faults, 1);
        eq("JNI abort tombstone is not a GPU fault", new FaultScanner(UID, 0).scan(lines(TOMB_JNI), 11707, null).faults, 0);
        eq("VizWebView SIGILL is not a GPU fault", new FaultScanner(UID, 0).scan(lines(TOMB_VIZ), 4932, null).faults, 0);
        eq("tombstone for another pid", new FaultScanner(UID, 0).scan(lines(TOMB_GPU), 7995, null).faults, 0);
        // A driver frame in a non-GPU thread's tombstone still counts (the crash is in the driver).
        FaultScanner.Batch f = new FaultScanner(UID, 0).scan(lines(
                "12-06 13:50:32.143  7857  7857 F DEBUG   : pid: 6006, tid: 6006, name: ndlodge.display  >>> com.blackdiamondlodge.display <<<",
                TOMB_GPU[2]), 6006, null);
        eq("driver frame on main thread", f.faults, 1);
        // Header in one read, frames in the next (and reread): still one.
        FaultScanner s = new FaultScanner(UID, 0);
        int n = s.scan(lines(TOMB_GPU[0], TOMB_GPU[1]), 6006, null).faults;
        n += s.scan(lines(TOMB_GPU[1], TOMB_GPU[2], TOMB_GPU[3]), 6006, null).faults;
        n += s.scan(lines(TOMB_GPU[2], TOMB_GPU[3], TOMB_GPU[4]), 6006, null).faults;
        eq("split tombstone", n, 1);
        // A tombstone header written under another tag doesn't count.
        eq("header under chromium", one(TOMB_GPU[1].replace("F DEBUG   ", "F chromium"), 6006).faults, 0);
        eq("header below F", one(TOMB_GPU[1].replace("F DEBUG", "E DEBUG"), 6006).faults, 0);
    }

    /** The healthy 12-05 lines (two non-GPU crashes, banners, Davey, our own dumps) then the 12-06 fault. */
    static void replay() {
        List<String> day = new ArrayList<>();
        day.addAll(Arrays.asList(TOMB_JNI));
        day.add("12-05 13:34:01.329  4932  4932 I Adreno  : QUALCOMM build          : ec0ba81, I046fbfb8e4");
        day.add("12-05 13:34:01.459  4932  5000 I Adreno  : PFP: 0x005ff112, ME: 0x005ff066");
        day.add("12-05 13:34:01.500  4932  5000 D OpenGLRenderer: Skia GL Pipeline");
        day.add("12-05 13:34:01.600  4932  5000 I OpenGLRenderer: Initialized EGL, version 1.4");
        day.add("12-05 13:34:03.465  4932  5000 I OpenGLRenderer: Davey! duration=743ms; Flags=0, IntendedVsync=28316996601");
        day.add("12-05 13:34:01.841  4932  4991 W BDHDisplay: 12-05 13:33:49.678 11707 11707 F ndlodge.displa: runtime.cc:558]   native: #03 pc 0000000000126324");
        day.add("12-05 13:36:01.353  4932  5000 I ConfigStore: android::hardware::configstore::V1_0::ISurfaceFlingerConfigs::hasHDRDisplay retrieved: 0");
        day.add("12-05 13:40:00.000  4932  4932 W android.os.Debug: failed to get memory consumption info: -1");
        day.addAll(Arrays.asList(TOMB_VIZ));
        day.add("12-06 09:00:00.000  8968  8968 I chromium: [INFO:CONSOLE(12)] \"cameras: errno 71 Protocol error swapBuffers\"");
        // Every pid that ran that day, scanned as if it were ours: nothing before 12:10.
        int before = 0;
        for (int pid : new int[]{11707, 4932, 8968}) before += new FaultScanner(UID, 0).scan(lines(day.toArray(new String[0])), pid, null).faults;
        eq("no fault before 12:10", before, 0);
        day.add(GSL);
        day.add(GSL_SNAP);
        FaultScanner.Batch after = new FaultScanner(UID, 0).scan(lines(day.toArray(new String[0])), 8968, null);
        eq("fault at 12:10", after.faults, 1);
    }

    static void eq(String what, Object got, Object want) {
        if (got == null ? want != null : !got.equals(want)) {
            System.err.println("FAIL " + what + ": got " + got + ", want " + want);
            System.exit(1);
        }
        passed++;
    }
}
