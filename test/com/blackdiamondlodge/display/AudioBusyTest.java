package com.blackdiamondlodge.display;

/** Plain-JVM tests (no JUnit); run by build.sh. Exits non-zero on the first failure. */
public final class AudioBusyTest {
    private static int passed;

    public static void main(String[] args) {
        eq("json idle", AudioBusy.json(false, false), "{\"talk\":false,\"conversation\":false}");
        eq("json both", AudioBusy.json(true, true), "{\"talk\":true,\"conversation\":true}");

        AudioBusy b = new AudioBusy();
        // The page starts out assuming idle, so idle isn't an event.
        eq("idle not sent", b.set(false, false), null);
        // Doorbell or camera talk-back starts: one event, repeats are not sent again.
        eq("talk starts", b.set(true, false), "{\"talk\":true,\"conversation\":false}");
        eq("talk repeat", b.set(true, false), null);
        // A conversation while talking (both busy), then talk-back's teardown.
        eq("conversation too", b.set(true, true), "{\"talk\":true,\"conversation\":true}");
        eq("talk ends", b.set(false, true), "{\"talk\":false,\"conversation\":true}");
        // The conversation ends: the page is told it is idle again.
        eq("idle again", b.set(false, false), "{\"talk\":false,\"conversation\":false}");
        eq("idle repeat", b.set(false, false), null);

        String js = AudioBusy.eventJs(AudioBusy.json(true, false));
        eq("event", js, "window.dispatchEvent(new CustomEvent('bdh-audio-busy',{detail:{\"talk\":true,\"conversation\":false}}))");

        System.out.println("AudioBusyTest: " + passed + " passed");
    }

    private static void eq(String what, Object got, Object want) {
        if (want == null ? got != null : !want.equals(got)) {
            throw new AssertionError(what + ": got " + got + ", want " + want);
        }
        passed++;
    }
}
