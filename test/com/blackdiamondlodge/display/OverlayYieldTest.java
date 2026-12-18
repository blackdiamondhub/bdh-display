package com.blackdiamondlodge.display;

/** Plain-JVM tests (no JUnit); run by build.sh. Exits non-zero on the first failure. */
public final class OverlayYieldTest {
    private static int passed;
    private static final String HUB = "http://192.168.1.179:8000";
    private static final String APP = HUB + "/apps/weather/weather/";
    /** What onPageStarted reports for a redeemed voice "open" (seen on the Android 9 display). */
    private static final String LANDED = APP + OverlayYield.MARKER;

    public static void main(String[] args) {
        paths();
        ordinaryLoadsDontYield();
        alertOpenClose();
        voiceOpen();
        refusedOrSuperseded();
        orderings();
        System.out.println("OverlayYieldTest: " + passed + " passed");
    }

    private static void paths() {
        eq("absolute", OverlayYield.path(HUB + "/apps/weather/?x=1#y"), "/apps/weather/");
        eq("host only", OverlayYield.path(HUB), "/");
        eq("relative", OverlayYield.path("/hub/api/assist/abc/?nav=1"), "/hub/api/assist/abc/");
        eq("null", OverlayYield.path(null), null);
        eq("marker", OverlayYield.hasMarker(LANDED), true);
        eq("marker after a query", OverlayYield.hasMarker(APP + "?a=1#bdh-assist"), true);
        eq("no marker", OverlayYield.hasMarker(APP), false);
        eq("another fragment", OverlayYield.hasMarker(APP + "#bdh-assistx"), false);
        eq("null url", OverlayYield.hasMarker(null), false);
    }

    /** A reload, the screensaver going home, a hub self-reload: the overlay stays up. */
    private static void ordinaryLoadsDontYield() {
        OverlayYield y = new OverlayYield();
        eq("reload mid-conversation", y.pageStarted(HUB + "/", true), false);
        y.pageStarted(HUB + "/apps/cameras/", true);
        y.pageStarted(HUB + "/", true);  // the screensaver returns home
        eq("screensaver navigation mid-conversation", y.yielded(), false);
        y.pageStarted(HUB + "/?reload=1", true);
        eq("self-reload", y.yielded(), false);
        y.pageStarted(APP, true);
        eq("ordinary visit to an app page", y.yielded(), false);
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

    /** A redeemed voice "open" yields while its page is up, reloads included. */
    private static void voiceOpen() {
        OverlayYield y = new OverlayYield();
        y.pageStarted(APP, true);  // already on the page the open goes to
        eq("successful redirect yields", y.pageStarted(LANDED, true), true);
        eq("yielded", y.yielded(), true);
        // The kiosk strips the marker after load, so a reload reports the bare URL.
        y.pageStarted(APP, true);
        eq("reload of the action screen keeps it", y.yielded(), true);
        y.pageStarted(LANDED, true);
        eq("reload before the strip keeps it", y.yielded(), true);
        y.pageStarted(HUB + "/apps/weather/weather", true);
        eq("same path, no slash", y.yielded(), true);
        y.alert(true);
        y.alert(false);
        eq("an alert over it closes back to the yield", y.yielded(), true);
        y.pageStarted(HUB + "/", true);  // the user (or the saver) goes home
        eq("leaving the action screen ends it", y.yielded(), false);

        y = new OverlayYield();
        y.pageStarted(LANDED, true);
        y.conversationOver();
        eq("conversation over ends it", y.yielded(), false);
        y.pageStarted(APP, true);
        eq("a reload in the next conversation doesn't bring it back", y.yielded(), false);

        y = new OverlayYield();
        eq("a marked page with no conversation doesn't yield", y.pageStarted(LANDED, false), false);
        eq("not yielded", y.yielded(), false);
    }

    /**
     * The reviewer's cases. WebView never reports the ticket URL itself (the 302
     * goes straight to the target), so a refused ticket's bounce back and an
     * ordinary load that supersedes the ticket request both look like any page
     * start: no marker, no yield, and nothing left latched for later reloads.
     */
    private static void refusedOrSuperseded() {
        OverlayYield y = new OverlayYield();
        y.pageStarted(APP, true);
        // Refused (expired/ended/elsewhere): the hub sends the screen back to the Referer.
        eq("refused ticket back to the referrer", y.pageStarted(APP, true), false);
        y.pageStarted(APP, true);
        eq("and its reload", y.yielded(), false);
        // Refused with no usable Referer: home.
        eq("refused ticket back home", y.pageStarted(HUB + "/", true), false);
        // The screensaver (or a hub self-reload) supersedes the ticket request.
        eq("superseded by the saver going home", y.pageStarted(HUB + "/", true), false);
        eq("superseded by a self-reload", y.pageStarted(HUB + "/?reload=1", true), false);
        y.pageStarted(HUB + "/", true);
        eq("nothing latched for later reloads", y.yielded(), false);
        // Even a voice "open" whose ticket URL is reported (older WebViews) doesn't yield by itself.
        eq("the ticket URL is not the signal", y.pageStarted(HUB + "/hub/api/assist/tk/?nav=1", true), false);
        y.pageStarted(APP, true);
        eq("nor the page after it", y.yielded(), false);
    }

    /**
     * The only inputs are UI-thread callbacks; their order relative to the
     * conversation going idle, and the ordinary load before or after the landing.
     */
    private static void orderings() {
        // Landing, then the conversation ends.
        OverlayYield y = new OverlayYield();
        y.pageStarted(LANDED, true);
        y.conversationOver();
        eq("landing then idle", y.yielded(), false);
        // The conversation ends, then the (marked) page lands: no yield.
        y = new OverlayYield();
        y.conversationOver();
        eq("idle then landing", y.pageStarted(LANDED, false), false);
        // An ordinary load to another page right after the landing ends it.
        y = new OverlayYield();
        y.pageStarted(LANDED, true);
        y.pageStarted(HUB + "/apps/timers/timers/", true);
        eq("landing then another page", y.yielded(), false);
        // An ordinary load just before the landing doesn't stop it.
        y = new OverlayYield();
        y.pageStarted(HUB + "/", true);
        y.pageStarted(LANDED, true);
        eq("another page then landing", y.yielded(), true);
        // A second voice "open" to another app moves the yield there.
        y.pageStarted(HUB + "/apps/timers/timers/#bdh-assist", true);
        y.pageStarted(HUB + "/apps/timers/timers/", true);
        eq("second open, reload", y.yielded(), true);
        y.pageStarted(APP, true);
        eq("first app no longer yields", y.yielded(), false);
    }

    private static void eq(String what, Object got, Object want) {
        if (got == null ? want != null : !got.equals(want)) {
            System.err.println("FAIL " + what + ": got " + got + ", want " + want);
            System.exit(1);
        }
        passed++;
    }
}