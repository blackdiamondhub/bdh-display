package com.blackdiamondlodge.display;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;

/**
 * Plain-JVM tests for {@link RenderCrypto}. The vectors are the hub's (wallscreens/tests/test_render.py),
 * computed with the hub's own render.py functions: the same hex on both sides proves the two match.
 */
public final class RenderCryptoTest {
    private static int passed;

    static final String KIOSK_PUB = "040217e617f0b6443928278f96999e69a23a4f2c152bdf6d6cdf66e5b80282d4ed"
            + "194a7debcb97712d2dda3ca85aa8765a56f45fc758599652f2897c65306e5794";
    static final String HUB_PUB = "04d65a93977caa3d1b081852ff57a79e465f1660577304baead505dd3a48589cf3"
            + "50185e895372df6221ea3a137557e473fddb6755f05bd507c3c533fce9c91285";
    static final String KEY = "ef154f6fdd1595b5820f783902a49066306e393db50373640b61b04f53a0f680";
    static final String SCREEN = "0123456789abcdef";
    static final String BOOT = "00000000-0000-4000-8000-000000000001";
    static final String PATH = "/wall-screens/device/render/";
    /** A full v1 sample that carries a hub nonce; RenderClientTest checks the builder makes exactly this. */
    static final String BODY_N = "{\"v\":1,\"boot_id\":\"00000000-0000-4000-8000-000000000001\",\"seq\":8,"
            + "\"ts\":1796600030,\"hub_nonce\":\"AAAAAAAAAAAAAAAAAAAAAA\",\"age_ms\":1500,\"uptime_s\":3600,"
            + "\"screen_on\":true,\"visible\":true,\"frame_age_s\":1,\"main_stall_s\":0,\"fault_lines\":2,"
            + "\"fault_kinds\":[\"gsl_proto\",\"egl_swap\"],\"fault_inherited\":false,\"log_ok\":true,"
            + "\"log_lines\":40,\"stall_kills\":0}";

    public static void main(String[] args) throws Exception {
        byte[] k = new byte[32];
        for (int i = 0; i < 32; i++) k[i] = (byte) i;

        // HMAC vectors shared with the hub.
        eq("request mac", RenderCrypto.requestMac(k, "POST", PATH, "{\"v\":1}".getBytes(StandardCharsets.UTF_8),
                BOOT, 7, 1796600000L), "846b3f07f965bc31c736128cf97cacf4adebe3e316afd462db6aed078f628102");
        eq("response mac", RenderCrypto.responseMac(k, BOOT, 7, "{\"restart_frozen\": true}".getBytes(StandardCharsets.UTF_8)),
                "c5efa708816ec8b7db30d79628c98069df3204e9f2f7e360b51a22c93b2cc29a");
        eq("request mac, body with hub_nonce", RenderCrypto.requestMac(k, "POST", PATH,
                BODY_N.getBytes(StandardCharsets.UTF_8), BOOT, 8, 1796600030L),
                "a6862a97fe8d98cfe97a13ef6f0e01d575c37ce1bb462330ece1d791048cd698");
        eq("response mac, reply with hub_nonce", RenderCrypto.responseMac(k, BOOT, 8,
                "{\"restart_frozen\": false, \"hub_nonce\": \"AAAAAAAAAAAAAAAAAAAAAA\"}".getBytes(StandardCharsets.UTF_8)),
                "b156073013135e2146492f804e96aef4e37ac1b95bc59dcf80b52533f38dc1ad");
        // Mutation controls: every signed field changes the MAC.
        String base = RenderCrypto.requestMac(k, "POST", PATH, BODY_N.getBytes(StandardCharsets.UTF_8), BOOT, 8, 1796600030L);
        eq("mac covers path", base.equals(RenderCrypto.requestMac(k, "POST", "/wall-screens/device/check-in/",
                BODY_N.getBytes(StandardCharsets.UTF_8), BOOT, 8, 1796600030L)), false);
        eq("mac covers body", base.equals(RenderCrypto.requestMac(k, "POST", PATH,
                BODY_N.replace("\"seq\":8", "\"seq\":9").getBytes(StandardCharsets.UTF_8), BOOT, 8, 1796600030L)), false);
        eq("mac covers seq", base.equals(RenderCrypto.requestMac(k, "POST", PATH,
                BODY_N.getBytes(StandardCharsets.UTF_8), BOOT, 9, 1796600030L)), false);
        eq("mac covers ts", base.equals(RenderCrypto.requestMac(k, "POST", PATH,
                BODY_N.getBytes(StandardCharsets.UTF_8), BOOT, 8, 1796600031L)), false);
        eq("mac equals", RenderCrypto.macEquals(base, base), true);
        eq("mac case-sensitive", RenderCrypto.macEquals(base, base.toUpperCase()), false);
        eq("mac null", RenderCrypto.macEquals(null, base), false);

        // ECDH + HKDF vectors shared with the hub: both sides reach the same key.
        PrivateKey kiosk = RenderCrypto.privateKey(new BigInteger("11".repeat(32), 16));
        PrivateKey hub = RenderCrypto.privateKey(new BigInteger("22".repeat(32), 16));
        byte[] kp = RenderCrypto.unhex(KIOSK_PUB), hp = RenderCrypto.unhex(HUB_PUB);
        PublicKey kPub = RenderCrypto.decodePoint(kp), hPub = RenderCrypto.decodePoint(hp);
        eq("kiosk pub on curve", kPub != null, true);
        eq("hub pub on curve", hPub != null, true);
        eq("kiosk pub round trip", RenderCrypto.hex(RenderCrypto.encodePoint(kPub)), KIOSK_PUB);
        eq("kiosk derives", RenderCrypto.hex(RenderCrypto.derive(kiosk, hPub, SCREEN, kp, hp)), KEY);
        eq("hub derives", RenderCrypto.hex(RenderCrypto.derive(hub, kPub, SCREEN, kp, hp)), KEY);
        // The key is bound to the screen id and to both public keys.
        eq("bound to screen", RenderCrypto.hex(RenderCrypto.derive(kiosk, hPub, "0123456789abcdee", kp, hp)).equals(KEY), false);
        eq("bound to order", RenderCrypto.hex(RenderCrypto.derive(kiosk, hPub, SCREEN, hp, kp)).equals(KEY), false);

        // Points that are not on P-256 never reach KeyAgreement.
        byte[] bad = kp.clone();
        bad[64] ^= 1;
        eq("off curve", RenderCrypto.decodePoint(bad), null);
        byte[] compressed = kp.clone();
        compressed[0] = 2;
        eq("compressed prefix", RenderCrypto.decodePoint(compressed), null);
        eq("short", RenderCrypto.decodePoint(java.util.Arrays.copyOf(kp, 64)), null);
        eq("null", RenderCrypto.decodePoint(null), null);
        byte[] big = new byte[65];
        big[0] = 4;
        java.util.Arrays.fill(big, 1, 65, (byte) 0xff); // x, y >= p
        eq("coordinates >= p", RenderCrypto.decodePoint(big), null);

        // A fresh pair encodes to 65 bytes, survives PKCS#8 storage, and agrees with a peer.
        SecureRandom r = new SecureRandom();
        KeyPair a = RenderCrypto.generate(r), b = RenderCrypto.generate(r);
        byte[] ap = RenderCrypto.encodePoint(a.getPublic()), bp = RenderCrypto.encodePoint(b.getPublic());
        eq("fresh pub shape", ap.length == 65 && ap[0] == 4, true);
        PrivateKey stored = RenderCrypto.privateFromPkcs8(RenderCrypto.unb64url(RenderCrypto.b64url(a.getPrivate().getEncoded())));
        eq("fresh agree", RenderCrypto.hex(RenderCrypto.derive(stored, RenderCrypto.decodePoint(bp), SCREEN, ap, bp)),
                RenderCrypto.hex(RenderCrypto.derive(b.getPrivate(), RenderCrypto.decodePoint(ap), SCREEN, ap, bp)));

        // RFC 5869 test case 1 (HKDF-SHA256).
        byte[] ikm = new byte[22];
        java.util.Arrays.fill(ikm, (byte) 0x0b);
        eq("rfc5869 #1", RenderCrypto.hex(RenderCrypto.hkdf(RenderCrypto.unhex("000102030405060708090a0b0c"), ikm,
                RenderCrypto.unhex("f0f1f2f3f4f5f6f7f8f9"), 42)),
                "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865");

        eq("b64url strict", RenderCrypto.unb64url("a+b/"), null);
        eq("b64url unpadded", RenderCrypto.hex(RenderCrypto.unb64url("AQI")), "0102");
        System.out.println("RenderCryptoTest: " + passed + " passed");
    }

    static void eq(String what, Object got, Object want) {
        if (got == null ? want != null : !got.equals(want)) {
            System.err.println("FAIL " + what + ": got " + got + ", want " + want);
            System.exit(1);
        }
        passed++;
    }
}
