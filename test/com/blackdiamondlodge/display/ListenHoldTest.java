package com.blackdiamondlodge.display;

/** Plain-JVM tests (no JUnit); run by build.sh. Exits non-zero on the first failure. */
public final class ListenHoldTest {
    private static int passed;

    public static void main(String[] args) {
        ListenHold h = new ListenHold();
        eq("idle", h.active(0), false);
        eq("idle reason", h.reason(0), null);

        eq("hold", h.set("camera sound", 10, 1_000), true);
        eq("held", h.active(10_999), true);
        eq("reason", h.reason(5_000), "camera sound");
        eq("remaining", h.remainingMs(5_000), 6_000L);
        eq("expires", h.active(11_000), false);
        eq("no reason after expiry", h.reason(11_000), null);

        // Renewing pushes the end out; a page that stops renewing lets it lapse.
        h.set("camera sound", 10, 0);
        h.set("camera sound", 10, 8_000);
        eq("renewed", h.active(17_999), true);
        eq("lapsed", h.active(18_000), false);

        h.set("camera sound", 10, 0);
        eq("release", h.set("", 0, 1_000), false);
        eq("released", h.active(1_001), false);

        // A page can't make the display deaf for long.
        h.set("x", 1_000_000, 0);
        eq("capped", h.remainingMs(0), ListenHold.MAX_S * 1000L);
        eq("negative releases", h.set("x", -5, 0), false);

        eq("clean null", ListenHold.clean(null), "page");
        eq("clean junk", ListenHold.clean("<b>\"door\"</b>\n"), "bdoorb");
        eq("clean long", ListenHold.clean("a".repeat(100)).length(), 40);
        eq("clean empty", ListenHold.clean("{}"), "page");

        System.out.println("ListenHoldTest: " + passed + " passed");
    }

    private static void eq(String what, Object got, Object want) {
        if (got == null ? want != null : !got.equals(want)) {
            System.err.println("FAIL " + what + ": got " + got + ", want " + want);
            System.exit(1);
        }
        passed++;
    }
}
