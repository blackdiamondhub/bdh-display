package com.blackdiamondlodge.display;

/** Plain-JVM tests (no JUnit); run by build.sh. Exits non-zero on the first failure. */
public final class OverlayYieldTest {
    private static int passed;
    private static final String HUB = "http://192.168.1.179:8000";

    public static void main(String[] args) {
        paths();
        ordinaryLoadsDontYield();
        alertOpenClose();
        voiceOpen();
        System.out.println("OverlayYieldTest: " + passed + " passed");
    }

    private static void paths() {
        eq("absolute", OverlayYield.path(HUB + "/apps/weather/?x=1#y"), "/apps/weather/");
        eq("host only", OverlayYield.path(HUB), "/");
        eq("relative", OverlayYield.path("/hub/api/assist/abc/?nav=1"), "/hub/api/assist/abc/");
        eq("null", OverlayYield.path(null), null);
        eq("assist", OverlayYield.isAssistOpen(HUB + "/hub/api/assist/T0k3n/?nav=1"), true);
        eq("not assist", OverlayYield.isAssistOpen(HUB + "/hub/api/assistant/"), false);
    }

    /** A reload, the screensaver going home, a hub self-reload: the overlay stays up. */
    private static void ordinaryLoadsDontYield() {
        OverlayYield y = new OverlayYield();
        y.pageStarted(HUB + "/", true);
        y.pageFinished(HUB + "/");
        eq("reload mid-conversation", y.yielded(), false);
        y.pageStarted(HUB + "/apps/cameras/", true);
        y.pageFinished(HUB + "/apps/cameras/");
        y.pageStarted(HUB + "/", true);  // the screensaver returns home
        y.pageFinished(HUB + "/");
        eq("screensaver navigation mid-conversation", y.yielded(), false);
        y.pageStarted(HUB + "/?reload=1", true);
        eq("self-reload", y.yielded(), false);
    }

    /** Alerts hide the overlay; closing brings it back; a new document resets the old one's alert. */
    private static void alertOpenClose() {
        OverlayYield y = new OverlayYield();
        y.alert(true);
        eq("alert open", y.yielded(), true);
        y.alert(false);
        eq("alert closed: back", y.yielded(), false);
        y.alert(true);
        y.pageStarted(HUB + "/", true);
        eq("page load drops the old document's alert", y.yielded(), false);
        eq("alert flag reset", y.alert(), false);
    }

    /** A voice "open" (the assist ticket) yields while its page is up, reloads included. */
    private static void voiceOpen() {
        OverlayYield y = new OverlayYield();
        y.pageStarted(HUB + "/hub/api/assist/tk/?nav=1", true);
        eq("ticket yields at once", y.yielded(), true);
        y.pageStarted(HUB + "/apps/weather/", true);  // the redirect
        eq("redirect keeps it", y.yielded(), true);
        y.pageFinished(HUB + "/apps/weather/");
        eq("landed", y.action(), true);
        y.pageStarted(HUB + "/apps/weather/", true);  // the app page reloads itself
        y.pageFinished(HUB + "/apps/weather/");
        eq("reload of the action screen keeps it", y.yielded(), true);
        y.alert(true);
        y.alert(false);
        eq("an alert over it closes back to the yield", y.yielded(), true);
        y.pageStarted(HUB + "/", true);  // the user (or the saver) goes home
        eq("leaving the action screen ends it", y.yielded(), false);

        y = new OverlayYield();
        y.pageStarted(HUB + "/hub/api/assist/tk/?nav=1", true);
        y.pageFinished(HUB + "/apps/weather");
        y.conversationOver();
        eq("conversation over ends it", y.yielded(), false);
        y.pageStarted(HUB + "/apps/weather/", true);
        eq("and it stays over", y.yielded(), false);

        y = new OverlayYield();
        y.pageStarted(HUB + "/hub/api/assist/tk/?nav=1", false);
        eq("a ticket with no conversation doesn't yield", y.yielded(), false);

        // Trailing slash differences are the same page.
        y = new OverlayYield();
        y.pageStarted(HUB + "/hub/api/assist/tk/", true);
        y.pageFinished(HUB + "/apps/weather/");
        y.pageStarted(HUB + "/apps/weather", true);
        eq("same path, no slash", y.yielded(), true);
    }

    private static void eq(String what, Object got, Object want) {
        if (got == null ? want != null : !got.equals(want)) {
            System.err.println("FAIL " + what + ": got " + got + ", want " + want);
            System.exit(1);
        }
        passed++;
    }
}
