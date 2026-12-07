package com.blackdiamondlodge.display;

import java.util.Arrays;

/** Plain-JVM tests for {@link LogReader} (review MED 7): a hung or flooding child never blocks the reader. */
public final class LogReaderTest {
    private static int passed;

    public static void main(String[] args) throws Exception {
        LogReader.Result ok = LogReader.run(2_000, 1 << 20, "sh", "-c", "printf 'a\\nb\\nc'");
        eq("ok", ok.status, LogReader.OK);
        eq("lines (complete read keeps the unterminated last line)", ok.lines, Arrays.asList("a", "b", "c"));

        // A child that never exits: timeout, returns promptly, the child is gone.
        long t0 = System.nanoTime();
        LogReader.Result hung = LogReader.run(1_000, 1 << 20, "sleep", "30");
        long ms = (System.nanoTime() - t0) / 1_000_000;
        eq("hung: timeout", hung.status, LogReader.TIMEOUT);
        eq("hung: returned within 3 s (" + ms + " ms)", ms < 3_000, true);
        eq("hung: no lines", hung.lines.size(), 0);
        eq("hung: no sleep 30 left", alive("sleep 30"), false);

        // Output, then a hang: the lines read so far come back; a partial last line is dropped.
        t0 = System.nanoTime();
        LogReader.Result part = LogReader.run(1_000, 1 << 20, "sh", "-c", "echo a; echo b; printf half; exec sleep 31");
        ms = (System.nanoTime() - t0) / 1_000_000;
        eq("partial: timeout", part.status, LogReader.TIMEOUT);
        eq("partial: complete lines only", part.lines, Arrays.asList("a", "b"));
        eq("partial: returned within 3 s (" + ms + " ms)", ms < 3_000, true);
        eq("partial: child gone", alive("sleep 31"), false);

        // A flood: stopped at the byte limit, quickly.
        t0 = System.nanoTime();
        LogReader.Result big = LogReader.run(10_000, 64 * 1024, "yes", "0123456789");
        ms = (System.nanoTime() - t0) / 1_000_000;
        eq("flood: too_big", big.status, LogReader.TOO_BIG);
        eq("flood: well before the timeout (" + ms + " ms)", ms < 5_000, true);
        int bytes = 0;
        for (String l : big.lines) bytes += l.length() + 1;
        eq("flood: within the byte limit", bytes <= 64 * 1024, true);
        eq("flood: lines intact", big.lines.get(0), "0123456789");

        // A command that can't start.
        eq("no such command", LogReader.run(1_000, 1024, "/nonexistent/logcat").status, LogReader.ERROR);

        // A grandchild holding the pipe open after the child exits doesn't block either.
        t0 = System.nanoTime();
        LogReader.Result gc = LogReader.run(1_000, 1 << 20, "sh", "-c", "echo x; sleep 32 & exit 0");
        ms = (System.nanoTime() - t0) / 1_000_000;
        eq("grandchild: returned within 3 s (" + ms + " ms)", ms < 3_000, true);
        eq("grandchild: line", gc.lines.contains("x"), true);
        ProcessHandle.allProcesses().filter(h -> h.info().commandLine().orElse("").equals("sleep 32"))
                .forEach(ProcessHandle::destroyForcibly);

        // A child that exits non-zero (logcat rejecting an option or a buffer) is an error, not an
        // empty healthy log; its output is kept for diagnostics. 1.19 called this "ok".
        LogReader.Result bad = LogReader.run(2_000, 1 << 20, "sh", "-c", "echo 'logcat: Invalid parameter \"-v uid\"'; exit 1");
        eq("non-zero exit: error", bad.status, LogReader.ERROR);
        eq("non-zero exit: not ok", bad.ok(), false);
        eq("non-zero exit: message kept", bad.lines, Arrays.asList("logcat: Invalid parameter \"-v uid\""));
        eq("zero exit, no output: ok", LogReader.run(2_000, 1024, "sh", "-c", "exit 0").status, LogReader.OK);

        eq("lines: CRLF", LogReader.lines("a\r\nb\r\n".getBytes(), true), Arrays.asList("a", "b"));
        System.out.println("LogReaderTest: " + passed + " passed");
    }

    /** Whether a process with exactly this command line is running (test JVM may use Java 9+ APIs). */
    static boolean alive(String cmd) throws Exception {
        Thread.sleep(200);
        return ProcessHandle.allProcesses().anyMatch(h -> h.info().commandLine().orElse("").equals(cmd)
                || h.info().commandLine().orElse("").equals("/usr/bin/" + cmd)
                || h.info().commandLine().orElse("").equals("/bin/" + cmd));
    }

    static void eq(String what, Object got, Object want) {
        if (got == null ? want != null : !got.equals(want)) {
            System.err.println("FAIL " + what + ": got " + got + ", want " + want);
            System.exit(1);
        }
        passed++;
    }
}
