package com.blackdiamondlodge.display;

import com.blackdiamondlodge.display.AssistantOverlayState.Mode;

/** Plain-JVM tests (no JUnit); run by build.sh. Exits non-zero on the first failure. */
public final class AssistantOverlayStateTest {
    private static int passed;

    public static void main(String[] args) {
        ordering();
        wakeTimeout();
        drainRule();
        wireSnapshot();
        endAndFade();
        reducedMotion();
        offlineAndError();
        lostStopYield();
        captions();
        System.out.println("AssistantOverlayStateTest: " + passed + " passed");
    }

    /** Wake swells, then listening -> thinking -> speaking -> end -> idle. */
    private static void ordering() {
        AssistantOverlayState s = new AssistantOverlayState();
        eq("idle at start", s.mode(), Mode.IDLE);
        eq("idle hidden", s.visible(0), false);
        s.wake(1000);
        eq("wake", s.mode(), Mode.WAKE);
        eq("wake status", s.status(), "Getting ready\u2026");
        eq("wake mic on", s.micActive(), true);
        // The app says listening during the swell: the swell finishes first.
        s.wire("listening", s.audible(), 1200);
        eq("swell not cut by listening", s.mode(), Mode.WAKE);
        s.tick(1000 + AssistantOverlayState.WAKE_MS - 1);
        eq("still swelling", s.mode(), Mode.WAKE);
        s.tick(1000 + AssistantOverlayState.WAKE_MS);
        eq("listening after swell", s.mode(), Mode.LISTENING);
        eq("listening moves", s.moving(2000), true);
        s.wire("thinking", s.audible(), 3000);
        eq("thinking", s.mode(), Mode.THINKING);
        eq("thinking mic off", s.micActive(), false);
        s.wire("speaking", s.audible(), 4000);
        eq("speaking", s.mode(), Mode.SPEAKING);
        s.wire("idle", s.audible(), 6000);
        eq("idle -> end", s.mode(), Mode.END);
        s.conversationEnd("done", null, 6010);
        eq("plain end stays end", s.mode(), Mode.END);
        eq("unknown wire ignored", wireUnknown(), Mode.LISTENING);

        // Thinking during the swell cuts it short.
        AssistantOverlayState t = new AssistantOverlayState();
        t.wake(0);
        t.wire("thinking", t.audible(), 300);
        eq("thinking cuts swell", t.mode(), Mode.THINKING);

        // A second wake mid-conversation doesn't restart it.
        t.wake(400);
        eq("wake ignored while active", t.mode(), Mode.THINKING);

        // No wake (talk started elsewhere): a wire state alone shows the overlay.
        AssistantOverlayState u = new AssistantOverlayState();
        u.wire("listening", u.audible(), 0);
        eq("wire alone shows", u.mode(), Mode.LISTENING);
        u.wire("idle", u.audible(), 10);
        eq("listening -> idle ends", u.mode(), Mode.END);
        AssistantOverlayState v = new AssistantOverlayState();
        v.wire("idle", v.audible(), 0);
        eq("idle from idle stays idle", v.mode(), Mode.IDLE);
    }

    private static Mode wireUnknown() {
        AssistantOverlayState s = new AssistantOverlayState();
        s.wire("listening", s.audible(), 0);
        s.wire("dancing", s.audible(), 1);
        return s.mode();
    }

    /** The assistant is off: the app never answers a wake, so the overlay ends quietly. */
    private static void wakeTimeout() {
        AssistantOverlayState s = new AssistantOverlayState();
        s.wake(0);
        s.tick(AssistantOverlayState.WAKE_MS);
        eq("listening (no wire yet)", s.mode(), Mode.LISTENING);
        eq("next change = timeout", s.nextChangeMs(AssistantOverlayState.WAKE_MS),
                AssistantOverlayState.WAKE_TIMEOUT_MS - AssistantOverlayState.WAKE_MS);
        s.tick(AssistantOverlayState.WAKE_TIMEOUT_MS - 1);
        eq("before timeout", s.mode(), Mode.LISTENING);
        s.tick(AssistantOverlayState.WAKE_TIMEOUT_MS);
        eq("timeout -> end", s.mode(), Mode.END);

        AssistantOverlayState t = new AssistantOverlayState();
        t.wake(0);
        t.wire("listening", t.audible(), 100);
        t.tick(AssistantOverlayState.WAKE_MS);
        t.tick(60_000);
        eq("answered wake never times out", t.mode(), Mode.LISTENING);
        eq("no timer when answered", t.nextChangeMs(60_000), -1L);
    }

    /** Don't flip back to the mic wave (or end) while the reply is still audibly draining. */
    private static void drainRule() {
        AssistantOverlayState s = speaking();
        s.playback(true, 5000);
        s.wire("listening", s.audible(), 5100);
        eq("listening waits for drain", s.mode(), Mode.SPEAKING);
        s.playback(true, 5200);
        eq("still draining", s.mode(), Mode.SPEAKING);
        s.playback(false, 5400);
        eq("drained -> listening", s.mode(), Mode.LISTENING);

        s = speaking();
        s.playback(true, 5000);
        s.wire("thinking", s.audible(), 5100);
        eq("thinking waits for drain", s.mode(), Mode.SPEAKING);
        s.playback(false, 5300);
        eq("drained -> thinking", s.mode(), Mode.THINKING);

        s = speaking();
        s.playback(true, 5000);
        s.wire("idle", s.audible(), 5100);
        eq("idle waits for drain", s.mode(), Mode.SPEAKING);
        // speak_stop: the player flushes and reports silence at once.
        s.playback(false, 5150);
        eq("flush -> end now", s.mode(), Mode.END);

        s = speaking();
        s.playback(true, 5000);
        s.wire("speaking", s.audible(), 5100);
        eq("speaking again stays", s.mode(), Mode.SPEAKING);
        s.playback(false, 5200);
        eq("drain while wire speaking stays", s.mode(), Mode.SPEAKING);

        // Silence before the wire changes: the change applies at once.
        s = speaking();
        s.playback(false, 5000);
        s.wire("listening", s.audible(), 5100);
        eq("silent -> listening now", s.mode(), Mode.LISTENING);

        // conversation_end tears playback down: no waiting.
        s = speaking();
        s.playback(true, 5000);
        s.conversationEnd("done", null, 5100);
        eq("conversation_end ends while audible", s.mode(), Mode.END);
        eq("teardown clears audible", s.audible(), false);
    }

    /**
     * A wire state applies against playback as it is now, not as the last frame
     * saw it: audio queued since (no frame in between) still holds the reply.
     */
    private static void wireSnapshot() {
        AssistantOverlayState s = speaking();
        s.playback(false, 1000);  // the last frame: nothing queued yet
        // speak_start + audio arrive, then the wire says idle before any frame runs.
        s.wire("idle", true, 1010);
        eq("queued audio holds speaking", s.mode(), Mode.SPEAKING);
        eq("snapshot taken", s.audible(), true);
        s.playback(false, 1400);
        eq("drained -> end", s.mode(), Mode.END);

        // And the other way: the frame saw audio, but it was flushed before the wire event.
        s = speaking();
        s.playback(true, 1000);
        s.wire("listening", false, 1010);
        eq("flushed audio doesn't hold", s.mode(), Mode.LISTENING);

        // Draining reply, wire listening, still audible at that moment.
        s = speaking();
        s.playback(true, 1000);
        s.wire("listening", true, 1500);
        eq("draining holds", s.mode(), Mode.SPEAKING);
    }

    private static AssistantOverlayState speaking() {
        AssistantOverlayState s = new AssistantOverlayState();
        s.wire("listening", s.audible(), 0);
        s.wire("speaking", s.audible(), 1000);
        return s;
    }

    /** End holds the last reply, fades, then hides. */
    private static void endAndFade() {
        AssistantOverlayState s = speaking();
        s.transcript(false, "It will snow tonight.", 1100);
        s.wire("idle", s.audible(), 2000);
        eq("end", s.mode(), Mode.END);
        eq("end status", s.status(), "Conversation ended");
        eq("end keeps reply", s.text(), "It will snow tonight.");
        eq("end role", s.role(), "Juniper");
        long hold = AssistantOverlayState.END_HOLD_MS, fade = AssistantOverlayState.FADE_MS;
        eq("full during hold", s.opacity(2000 + hold), 1f);
        near("half way through fade", s.opacity(2000 + hold + fade / 2), .5f, .01f);
        eq("next change = hold + fade", s.nextChangeMs(2000), hold + fade);
        eq("visible in fade", s.visible(2000 + hold + fade - 1), true);
        eq("end moves (settle)", s.moving(2000 + 10), true);
        s.tick(2000 + hold + fade - 1);
        eq("still end", s.mode(), Mode.END);
        s.tick(2000 + hold + fade);
        eq("idle after fade", s.mode(), Mode.IDLE);
        eq("hidden after fade", s.visible(2000 + hold + fade), false);
        eq("caption cleared", s.text(), null);
        eq("no timer when idle", s.nextChangeMs(5000), -1L);
        // A wake during the fade starts over.
        AssistantOverlayState t = speaking();
        t.wire("idle", t.audible(), 2000);
        t.wake(2000 + hold + 100);
        eq("wake during fade", t.mode(), Mode.WAKE);
        eq("wake clears caption", t.text(), null);
    }

    /** Reduced motion: fixed shapes, no fade, no frame loop. */
    private static void reducedMotion() {
        AssistantOverlayState s = speaking();
        s.setReduced(true);
        eq("reduced speaking still", s.moving(1100), false);
        s.wire("idle", s.audible(), 2000);
        long hold = AssistantOverlayState.END_HOLD_MS;
        eq("reduced: full during hold", s.opacity(2000 + hold - 1), 1f);
        eq("reduced: no fade", s.opacity(2000 + hold), 0f);
        eq("reduced: next change = hold", s.nextChangeMs(2000), hold);
        s.tick(2000 + hold);
        eq("reduced: idle after hold", s.mode(), Mode.IDLE);
    }

    private static void offlineAndError() {
        AssistantOverlayState s = new AssistantOverlayState();
        s.wake(0);
        s.conversationEnd("not_configured", "The voice assistant isn't set up yet.", 100);
        eq("not_configured -> offline", s.mode(), Mode.OFFLINE);
        eq("offline status", s.status(), "Juniper is unavailable");
        eq("offline shows app message", s.text(), "The voice assistant isn't set up yet.");
        eq("offline no role", s.role(), null);
        eq("offline is a still line", s.moving(200), false);
        long notice = AssistantOverlayState.NOTICE_MS, fade = AssistantOverlayState.FADE_MS;
        // One timer to the fade's start (the notice is still), then the fade.
        eq("offline next change = fade start", s.nextChangeMs(100), notice);
        eq("offline still just before the fade", s.moving(100 + notice - 1), false);
        eq("offline fade timer", s.nextChangeMs(100 + notice), fade);
        eq("offline fades at the end", s.moving(100 + notice + 1), true);
        s.tick(100 + notice + fade);
        eq("offline -> idle", s.mode(), Mode.IDLE);

        s = new AssistantOverlayState();
        s.wire("listening", s.audible(), 0);
        s.conversationEnd("busy", null, 100);
        eq("busy -> offline", s.mode(), Mode.OFFLINE);
        eq("busy default text", s.text(), AssistantOverlayState.OFFLINE_DEFAULT);

        s = new AssistantOverlayState();
        s.wire("listening", s.audible(), 0);
        s.wire("thinking", s.audible(), 50);
        s.wire("idle", s.audible(), 90);
        s.conversationEnd("error", "Sorry, I can't reach the assistant right now.", 100);
        eq("error with message", s.mode(), Mode.ERROR);
        eq("error status", s.status(), "Juniper couldn\u2019t answer");
        eq("error hint", s.text(), AssistantOverlayState.ERROR_HINT);
        // Transcripts don't overwrite a notice.
        s.transcript(false, "late words", 200);
        eq("notice keeps text", s.text(), AssistantOverlayState.ERROR_HINT);

        s = new AssistantOverlayState();
        s.conversationEnd("done", null, 0);
        eq("end with nothing shown stays idle", s.mode(), Mode.IDLE);
    }

    private static void lostStopYield() {
        AssistantOverlayState s = speaking();
        s.playback(true, 1100);
        s.lost(1200);
        eq("socket lost -> offline", s.mode(), Mode.OFFLINE);
        eq("lost clears audible", s.audible(), false);
        AssistantOverlayState idle = new AssistantOverlayState();
        idle.lost(0);
        eq("lost while idle stays idle", idle.mode(), Mode.IDLE);
        AssistantOverlayState w = new AssistantOverlayState();
        w.wake(0);
        w.lost(10);
        eq("lost during wake -> offline", w.mode(), Mode.OFFLINE);

        s = speaking();
        s.transcript(false, "x", 1100);
        s.stop(1200);
        eq("stop -> idle now", s.mode(), Mode.IDLE);
        eq("stop hides now", s.visible(1200), false);
        eq("stop clears caption", s.text(), null);

        s = speaking();
        s.setYielded(true);
        eq("yielded hides", s.visible(1100), false);
        eq("yielded doesn't animate", s.moving(1100), false);
        eq("yielded keeps state", s.mode(), Mode.SPEAKING);
        s.wire("thinking", s.audible(), 1200);
        eq("state follows while yielded", s.mode(), Mode.THINKING);
        s.setYielded(false);
        eq("back after yield", s.visible(1300), true);
    }

    private static void captions() {
        AssistantOverlayState s = new AssistantOverlayState();
        s.transcript(true, "ignored while idle", 0);
        eq("no caption while idle", s.text(), null);
        s.wake(0);
        eq("no caption at wake", s.text(), null);
        s.transcript(true, "What's the", 100);
        eq("partial user", s.text(), "What's the");
        eq("user role", s.role(), "You");
        s.transcript(true, "What's the weather?", 200);
        eq("final user", s.text(), "What's the weather?");
        s.transcript(false, "Sunny.", 300);
        eq("reply", s.text(), "Sunny.");
        eq("reply role", s.role(), "Juniper");
        s.transcript(false, "", 400);
        eq("empty hides card", s.text(), null);
        eq("empty clears role", s.role(), null);
    }

    private static void near(String what, float got, float want, float tol) {
        if (Math.abs(got - want) > tol) {
            System.err.println("FAIL " + what + ": got " + got + ", want " + want);
            System.exit(1);
        }
        passed++;
    }

    private static void eq(String what, Object got, Object want) {
        if (got == null ? want != null : !got.equals(want)) {
            System.err.println("FAIL " + what + ": got " + got + ", want " + want);
            System.exit(1);
        }
        passed++;
    }
}
