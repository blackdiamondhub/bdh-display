package com.blackdiamondlodge.display;

/** Plain-JVM tests (no JUnit); run by build.sh. Exits non-zero on the first failure. */
public final class AssistantSwitchTest {
    private static int passed;

    public static void main(String[] args) {
        AssistantSwitch s = new AssistantSwitch();
        eq("on by default", s.allowsListen(), true);
        eq("turn off changes", s.set(false), true);
        eq("off blocks listening", s.allowsListen(), false);
        eq("off is off", s.off(), true);
        // Only the assistant: doorbell talk-back keeps the mic.
        eq("talk while off", s.allowsTalk(), true);
        eq("again off: no change", s.set(false), false);
        eq("turn on changes", s.set(true), true);
        eq("on allows listening", s.allowsListen(), true);
        eq("talk while on", s.allowsTalk(), true);

        eq("kiosk off", AssistantSwitch.fromKiosk(
                "{\"apps\": {\"cams\": \"http://h:9100\"}, \"assistant\": {\"enabled\": false}}"), false);
        eq("kiosk on", AssistantSwitch.fromKiosk(
                "{\"apps\": {\"voice\": \"http://h:9110\"}, \"assistant\": {\"enabled\": true}}"), true);
        eq("old hub", AssistantSwitch.fromKiosk("{\"apps\": {\"voice\": \"http://h:9110\"}}"), null);
        eq("other enabled field ignored", AssistantSwitch.fromKiosk(
                "{\"x\": {\"enabled\": false}, \"apps\": {}}"), null);
        eq("null", AssistantSwitch.fromKiosk(null), null);

        String off = "{\"type\": \"config\", \"listen\": false, \"assistant_off\": true}";
        eq("off message", AssistantSwitch.offMessage(off), true);
        eq("listen off is not the switch", AssistantSwitch.offMessage("{\"type\":\"config\",\"listen\":false}"), false);
        eq("wake is not off", AssistantSwitch.offMessage("{\"type\":\"wake\",\"assistant_off\":true}"), false);

        // The mic opens only after the app's hello; a refusal never opens it.
        eq("hello opens", AssistantSwitch.opensMic(
                "{\"type\": \"hello\", \"words\": [\"hey_jarvis\"], \"threshold\": 0.5}"), true);
        eq("switched off never opens", AssistantSwitch.opensMic(off), false);
        eq("listen off never opens", AssistantSwitch.opensMic("{\"type\":\"config\",\"listen\":false}"), false);
        eq("ping first never opens", AssistantSwitch.opensMic("{\"type\":\"ping\"}"), false);
        eq("nothing never opens", AssistantSwitch.opensMic(null), false);

        System.out.println("AssistantSwitchTest: " + passed + " passed");
    }

    private static void eq(String what, Object got, Object want) {
        if (got == null ? want != null : !got.equals(want)) {
            System.err.println("FAIL " + what + ": got " + got + ", want " + want);
            System.exit(1);
        }
        passed++;
    }
}
