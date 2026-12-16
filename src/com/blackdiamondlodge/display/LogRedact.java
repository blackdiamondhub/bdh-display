package com.blackdiamondlodge.display;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keeps secret-looking query values out of everything the display logs or serves (the listen
 * URL's signed screen id, bdh-app-voice#47). A port of bdh_sdk.logredact; the vectors in
 * test/fixtures/logredact_vectors.json are a byte copy of the SDK's.
 *
 * <ul>
 * <li>A parameter list starts after a raw {@code ?} or {@code #} (the fragment is its own
 * list), or at a raw {@code &} or {@code ;} directly followed by {@code name=}. Pairs split
 * on raw {@code &} and {@code ;} only ({@code %26} inside a value is part of it). A fragment
 * that starts with a route ({@code #/callback?screen=...}: a leading {@code /} or {@code !} and
 * no {@code =} before the first {@code ?}) keeps the route up to that {@code ?}; the parameters
 * follow it. Any other fragment is one parameter list. A list ends
 * at whitespace, a quote, {@code < > \}.</li>
 * <li>A name is secret if, percent-decoded, it is one of {@link #EXACT} (any case) or one of
 * its words (split on {@code _ - . ~ +} and camelCase) is in {@link #WORDS}: {@code api_key},
 * {@code X-Amz-Signature} are; {@code keyboard}, {@code author} are not.</li>
 * <li>A secret pair's non-empty value becomes {@link #MARK}; the name stays. Idempotent.</li>
 * <li>A non-secret value holding a raw {@code ?} or {@code #} is scanned as its own text.
 * Encoded nesting ({@code %3F %23 %26 %3B %3D}) is a second scan over the whole text. One
 * level of encoding only.</li>
 * </ul>
 * Pure Java (no Android APIs) so it is unit-tested on the JVM.
 */
final class LogRedact {
    static final String MARK = "[redacted]";
    static final Set<String> EXACT = new HashSet<>(Arrays.asList(
            "screen", "sig", "code", "pin", "otp", "session", "ticket", "pwd", "jwt", "token", "key", "secret",
            "signature", "password", "passwd", "passcode", "credential", "credentials", "auth", "hmac", "apikey",
            "accesstoken", "authtoken", "idtoken", "refreshtoken", "clientsecret", "privatekey", "sessionid",
            "jsessionid", "phpsessid"));
    static final Set<String> WORDS = new HashSet<>(Arrays.asList(
            "token", "key", "secret", "signature", "sig", "password", "passwd", "pwd", "passcode", "credential",
            "credentials", "auth", "hmac", "jwt", "otp", "apikey", "sessionid"));

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9._~%+-]+");
    private static final Pattern CAMEL = Pattern.compile("(?<=[a-z0-9])(?=[A-Z])");
    private static final Pattern SPLIT = Pattern.compile("[_.~+-]+");
    private static final Pattern RAW_AHEAD = Pattern.compile("[A-Za-z0-9._~%+-]+=");
    private static final Pattern ENC_AHEAD = Pattern.compile("(?i)(?:(?!%3d|%3f|%26|%3b|%23)[A-Za-z0-9._~%+-])+%3d");
    private static final String STOPS = "\"'<>\\";
    // query start, fragment start, pair separators, name/value separator
    private static final String[][] RAW = {{"?"}, {"#"}, {"&", ";"}, {"="}};
    private static final String[][] ENC = {{"%3f"}, {"%23"}, {"%26", "%3b"}, {"%3d"}};
    private static final String[] ROUTE_STARTS = {"/", "!"};
    private static final String[] ROUTE_STARTS_ENC = {"/", "!", "%2f", "%21"};

    private LogRedact() { }

    /** Percent-decodes like Python's urllib.parse.unquote: {@code +} stays, bad escapes stay. */
    static String unquote(String s) {
        if (s.indexOf('%') < 0) return s;
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < s.length(); ) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length()
                    && Character.digit(s.charAt(i + 1), 16) >= 0 && Character.digit(s.charAt(i + 2), 16) >= 0) {
                b.write(Character.digit(s.charAt(i + 1), 16) * 16 + Character.digit(s.charAt(i + 2), 16));
                i += 3;
            } else {
                int cp = s.codePointAt(i);
                byte[] u = new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8);
                b.write(u, 0, u.length);
                i += Character.charCount(cp);
            }
        }
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }

    static boolean secretName(String name) {
        String n = name;
        for (int i = 0; i < 3; i++) {
            String d = unquote(n);
            if (d.equals(n)) break;
            n = d;
        }
        n = n.trim();
        if (EXACT.contains(n.toLowerCase(Locale.ROOT))) return true;
        for (String w : SPLIT.split(CAMEL.matcher(n).replaceAll("_"))) {
            if (!w.isEmpty() && WORDS.contains(w.toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    private static boolean stop(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c) || STOPS.indexOf(c) >= 0;
    }

    private static int at(String text, int i, String[] tokens, boolean enc) {
        for (String t : tokens) {
            if (i + t.length() > text.length()) continue;
            if (enc ? text.regionMatches(true, i, t, 0, t.length()) : text.startsWith(t, i)) return t.length();
        }
        return 0;
    }

    private static boolean ahead(String text, int j, boolean enc) {
        Matcher m = (enc ? ENC_AHEAD : RAW_AHEAD).matcher(text);
        m.region(j, text.length());
        return m.lookingAt();
    }

    private static void pair(String pair, boolean enc, StringBuilder out) {
        String eq = enc ? "%3d" : "=";
        int idx = enc ? pair.toLowerCase(Locale.ROOT).indexOf(eq) : pair.indexOf(eq);
        if (idx <= 0) {
            out.append(pair);
            return;
        }
        String name = pair.substring(0, idx);
        String sep = pair.substring(idx, idx + eq.length());
        String value = pair.substring(idx + eq.length());
        if (!value.isEmpty() && !value.equals(MARK) && NAME.matcher(name).matches() && secretName(name)) {
            out.append(name).append(sep).append(MARK);
        } else if (!enc && (value.indexOf('?') >= 0 || value.indexOf('#') >= 0)) {
            out.append(name).append(sep).append(scan(value, false)); // an unencoded nested URL
        } else {
            out.append(pair);
        }
    }

    /** Scans one parameter list from {@code i}; returns where it ended. */
    private static int list(String text, int i, boolean enc, boolean frag, StringBuilder out) {
        String[][] lv = enc ? ENC : RAW;
        int n = text.length();
        // A fragment is a route (#/callback?screen=...) only if it starts with / or ! and has no
        // = before its first ?; otherwise (#token=ab?cd) it is one parameter list.
        boolean route = frag && at(text, i, enc ? ROUTE_STARTS_ENC : ROUTE_STARTS, enc) > 0;
        while (true) {
            int j = i;
            while (j < n) {
                char c = text.charAt(j);
                if (stop(c) || (enc && (c == '&' || c == ';' || c == '#'))) break;
                if (at(text, j, lv[2], enc) > 0 || (!frag && at(text, j, lv[1], enc) > 0)) break;
                if (route && at(text, j, lv[3], enc) > 0) route = false; // an assignment: not a route
                if (route && at(text, j, lv[0], enc) > 0) break;
                j++;
            }
            if (route && j < n) {
                int q = at(text, j, lv[0], enc);
                if (q > 0) {
                    // keep the route and its ?; what follows is the parameter list
                    out.append(text, i, j + q);
                    i = j + q;
                    route = false;
                    continue;
                }
            }
            route = false;
            pair(text.substring(i, j), enc, out);
            if (j >= n || stop(text.charAt(j))) return j;
            int k = at(text, j, lv[2], enc);
            if (k > 0) {
                out.append(text, j, j + k);
                i = j + k;
                continue;
            }
            k = frag ? 0 : at(text, j, lv[1], enc);
            if (k > 0) {
                out.append(text, j, j + k);
                return list(text, j + k, enc, true, out);
            }
            return j; // an encoded list ends at a raw delimiter
        }
    }

    private static String scan(String text, boolean enc) {
        String[][] lv = enc ? ENC : RAW;
        StringBuilder out = new StringBuilder(text.length());
        int i = 0, n = text.length();
        if (enc && ahead(text, 0, true)) i = list(text, 0, true, false, out);
        while (i < n) {
            int k = at(text, i, lv[0], enc);
            if (k > 0) {
                out.append(text, i, i + k);
                i = list(text, i + k, enc, false, out);
                continue;
            }
            k = at(text, i, lv[1], enc);
            if (k > 0) {
                out.append(text, i, i + k);
                i = list(text, i + k, enc, true, out);
                continue;
            }
            k = at(text, i, lv[2], enc);
            if (k > 0 && ahead(text, i + k, enc)) {
                out.append(text, i, i + k);
                i = list(text, i + k, enc, false, out);
                continue;
            }
            if (enc && text.charAt(i) == '=' && ahead(text, i + 1, true)) {
                // an encoded query as a raw value (data=token%3D...): the value's start counts
                out.append('=');
                i = list(text, i + 1, true, false, out);
                continue;
            }
            out.append(text.charAt(i));
            i++;
        }
        return out.toString();
    }

    /** {@code text} with every secret-looking query value replaced by {@link #MARK}. */
    static String redact(String text) {
        if (text == null) return null;
        boolean hasEnc = text.toLowerCase(Locale.ROOT).contains("%3d");
        boolean hasEq = text.indexOf('=') >= 0;
        if (!hasEq && !hasEnc) return text; // the cheap path
        if (hasEq) text = scan(text, false);
        if (hasEnc) text = scan(text, true);
        return text;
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
     * Makes the persisted log files safe before anything serves them. Runs on every start
     * (no marker is trusted: a file can be replaced or restored between runs): each file is
     * scrubbed, or deleted if scrubbing fails. Returns false only when a file that may hold
     * unscrubbed lines is still there, so the caller must not serve or append to the files
     * (fail closed).
     */
    static boolean scrubAll(File... files) {
        boolean ok = true;
        for (File f : files) {
            if (scrubFile(f)) continue;
            if (f.exists() && !f.delete()) ok = false;
        }
        return ok;
    }

    /**
     * The last {@code bytes} of the log ({@code older} then {@code current}), whole lines only,
     * redacted. Lines from {@code older} are included only when {@code current} fits whole, so
     * the result is always one contiguous run of lines.
     */
    static byte[] tail(int bytes, File older, File current) throws IOException {
        long curLen = current != null && current.exists() ? current.length() : 0;
        byte[] cur = tail(current, bytes);
        if (curLen >= bytes) return cur;
        byte[] old = tail(older, (int) (bytes - curLen));
        byte[] all = new byte[old.length + cur.length];
        System.arraycopy(old, 0, all, 0, old.length);
        System.arraycopy(cur, 0, all, old.length, cur.length);
        return all;
    }

    /**
     * The last {@code bytes} of {@code f}, whole lines only, redacted. A tail that starts
     * inside the file drops its partial first line: a cut parameter name ({@code en=...} of
     * {@code screen=...}) would otherwise not be recognised and its value would be served.
     */
    static byte[] tail(File f, int bytes) throws IOException {
        if (f == null || !f.exists() || bytes <= 0) return new byte[0];
        byte[] b;
        long start;
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            long len = raf.length();
            int n = (int) Math.min(len, bytes);
            start = len - n;
            b = new byte[n];
            raf.seek(start);
            raf.readFully(b);
        }
        int from = 0;
        if (start > 0) {
            // the byte before the tail is a newline: the tail starts on a whole line
            boolean whole;
            try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
                raf.seek(start - 1);
                whole = raf.read() == '\n';
            }
            if (!whole) {
                from = b.length;
                for (int i = 0; i < b.length; i++) {
                    if (b[i] == '\n') { from = i + 1; break; }
                }
            }
        }
        String s = new String(b, from, b.length - from, StandardCharsets.UTF_8);
        return redact(s).getBytes(StandardCharsets.UTF_8);
    }
}