package com.blackdiamondlodge.display;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPrivateKeySpec;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;

import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The render telemetry crypto, byte for byte the hub's {@code wallscreens/render.py}.
 *
 * <ul>
 *   <li>Key: ECDH P-256 between a kiosk key pair and the hub's ephemeral one, then HKDF-SHA256 with
 *   salt "BDH-Render-1" and info "BDH-Render-1 key\n" + screen id + "\n" + kiosk pub + hub pub
 *   (uncompressed points). The key itself never crosses the wire.</li>
 *   <li>Request MAC: HMAC(key, "BDH-Render-1\nPOST\n" + path + "\n" + sha256hex(body) + "\n" + boot
 *   + "\n" + seq + "\n" + ts).</li>
 *   <li>Response MAC: HMAC(key, "BDH-Render-1-resp\n" + boot + "\n" + seq + "\n" + sha256hex(body)).</li>
 * </ul>
 * Pure Java (JCA only): runs on the plain JVM tests and on Android 9 (no XDH there).
 */
final class RenderCrypto {
    static final String SCHEME = "BDH-Render";
    static final byte[] HKDF_SALT = "BDH-Render-1".getBytes(StandardCharsets.US_ASCII);
    static final byte[] HKDF_INFO = "BDH-Render-1 key\n".getBytes(StandardCharsets.US_ASCII);
    static final int KEY_BYTES = 32, POINT_BYTES = 65;

    // secp256r1 (P-256): y^2 = x^3 - 3x + b over p
    private static final BigInteger P = new BigInteger(
            "ffffffff00000001000000000000000000000000ffffffffffffffffffffffff", 16);
    private static final BigInteger B = new BigInteger(
            "5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b", 16);

    private RenderCrypto() {}

    // ---- Key agreement ---------------------------------------------------------------

    private static volatile ECParameterSpec p256;

    static ECParameterSpec p256() {
        ECParameterSpec s = p256;
        if (s != null) return s;
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
            g.initialize(new ECGenParameterSpec("secp256r1"));
            return p256 = ((ECPublicKey) g.generateKeyPair().getPublic()).getParams();
        } catch (Exception e) {
            throw new IllegalStateException("no P-256", e);
        }
    }

    static KeyPair generate(SecureRandom random) throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"), random);
        return g.generateKeyPair();
    }

    /** A private key from its scalar (the shared test vectors). */
    static PrivateKey privateKey(BigInteger d) throws Exception {
        return KeyFactory.getInstance("EC").generatePrivate(new ECPrivateKeySpec(d, p256()));
    }

    static PrivateKey privateFromPkcs8(byte[] der) throws Exception {
        return KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(der));
    }

    /** 0x04 || X || Y, 65 bytes. */
    static byte[] encodePoint(PublicKey pub) {
        ECPoint w = ((ECPublicKey) pub).getW();
        byte[] out = new byte[POINT_BYTES];
        out[0] = 4;
        put32(w.getAffineX(), out, 1);
        put32(w.getAffineY(), out, 33);
        return out;
    }

    /** The peer's public key from 65 uncompressed bytes; null unless it is a point on P-256. */
    static PublicKey decodePoint(byte[] raw) {
        if (raw == null || raw.length != POINT_BYTES || raw[0] != 4) return null;
        BigInteger x = new BigInteger(1, java.util.Arrays.copyOfRange(raw, 1, 33));
        BigInteger y = new BigInteger(1, java.util.Arrays.copyOfRange(raw, 33, 65));
        if (x.compareTo(P) >= 0 || y.compareTo(P) >= 0) return null;
        // y^2 == x^3 - 3x + b (mod p): an invalid-curve point must never reach the key agreement.
        BigInteger lhs = y.modPow(BigInteger.valueOf(2), P);
        BigInteger rhs = x.modPow(BigInteger.valueOf(3), P).subtract(x.multiply(BigInteger.valueOf(3))).add(B).mod(P);
        if (!lhs.equals(rhs)) return null;
        try {
            return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(new ECPoint(x, y), p256()));
        } catch (Exception e) {
            return null;
        }
    }

    /** The render key, as the hub's {@code derive()}: either side, own private + the other's public. */
    static byte[] derive(PrivateKey own, PublicKey peer, String screenId, byte[] kioskPub, byte[] hubPub)
            throws Exception {
        KeyAgreement ka = KeyAgreement.getInstance("ECDH");
        ka.init(own);
        ka.doPhase(peer, true);
        byte[] shared = ka.generateSecret();
        byte[] id = screenId.getBytes(StandardCharsets.UTF_8);
        byte[] info = concat(HKDF_INFO, id, new byte[]{'\n'}, kioskPub, hubPub);
        return hkdf(HKDF_SALT, shared, info, KEY_BYTES);
    }

    /** RFC 5869 HKDF-SHA256 (length <= 32: one block is enough here, but this handles more). */
    static byte[] hkdf(byte[] salt, byte[] ikm, byte[] info, int length) throws Exception {
        byte[] prk = hmac(salt, ikm);
        byte[] out = new byte[length];
        byte[] t = new byte[0];
        int pos = 0;
        for (int i = 1; pos < length; i++) {
            t = hmac(prk, concat(t, info, new byte[]{(byte) i}));
            int n = Math.min(t.length, length - pos);
            System.arraycopy(t, 0, out, pos, n);
            pos += n;
        }
        return out;
    }

    // ---- MACs ----------------------------------------------------------------------

    static String requestMac(byte[] key, String method, String path, byte[] body, String boot, long seq, long ts) {
        return hex(hmac(key, (SCHEME + "-1\n" + method + "\n" + path + "\n" + sha256hex(body) + "\n" + boot
                + "\n" + seq + "\n" + ts).getBytes(StandardCharsets.UTF_8)));
    }

    static String responseMac(byte[] key, String boot, long seq, byte[] body) {
        return hex(hmac(key, (SCHEME + "-1-resp\n" + boot + "\n" + seq + "\n" + sha256hex(body))
                .getBytes(StandardCharsets.UTF_8)));
    }

    /** Constant-time compare of two hex MACs (case-sensitive: the hub sends lower case). */
    static boolean macEquals(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.US_ASCII), b.getBytes(StandardCharsets.US_ASCII));
    }

    // ---- bytes -----------------------------------------------------------------------

    static byte[] hmac(byte[] key, byte[] msg) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(key, "HmacSHA256"));
            return m.doFinal(msg);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String sha256hex(byte[] b) {
        try {
            return hex(MessageDigest.getInstance("SHA-256").digest(b));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(Character.forDigit((x >> 4) & 15, 16)).append(Character.forDigit(x & 15, 16));
        return sb.toString();
    }

    static byte[] unhex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return out;
    }

    static String b64url(byte[] b) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    /** Unpadded (or padded) base64url, or null. */
    static byte[] unb64url(String s) {
        if (s == null || !s.matches("[A-Za-z0-9_-]+={0,2}")) return null;
        try {
            return Base64.getUrlDecoder().decode(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static void put32(BigInteger v, byte[] out, int off) {
        byte[] b = v.toByteArray();
        int n = Math.min(b.length, 32);
        System.arraycopy(b, b.length - n, out, off + 32 - n, n);
    }

    static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) n += p.length;
        byte[] out = new byte[n];
        int pos = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, pos, p.length);
            pos += p.length;
        }
        return out;
    }
}
