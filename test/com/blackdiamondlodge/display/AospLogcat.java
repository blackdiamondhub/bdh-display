package com.blackdiamondlodge.display;

/**
 * Test fixtures: a line-for-line port of how Android 9 logcat prints one entry with
 * {@code -v threadtime -v epoch -v uid} (AOSP pie-release, system/core/liblog/logprint.c,
 * android_log_formatLogLine). Every logcat line a test feeds the scanner comes from here, so no
 * fixture is written in a format we only assumed (1.19 parsed nothing on the real screen because the
 * hand-written fixtures had a ':' after the uid that FORMAT_THREADTIME removes).
 *
 * <pre>
 *   timeBuf: "%19lld" (epoch seconds) then ".%03ld" (ms)
 *   uid:     getpwuid(uid) name if it is at most 5 chars ? "%5s:" : "%5d:"
 *   FORMAT_THREADTIME: the ':' in uid becomes ' ', then
 *            "%s %s%5d %5d %c %-8.*s: " (timeBuf, uid, pid, tid, priChar, tag) + message
 * </pre>
 */
final class AospLogcat {
    private AospLogcat() {}

    /** bionic getpwuid() names: fixed AIDs (a few), apps "u&lt;user&gt;_a&lt;appid-10000&gt;". */
    static String passwdName(int uid) {
        switch (uid) {
            case 0: return "root";
            case 1000: return "system";
            case 1001: return "radio";
            case 1013: return "media";
            case 2000: return "shell";
            default:
        }
        int user = uid / 100_000, app = uid % 100_000;
        if (app >= 10_000 && app < 20_000) return "u" + user + "_a" + (app - 10_000);
        return null;
    }

    static String threadtimeEpochUid(long epochMs, int uid, int pid, int tid, char prio, String tag, String msg) {
        String time = String.format("%19d", epochMs / 1000) + String.format(".%03d", epochMs % 1000);
        String name = passwdName(uid);
        String u = name != null && name.length() <= 5 ? String.format("%5s:", name) : String.format("%5d:", uid);
        u = u.replaceFirst(":", " "); // FORMAT_THREADTIME: ret = strchr(uid, ':'); *ret = ' ';
        return String.format("%s %s%5d %5d %c %-8s: %s", time, u, pid, tid, prio, tag, msg);
    }
}
