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
 *
 * <p>Who reads matters. logd sends the uid only to a privileged reader (pie logd LogBufferElement.cpp:
 * {@code entry.hdr_size = privileged ? sizeof(logger_entry_v4) : sizeof(logger_entry_v3)}; privileged =
 * root, system or the log group, LogCommand.cpp clientHasLogCredentials). With a v3 header liblog sets
 * {@code entry->uid = -1} and {@code -v uid} prints {@code "      "} (six spaces) instead. An ordinary
 * app such as this one is never privileged, so {@link #DEFAULT} is {@link Reader#APP}; 1.19 and 1.20
 * parsed nothing on the screen because their fixtures always printed the uid.
 */
final class AospLogcat {
    private AospLogcat() {}

    /** The reader logd formats for. */
    enum Reader { APP, PRIVILEGED }

    /** AID_ROOT, AID_SYSTEM, AID_LOG (pie libcutils android_filesystem_config.h). */
    static final int AID_ROOT = 0, AID_SYSTEM = 1000, AID_LOG = 1007;

    /** logd's clientHasLogCredentials(uid, gid, groups), for a reader with these ids. */
    static Reader readerFor(int uid, int gid, int... groups) {
        if (uid == AID_ROOT || uid == AID_SYSTEM || uid == AID_LOG) return Reader.PRIVILEGED;
        if (gid == AID_ROOT || gid == AID_SYSTEM || gid == AID_LOG) return Reader.PRIVILEGED;
        for (int g : groups) if (g == AID_SYSTEM || g == AID_LOG) return Reader.PRIVILEGED;
        return Reader.APP;
    }

    /** The reader every fixture is printed for unless a test picks one deliberately. */
    static final Reader DEFAULT = Reader.APP;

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

    /** As printed for {@link #DEFAULT} (an ordinary app reading its own log). */
    static String threadtimeEpochUid(long epochMs, int uid, int pid, int tid, char prio, String tag, String msg) {
        return threadtimeEpochUid(DEFAULT, epochMs, uid, pid, tid, prio, tag, msg);
    }

    static String threadtimeEpochUid(Reader reader, long epochMs, int uid, int pid, int tid, char prio, String tag,
            String msg) {
        String time = String.format("%19d", epochMs / 1000) + String.format(".%03d", epochMs % 1000);
        // logprint.c: entry->uid = -1 unless the header is v4 (privileged reader).
        int entryUid = reader == Reader.PRIVILEGED ? uid : -1;
        String u;
        if (entryUid >= 0) {
            String name = passwdName(entryUid);
            u = name != null && name.length() <= 5 ? String.format("%5s:", name) : String.format("%5d:", entryUid);
        } else {
            u = "      "; // snprintf(uid, sizeof(uid), "      ");
        }
        u = u.replaceFirst(":", " "); // FORMAT_THREADTIME: ret = strchr(uid, ':'); if (ret) *ret = ' ';
        return String.format("%s %s%5d %5d %c %-8s: %s", time, u, pid, tid, prio, tag, msg);
    }
}
