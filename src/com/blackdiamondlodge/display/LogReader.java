package com.blackdiamondlodge.display;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Runs a short command (logcat) with a time limit and a byte limit. A child that hangs or floods is
 * destroyed; the lines read before that are returned (a partial last line is dropped). A child that
 * exits non-zero is {@link #ERROR} (its output is kept for diagnostics). Pure Java 8.
 */
final class LogReader {
    static final String OK = "ok", TIMEOUT = "timeout", TOO_BIG = "too_big", ERROR = "error";

    static final class Result {
        final List<String> lines;
        final String status;

        Result(List<String> lines, String status) {
            this.lines = lines;
            this.status = status;
        }

        boolean ok() { return OK.equals(status); }
    }

    private LogReader() {}

    static Result run(List<String> cmd, long timeoutMs, int maxBytes) {
        final Process p;
        try {
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        } catch (Exception e) {
            return new Result(Collections.<String>emptyList(), ERROR);
        }
        final ByteArrayOutputStream buf = new ByteArrayOutputStream();
        final boolean[] big = {false};
        Thread reader = new Thread(() -> {
            byte[] b = new byte[8192];
            try (InputStream in = p.getInputStream()) {
                int n;
                while ((n = in.read(b)) > 0) {
                    synchronized (buf) {
                        int room = maxBytes - buf.size();
                        if (n > room) {
                            buf.write(b, 0, Math.max(0, room));
                            big[0] = true;
                            break;
                        }
                        buf.write(b, 0, n);
                    }
                }
            } catch (Exception ignored) {
                // stream closed by destroy()
            }
            if (big[0]) p.destroyForcibly();
        }, "log-read");
        reader.setDaemon(true);
        reader.start();
        String status;
        boolean exited = false;
        try {
            boolean done = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!done) {
                p.destroyForcibly();
                status = TIMEOUT;
            } else {
                // logcat exits non-zero when it rejects an option or can't open a buffer; its message
                // (stderr is merged) must not pass for an empty, healthy log.
                exited = true;
                status = p.exitValue() == 0 ? OK : ERROR;
            }
            reader.join(500);
            if (reader.isAlive()) {
                // A grandchild may still hold the pipe; never wait on it.
                p.destroyForcibly();
                try {
                    p.getInputStream().close();
                } catch (Exception ignored) {
                }
                reader.join(200);
            }
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            status = ERROR;
        }
        boolean tooBig;
        byte[] data;
        synchronized (buf) {
            tooBig = big[0];
            data = buf.toByteArray();
        }
        if (tooBig) status = TOO_BIG;
        return new Result(lines(data, exited && !tooBig), status);
    }

    static Result run(long timeoutMs, int maxBytes, String... cmd) {
        return run(Arrays.asList(cmd), timeoutMs, maxBytes);
    }

    /** Splits on '\n'; the text after the last newline is kept only for a complete read. */
    static List<String> lines(byte[] data, boolean complete) {
        String s = new String(data, StandardCharsets.UTF_8);
        List<String> out = new ArrayList<>();
        int from = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '\n') {
                out.add(strip(s.substring(from, i)));
                from = i + 1;
            }
        }
        if (complete && from < s.length()) out.add(strip(s.substring(from)));
        return out;
    }

    private static String strip(String l) {
        return l.endsWith("\r") ? l.substring(0, l.length() - 1) : l;
    }
}
