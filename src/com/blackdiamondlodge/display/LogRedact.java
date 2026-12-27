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
import java.util.regex.Pattern;

/**
 * Keeps secret-looking query values out of everything the display logs or serves (the listen
 * URL's signed screen id, bdh-app-voice#47). A port of bdh_sdk.logredact; the vectors in
 * test/fixtures/logredact_vectors.json are a byte copy of the SDK's.
 *
 * The rule is anchored on names, not on URL structure: where a name sits (query, fragment, a
 * route in a fragment, a nested redirect target) doesn't matter.
 * <ul>
 * <li>A name is a run of {@code A-Z a-z 0-9 . _ ~ + -} and percent escapes other than
 * {@code %3D %3F %26 %23 %2F %3B}. It counts when it follows a boundary (start, whitespace,
 * {@code ? & # ; / ! " ' ( , =}, or {@code %3F %26 %23 %2F %3B} in any case) and is followed
 * by {@code =} or {@code %3D}.</li>
 * <li>A name is secret if, percent-decoded, it is one of {@link #EXACT} (any case) or one of
 * its words (split on {@code _ - . ~ +} and camelCase) is in {@link #WORDS}: {@code api_key},
 * {@code X-Amz-Signature} are; {@code keyboard}, {@code author} are not.</li>
 * <li>After {@code =} a value runs to a raw {@code &}, {@code #}, whitespace, {@code " ' < >}
 * or the end (a {@code %26 ; ? /} or backslash in it is part of it); after {@code %3D} it also
 * stops at {@code %26} and {@code %23}. A secret name's non-empty value becomes
 * {@link #MARK}; the name stays. Idempotent. A non-secret value is scanned on, so a nested
 * redirect target counts (one level of encoding).</li>
 * </ul>
 * JSON is redacted before it is serialized (MainActivity), so an escape such as {@code \/}
 * never splits a value; the egress pass over serialized text is a second line of defence. * Pure Java (no Android APIs) so it is unit-tested on the JVM.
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

    private static final Pattern CAMEL = Pattern.compile("(?<=[a-z0-9])(?=[A-Z])");
    private static final Pattern SPLIT = Pattern.compile("[_.~+-]+");
    private static final String BOUNDARY = "?&#;/!\"'(,=";
    private static final String[] BOUNDARY_ENC = {"%3f", "%26", "%23", "%2f", "%3b"};
    private static final String[] NOT_NAME_ENC = {"%3f", "%26", "%23", "%2f", "%3b", "%3d"};
    private static final String VALUE_STOPS = "&#\"'<>";
    private static final String[] VALUE_STOPS_ENC = {"%26", "%23"};
    private static final String[] EQ_ENC = {"%3d"};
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

    private static boolean space(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c);
    }

    private static boolean at(String text, int i, String[] tokens) {
        for (String t : tokens) {
            if (i + t.length() <= text.length() && text.regionMatches(true, i, t, 0, t.length())) return true;
        }
        return false;
    }

    private static boolean nameChar(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || "._~+-".indexOf(c) >= 0;
    }

    private static boolean hex(char c) {
        return Character.digit(c, 16) >= 0 && c < 128;
    }

    private static boolean boundary(String text, int i) {
        if (i == 0) return true;
        char c = text.charAt(i - 1);
        return space(c) || BOUNDARY.indexOf(c) >= 0 || (i >= 3 && at(text, i - 3, BOUNDARY_ENC));
    }

    private static int nameEnd(String text, int i) {
        int j = i, n = text.length();
        while (j < n) {
            char c = text.charAt(j);
            if (nameChar(c)) {
                j++;
            } else if (c == '%' && j + 2 < n && hex(text.charAt(j + 1)) && hex(text.charAt(j + 2))
                    && !at(text, j, NOT_NAME_ENC)) {
                j += 3;
            } else {
                break;
            }
        }
        return j;
    }

    private static int valueEnd(String text, int j, boolean enc) {
        int n = text.length();
        while (j < n) {
            char c = text.charAt(j);
            if (space(c) || VALUE_STOPS.indexOf(c) >= 0 || (enc && c == '%' && at(text, j, VALUE_STOPS_ENC))) break;
            j++;
        }
        return j;
    }

    /** {@code text} with every secret-looking parameter value replaced by {@link #MARK}. */
    static String redact(String text) {
        if (text == null) return null;
        if (text.indexOf('=') < 0 && !text.toLowerCase(Locale.ROOT).contains("%3d")) return text; // the cheap path
        StringBuilder out = null;
        int last = 0, i = 0, n = text.length();
        while (i < n) {
            if (!boundary(text, i)) { i++; continue; }
            int j = nameEnd(text, i);
            if (j == i) { i++; continue; }
            int v;
            boolean enc;
            if (j < n && text.charAt(j) == '=') { v = j + 1; enc = false; }
            else if (at(text, j, EQ_ENC)) { v = j + 3; enc = true; }
            else { i = j; continue; }
            if (!secretName(text.substring(i, j))) { i = v; continue; } // scan on inside a non-secret value
            int e = valueEnd(text, v, enc);
            boolean already = e - v == MARK.length() && text.startsWith(MARK, v);
            if (e > v && !already) {
                if (out == null) out = new StringBuilder(n);
                out.append(text, last, v).append(MARK);
                last = e;
            }
            i = Math.max(e, v);
        }
        if (out == null) return text;
        return out.append(text, last, n).toString();
    }
    /** UTF-8 bytes, redacted. */
    static byte[] redact(byte[] utf8) {
        if (utf8 == null) return null;
        String s = new String(utf8, StandardCharsets.UTF_8);
        String r = redact(s);
        return r.equals(s) ? utf8 : r.getBytes(StandardCharsets.UTF_8);
    }

    private static final String CLIP = "/speech/clip/";
    private static final int CLIP_KEY_SHOWN = 12;

    /**
     * What every log sink gets for a line (1.24): {@link #clipPaths}, then {@link #redact} (the
     * SDK's rule, unchanged). DebugLog applies it, so a clip URL in any message (a console error, an
     * exception text) loses its key, {@code exp} and {@code sig}, whoever logged it.
     */
    static String line(String m) {
        // Clip paths first: their whole query goes, so redact()'s marker never splits one.
        return redact(clipPaths(m));
    }

    /**
     * Every hub speech clip path in {@code text} cut to {@code /speech/clip/<12 chars>...}: the rest
     * of the key, the extension and any query or fragment (its {@code exp} and {@code sig}) are
     * dropped. A clip key is a content hash, and with the signature it is a URL anyone on the LAN
     * could fetch for its TTL.
     */
    static String clipPaths(String text) {
        if (text == null) return null;
        int c = text.indexOf(CLIP);
        if (c < 0) return text;
        StringBuilder out = new StringBuilder(text.length());
        int last = 0, n = text.length();
        while (c >= 0) {
            int k = c + CLIP.length(), e = k;
            while (e < n && Character.isLetterOrDigit(text.charAt(e)) && text.charAt(e) < 128) e++;
            int keyEnd = e;
            if (text.startsWith("...", keyEnd)) {  // already cut (LogRedact.url, an earlier pass)
                out.append(text, last, keyEnd + 3);
                last = keyEnd + 3;
                c = text.indexOf(CLIP, last);
                continue;
            }
            // The extension, then a query or fragment up to the end of the URL.
            if (e < n && text.charAt(e) == '.') {
                e++;
                while (e < n && Character.isLetterOrDigit(text.charAt(e)) && text.charAt(e) < 128) e++;
            }
            if (e < n && (text.charAt(e) == '?' || text.charAt(e) == '#')) {
                while (e < n && !urlEnd(text.charAt(e))) e++;
            }
            out.append(text, last, k).append(text, k, Math.min(keyEnd, k + CLIP_KEY_SHOWN));
            if (e > k + CLIP_KEY_SHOWN || e > keyEnd) out.append("...");
            last = e;
            c = text.indexOf(CLIP, e);
        }
        return out.append(text, last, n).toString();
    }

    private static boolean urlEnd(char ch) {
        return space(ch) || "\"'<>`)]}|\\".indexOf(ch) >= 0;
    }

    /** The log line for a WebView console message (before {@link #line}): the source is a URL. */
    static String console(String level, String message, String sourceId, int lineNumber) {
        String src = sourceId == null || sourceId.isEmpty() ? "" : " @" + url(sourceId) + ":" + lineNumber;
        return "js " + level + ": " + message + src;
    }

    /** The log line for a sub-resource HTTP error (before {@link #line}). */
    static String httpError(int status, String method, String u, boolean mainFrame) {
        return "http " + status + " " + method + " " + url(u) + (mainFrame ? " (main frame)" : "");
    }

    /** The log line for a sub-resource load error (before {@link #line}). */
    static String netError(int code, CharSequence description, String u) {
        return "net error " + code + " " + description + " " + url(u);
    }

    /**
     * A request URL for a log line (1.24, hub #597): scheme, host, port and path only, never the
     * query or fragment, and a hub speech clip's key cut to 12 characters. Used where a
     * WebView sub-resource URL is logged (load and HTTP errors), so a signed clip URL never
     * reaches a log even in part. Anything that doesn't parse becomes "(url)".
     */
    static String url(String u) {
        if (u == null) return "(url)";
        try {
            java.net.URI x = new java.net.URI(u.trim());
            String scheme = x.getScheme(), host = x.getHost();
            if (scheme == null) return "(url)";
            if (host == null) return scheme.toLowerCase(Locale.ROOT) + ":";
            String path = x.getRawPath() == null ? "" : x.getRawPath();
            int c = path.indexOf(CLIP);
            if (c >= 0) {
                String key = path.substring(c + CLIP.length());
                path = path.substring(0, c + CLIP.length()) + (key.length() > 12 ? key.substring(0, 12) + "..." : key);
            }
            return scheme.toLowerCase(Locale.ROOT) + "://" + host + (x.getPort() < 0 ? "" : ":" + x.getPort()) + path;
        } catch (Exception e) {
            return "(url)";
        }
    }

    /**
     * A debug-server body as it leaves the display. JSON is redacted per string value (decoded,
     * redacted, re-encoded only if it changed), so escapes such as {@code \"} and {@code \/}
     * neither split a value nor get eaten, and the result stays valid JSON. Other text gets the
     * plain pass; anything else is returned as is. A JSON body that doesn't tokenize gets the
     * plain pass too (fail closed: no value leaks, even if the text was already invalid).
     */
    static byte[] egress(String contentType, byte[] body) {
        if (body == null || !isText(contentType)) return body;
        if (!isJson(contentType)) return redact(body);
        String s = new String(body, StandardCharsets.UTF_8);
        String r = redactJson(s);
        if (r == null) return redact(body);
        return r.equals(s) ? body : r.getBytes(StandardCharsets.UTF_8);
    }

    static boolean isJson(String contentType) {
        return contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("application/json");
    }

    /**
     * {@code json} with every string literal's decoded value redacted; everything outside string
     * literals is copied unchanged. Returns null if a string literal is unterminated or has a bad
     * escape.
     */
    static String redactJson(String json) {
        if (json == null) return null;
        // the cheap path (a unicode escape could spell =, so text with one is scanned)
        if (json.indexOf('=') < 0 && json.indexOf("\\u") < 0 && !json.toLowerCase(Locale.ROOT).contains("%3d")) return json;
        StringBuilder out = new StringBuilder(json.length());
        StringBuilder val = new StringBuilder();
        int i = 0, n = json.length();
        while (i < n) {
            char c = json.charAt(i);
            if (c != '"') { out.append(c); i++; continue; }
            int start = i++;
            val.setLength(0);
            boolean closed = false;
            while (i < n) {
                char d = json.charAt(i++);
                if (d == '"') { closed = true; break; }
                if (d != '\\') { val.append(d); continue; }
                if (i >= n) return null;
                char e = json.charAt(i++);
                switch (e) {
                    case '"': case '\\': case '/': val.append(e); break;
                    case 'b': val.append('\b'); break;
                    case 'f': val.append('\f'); break;
                    case 'n': val.append('\n'); break;
                    case 'r': val.append('\r'); break;
                    case 't': val.append('\t'); break;
                    case 'u':
                        if (i + 4 > n) return null;
                        int cp = 0;
                        for (int k = 0; k < 4; k++) {
                            int h = Character.digit(json.charAt(i + k), 16);
                            if (h < 0) return null;
                            cp = cp * 16 + h;
                        }
                        val.append((char) cp);
                        i += 4;
                        break;
                    default: return null;
                }
            }
            if (!closed) return null;
            String v = val.toString();
            String r = redact(v);
            if (r.equals(v)) out.append(json, start, i);
            else quote(r, out);
        }
        return out.toString();
    }

    /** {@code s} as a JSON string literal, escaped the way Android's org.json does. */
    static void quote(String s, StringBuilder out) {
        out.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '/': out.append("\\/"); break;
                case '\b': out.append("\\b"); break;
                case '\f': out.append("\\f"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                default:
                    if (c < 0x20 || c == '\u2028' || c == '\u2029') out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
            }
        }
        out.append('"');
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