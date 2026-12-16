package com.blackdiamondlodge.display;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keeps secret-looking query values out of everything the display logs or serves (the listen
 * URL's signed screen id, bdh-app-voice#47). The same contract as bdh_sdk.logredact: the
 * value of each query parameter whose name, percent-decoded and lower-cased, is one of
 * {@link #EXACT} or contains one of {@link #CONTAINS} becomes {@link #MARK}; the name stays.
 * Separators {@code ? & ;} and their percent-encodings, {@code =} or {@code %3D}; the value
 * ends at {@code & ; #}, whitespace, a quote, {@code < > \} or {@code %26}. Idempotent.
 * Pure Java (no Android APIs) so it is unit-tested on the JVM.
 */
final class LogRedact {
    static final String MARK = "[redacted]";
    static final Set<String> EXACT = new HashSet<>(Arrays.asList(
            "screen", "sig", "code", "pin", "otp", "session", "ticket", "pwd", "jwt"));
    static final String[] CONTAINS = {
            "token", "key", "secret", "signature", "password", "passwd", "credential", "auth", "hmac"};
    static final Pattern PAIR = Pattern.compile(
            "(?<head>(?:[?&;]|%3[Ff]|%26|%3[Bb])"
            + "(?<name>(?:(?!%3[DdFfBb]|%26)[A-Za-z0-9._~%+-])+)(?:=|%3[Dd]))"
            + "(?<value>(?:(?!%26)[^&;#\\s\"'<>\\\\])+)");

    private LogRedact() { }

    static boolean secretName(String name) {
        String n = name;
        try {
            n = URLDecoder.decode(name.replace("+", "%2B"), "UTF-8");
        } catch (IllegalArgumentException | UnsupportedEncodingException ex) {
            // a malformed escape: judge the raw name
        }
        n = n.trim().toLowerCase(Locale.ROOT);
        if (EXACT.contains(n)) return true;
        for (String part : CONTAINS) if (n.contains(part)) return true;
        return false;
    }

    /** {@code text} with every secret-looking query value replaced by {@link #MARK}. */
    static String redact(String text) {
        if (text == null) return null;
        if (text.indexOf('=') < 0 && !text.toLowerCase(Locale.ROOT).contains("%3d")) return text;
        Matcher m = PAIR.matcher(text);
        StringBuilder out = new StringBuilder(text.length());
        int pos = 0;
        while (pos <= text.length() && m.find(pos)) {
            if (MARK.equals(m.group("value")) || !secretName(m.group("name"))) {
                // only the head is consumed, so a pair nested in the value is still found
                out.append(text, pos, m.end("head"));
                pos = m.end("head");
                continue;
            }
            out.append(text, pos, m.start()).append(m.group("head")).append(MARK);
            pos = m.end();
        }
        if (pos < text.length()) out.append(text, pos, text.length());
        return out.toString();
    }

    /** UTF-8 bytes, redacted. */
    static byte[] redact(byte[] utf8) {
        if (utf8 == null) return null;
        String s = new String(utf8, StandardCharsets.UTF_8);
        String r = redact(s);
        return r.equals(s) ? utf8 : r.getBytes(StandardCharsets.UTF_8);
    }

    /** Whether a response of this content type is text (and so is redacted on the way out). */
    static boolean isText(String contentType) {
        if (contentType == null) return false;
        String t = contentType.toLowerCase(Locale.ROOT);
        return t.startsWith("text/") || t.startsWith("application/json");
    }

    /**
     * Rewrites {@code f} with every line redacted (via a temp file and a rename). Returns true
     * when {@code f} is now clean or absent; false when it couldn't be rewritten, in which case
     * the caller must delete it or refuse to serve it.
     */
    static boolean scrubFile(File f) {
        if (f == null || !f.exists()) return true;
        File tmp = new File(f.getPath() + ".scrub");
        try (BufferedReader in = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8));
             OutputStream out = new FileOutputStream(tmp, false)) {
            String line;
            while ((line = in.readLine()) != null) out.write((redact(line) + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException ex) {
            tmp.delete();
            return false;
        }
        if (!tmp.renameTo(f)) {
            tmp.delete();
            return false;
        }
        return true;
    }

    /**
     * Makes the persisted log files safe before anything serves them: each is scrubbed once
     * (then {@code marker} is written), or deleted if scrubbing fails. Returns false only when
     * a file holding unscrubbed lines is still there, so the caller must not serve or append
     * to the files (fail closed).
     */
    static boolean scrubOnce(File marker, File... files) {
        if (marker.exists()) return true;
        boolean ok = true;
        for (File f : files) {
            if (scrubFile(f)) continue;
            if (f.exists() && !f.delete()) ok = false;
        }
        if (!ok) return false;
        try (OutputStream o = new FileOutputStream(marker, false)) {
            o.write("1\n".getBytes(StandardCharsets.UTF_8));
        } catch (IOException ex) {
            // the files are clean now; a missing marker only means scrubbing again next start
        }
        return true;
    }
}
