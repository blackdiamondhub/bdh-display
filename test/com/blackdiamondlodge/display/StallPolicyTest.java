package com.blackdiamondlodge.display;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Plain-JVM tests for {@link StallPolicy}. Times are uptimeMillis. */
public final class StallPolicyTest {
    private static int passed;
    static final String BOOT = "11111111-2222-4333-8444-555555555555";
    static final List<Long> NONE = new ArrayList<>();
    static final long S = 1000;

    /** Sets every input: screen (interactive + display) and front (started + resumed + focus). */
    static void set(StallPolicy p, long t, Boolean screen, Boolean front) {
        p.event(t, StallPolicy.INTERACTIVE, screen);
        p.event(t, StallPolicy.DISPLAY, screen);
        p.event(t, StallPolicy.STARTED, front);
        p.event(t, StallPolicy.RESUMED, front);
        p.event(t, StallPolicy.FOCUS, front);
    }

    /** A policy that has been on and in front since {@code t} with the main looper answering. */
    static StallPolicy onSince(long t) {
        StallPolicy p = new StallPolicy();
        set(p, t, true, true);
        return p;
    }

    static String decide(StallPolicy p, long now) {
        return p.decide(now, 0, -1, true, BOOT, BOOT, NONE);
    }

    public static void main(String[] args) {
        screenState();
        thresholds();
        gates();
        cap();
        generations();
        transitionsBetweenPolls();
        foreground();
        noFalseKills();
        killPathRecheck();
        System.out.println("StallPolicyTest: " + passed + " passed");
    }

    static void screenState() {
        StallPolicy fresh = new StallPolicy();
        eq("nothing known yet", decide(fresh, 500 * S), StallPolicy.UNKNOWN);
        for (String in : new String[]{StallPolicy.INTERACTIVE, StallPolicy.DISPLAY, StallPolicy.STARTED,
                StallPolicy.RESUMED, StallPolicy.FOCUS}) {
            StallPolicy u = onSince(0);
            u.ping(100 * S);
            u.event(101 * S, in, null);
            eq("unknown " + in + " is not eligible", decide(u, 500 * S), StallPolicy.UNKNOWN);
            eq("unknown " + in + " eligibleSince", u.eligibleSince(), -1L);
        }
        StallPolicy off = new StallPolicy();
        set(off, 0, false, true);
        off.ping(0);
        eq("screen off never kills", decide(off, 500 * S), StallPolicy.OFF);
        eq("screen off", off.screenOn(), false);
        StallPolicy dispOff = onSince(0);
        dispOff.event(1, StallPolicy.DISPLAY, false);
        dispOff.ping(2);
        eq("display off (interactive) never kills", decide(dispOff, 500 * S), StallPolicy.OFF);
        StallPolicy hidden = new StallPolicy();
        set(hidden, 0, true, false);
        hidden.ping(0);
        eq("not in front never kills", decide(hidden, 500 * S), StallPolicy.HIDDEN);
        eq("not in front", hidden.inFront(), false);
        eq("eligible since", onSince(7 * S).eligibleSince(), 7 * S);
    }

    static void thresholds() {
        StallPolicy p = onSince(0);
        eq("grace", decide(p, 59 * S), StallPolicy.GRACE);
        long tok = p.ping(100 * S);
        eq("ping issued", tok > 0, true);
        eq("one ping at a time", p.ping(105 * S), -1L);
        eq("29 s silent", decide(p, 129 * S), StallPolicy.OK);
        eq("stall reported", p.stallMs(129 * S), 29_000L);
        eq("30 s silent kills", decide(p, 130 * S), StallPolicy.KILL);
        p.pong(tok);
        eq("answered", decide(p, 131 * S), StallPolicy.OK);
        eq("answered stall 0", p.stallMs(131 * S), 0L);
        long tok2 = p.ping(140 * S);
        p.pong(tok); // a stale pong doesn't answer the new ping
        eq("stale pong ignored", p.stallMs(180 * S), 40_000L);
        p.pong(tok2);
    }

    static void gates() {
        StallPolicy q = onSince(0);
        q.ping(100 * S);
        eq("process young", q.decide(140 * S, 100 * S, -1, true, BOOT, BOOT, NONE), StallPolicy.YOUNG);
        eq("renderer recovery in the last 60 s", q.decide(140 * S, 0, 90 * S, true, BOOT, BOOT, NONE), StallPolicy.RECOVERING);
        eq("recovery long ago", q.decide(140 * S, 0, 70 * S, true, BOOT, BOOT, NONE), StallPolicy.KILL);
        eq("setting off", q.decide(140 * S, 0, -1, false, BOOT, BOOT, NONE), StallPolicy.SETTING_OFF);
        eq("boot id unreadable", q.decide(140 * S, 0, -1, true, "", BOOT, NONE), StallPolicy.NO_BOOT);
        eq("boot id null", q.decide(140 * S, 0, -1, true, null, BOOT, NONE), StallPolicy.NO_BOOT);
    }

    static void cap() {
        StallPolicy q = onSince(0);
        q.ping(100 * S);
        List<Long> three = Arrays.asList(10 * S, 50 * S, 120 * S);
        eq("capped", q.decide(140 * S, 0, -1, true, BOOT, BOOT, three), StallPolicy.CAPPED);
        eq("another boot's ledger doesn't count", q.decide(140 * S, 0, -1, true, BOOT, "other", three), StallPolicy.KILL);
        long hourLater = 10 * S + StallPolicy.CAP_WINDOW_MS;
        StallPolicy later = onSince(hourLater - 200 * S);
        later.ping(hourLater - 40 * S);
        eq("oldest kill ages out", later.decide(hourLater, 0, -1, true, BOOT, BOOT, three), StallPolicy.KILL);
        eq("recent", StallPolicy.recent(hourLater, BOOT, BOOT, three).size(), 2);

        // A new process (new policy) reads the same ledger: the cap holds across instances.
        Mem ledger = new Mem();
        for (int i = 0; i < 3; i++) {
            StallPolicy fresh = onSince(0);
            fresh.ping(200 * S + i * S);
            long now = 240 * S + i * S;
            eq("kill " + i, fresh.decide(now, 0, -1, true, BOOT, ledger.boot, ledger.times), StallPolicy.KILL);
            eq("reserved " + i, StallPolicy.tryReserve(now, BOOT, ledger), true);
        }
        StallPolicy fourth = onSince(0);
        fourth.ping(300 * S);
        eq("fourth in the hour is capped", fourth.decide(340 * S, 0, -1, true, BOOT, ledger.boot, ledger.times), StallPolicy.CAPPED);
        eq("ledger round trip", StallPolicy.decode(StallPolicy.encode(ledger.times)), ledger.times);
        eq("ledger garbage", StallPolicy.decode("1,x,,3").toString(), "[1, 3]");

        Mem broken = new Mem();
        broken.fail = true;
        eq("failed commit", StallPolicy.tryReserve(500 * S, BOOT, broken), false);
        Mem throwing = new Mem();
        throwing.boom = true;
        eq("throwing commit", StallPolicy.tryReserve(500 * S, BOOT, throwing), false);
        eq("no boot id, no reservation", StallPolicy.tryReserve(500 * S, "", new Mem()), false);
        Mem other = new Mem();
        other.boot = "old-boot";
        other.times = new ArrayList<>(Arrays.asList(1L, 2L, 3L));
        StallPolicy.tryReserve(500 * S, BOOT, other);
        eq("new boot starts a new ledger", other.times.toString(), "[" + 500 * S + "]");
    }

    static void generations() {
        StallPolicy g = onSince(0);
        g.ping(100 * S);
        g.event(110 * S, StallPolicy.DISPLAY, false);
        eq("ping invalidated", g.stallMs(120 * S), -1L);
        g.event(200 * S, StallPolicy.DISPLAY, true);
        eq("grace restarts on wake", decide(g, 230 * S), StallPolicy.GRACE);
        eq("no ping yet in the new generation", g.stallMs(230 * S), -1L);
        eq("no ping, no kill after grace", decide(g, 270 * S), StallPolicy.OK);
        g.ping(260 * S);
        eq("new generation stall counted from its own ping", decide(g, 289 * S), StallPolicy.OK);
        eq("new generation stall", decide(g, 290 * S), StallPolicy.KILL);

        // The watchdog runs before the main looper after wake: the ping sent before sleep is never
        // answered, the screen reports on again, the main looper hasn't run yet. No kill.
        StallPolicy w = onSince(0);
        w.ping(100 * S);
        w.poll(100 * S + 1, false, false, 0);
        w.poll(500 * S, true, true, 0);
        eq("after wake, before main looper", decide(w, 500 * S), StallPolicy.GRACE);
        eq("old ping not counted", w.stallMs(531 * S), -1L);
        long wt = w.ping(500 * S);
        w.pong(wt);
        eq("after wake, main caught up", decide(w, 600 * S), StallPolicy.OK);

        // Same state reported again is not a change.
        StallPolicy same = onSince(0);
        long st = same.ping(100 * S);
        same.poll(110 * S, true, true, 0);
        set(same, 111 * S, true, true);
        eq("same state keeps the ping", same.stallMs(130 * S), 30_000L);
        same.pong(st);
    }

    /** Review HIGH 2: transitions the 2 s poll never sees must still restart the grace. */
    static void transitionsBetweenPolls() {
        // Off then on, both delivered by the display listener between two polls; the next poll sees "on"
        // as before. (afcc7ff only compared poll results: same state, so the old ping killed.)
        StallPolicy a = onSince(0);
        a.poll(98 * S, true, true, 0);
        a.ping(100 * S);
        a.event(110 * S, StallPolicy.DISPLAY, false);
        a.event(110 * S + 300, StallPolicy.DISPLAY, true);
        a.poll(132 * S, true, true, 0);
        eq("off-on between polls (display listener)", decide(a, 132 * S), StallPolicy.GRACE);
        // The same through the screen on/off broadcasts.
        StallPolicy b = onSince(0);
        b.ping(100 * S);
        b.event(110 * S, StallPolicy.INTERACTIVE, false);
        b.event(111 * S, StallPolicy.INTERACTIVE, true);
        b.poll(132 * S, true, true, 0);
        eq("off-on between polls (screen broadcast)", decide(b, 132 * S), StallPolicy.GRACE);
        // No listener event at all, but the device slept: suspend time jumped between two polls.
        StallPolicy c = onSince(0);
        c.poll(98 * S, true, true, 5 * S);
        c.ping(100 * S);
        c.poll(132 * S, true, true, 5 * S + 600 * S);
        eq("suspend between polls", decide(c, 132 * S), StallPolicy.GRACE);
        // A sub-second difference in the clocks is not a sleep.
        StallPolicy d = onSince(0);
        d.poll(98 * S, true, true, 5 * S);
        d.ping(100 * S);
        d.poll(130 * S, true, true, 5 * S + 400);
        eq("clock jitter is not a sleep", decide(d, 130 * S), StallPolicy.KILL);
    }

    /** Review HIGH 2: foreground is started + resumed + focused, from the activity callbacks. */
    static void foreground() {
        // An overlay (Connect's menu, a system dialog) pauses the activity and takes the focus.
        StallPolicy o = onSince(0);
        o.ping(100 * S);
        o.event(110 * S, StallPolicy.RESUMED, false);
        o.event(110 * S, StallPolicy.FOCUS, false);
        eq("overlay pause", decide(o, 140 * S), StallPolicy.HIDDEN);
        o.ping(141 * S);
        eq("overlay pause, still stalled", decide(o, 300 * S), StallPolicy.HIDDEN);
        o.event(301 * S, StallPolicy.RESUMED, true);
        o.event(301 * S, StallPolicy.FOCUS, true);
        eq("resume restarts grace", decide(o, 340 * S), StallPolicy.GRACE);
        // Focus alone (a window on top while still resumed).
        StallPolicy f = onSince(0);
        f.ping(100 * S);
        f.event(105 * S, StallPolicy.FOCUS, false);
        eq("focus lost", decide(f, 140 * S), StallPolicy.HIDDEN);
        // Stopped.
        StallPolicy s = onSince(0);
        s.ping(100 * S);
        s.event(105 * S, StallPolicy.STARTED, false);
        eq("stopped", decide(s, 140 * S), StallPolicy.HIDDEN);
    }

    /** Review HIGH 2: ordinary slow work and idle screens never kill. */
    static void noFalseKills() {
        // A long page load: the main looper blocks 25 s at a time, then answers. Ten minutes of it.
        StallPolicy load = onSince(0);
        long tok = -1, answerAt = -1;
        for (long t = 60 * S; t < 660 * S; t += 2 * S) {
            if (tok > 0 && t >= answerAt) {
                load.pong(tok);
                tok = -1;
            }
            long n = load.ping(t);
            if (n > 0) {
                tok = n;
                answerAt = t + 25 * S;
            }
            eq("long page load at " + t, decide(load, t).equals(StallPolicy.KILL), false);
        }
        // Screensaver idle: an hour with the main looper answering every ping right away.
        StallPolicy idle = onSince(0);
        for (long t = 0; t < 3600 * S; t += 2 * S) {
            long n = idle.ping(t);
            if (n > 0) idle.pong(n);
            String d = decide(idle, t + 1);
            if (d.equals(StallPolicy.KILL)) eq("idle never kills at " + t, d, "not kill");
        }
        passed++;
        // Connect turns the display off at night and on in the morning while the main looper is busy
        // waking up: off is never eligible, on starts the grace.
        StallPolicy night = onSince(0);
        night.ping(100 * S);
        night.event(101 * S, StallPolicy.DISPLAY, false);
        night.event(101 * S, StallPolicy.INTERACTIVE, false);
        night.ping(102 * S);
        eq("night", decide(night, 8 * 3600 * S), StallPolicy.OFF);
        night.event(8 * 3600 * S, StallPolicy.INTERACTIVE, true);
        night.event(8 * 3600 * S, StallPolicy.DISPLAY, true);
        night.ping(8 * 3600 * S);
        eq("morning grace", decide(night, 8 * 3600 * S + 45 * S), StallPolicy.GRACE);
    }

    /** Review HIGH 1: after the durable reservation, the same ping must still be unanswered. */
    static void killPathRecheck() {
        // Normal: still stalled after the write.
        StallPolicy p = stalled();
        Mem m = new Mem();
        int[] kills = {0};
        eq("kill path kills", StallPolicy.killPath(p, 140 * S, BOOT, m, x -> {}, () -> true, () -> -1L, () -> 140 * S,
                () -> kills[0]++), StallPolicy.KILL);
        eq("killed once", kills[0], 1);
        eq("reserved", m.times.size(), 1);

        // The main looper answers while prefs commit() runs: no kill.
        StallPolicy q = stalled();
        Mem pong = new Mem();
        pong.during = () -> q.pong(1);
        kills[0] = 0;
        eq("pong during the write", StallPolicy.killPath(q, 140 * S, BOOT, pong, x -> {}, () -> true,
                () -> -1L, () -> 141 * S, () -> kills[0]++), StallPolicy.ABORTED);
        eq("pong during the write: no kill", kills[0], 0);
        eq("pong during the write: slot stays reserved", pong.times.size(), 1);

        // The screen goes off while commit() runs (listener event).
        StallPolicy r = stalled();
        Mem off = new Mem();
        off.during = () -> r.event(140 * S, StallPolicy.DISPLAY, false);
        eq("screen off during the write", StallPolicy.killPath(r, 140 * S, BOOT, off, x -> {}, () -> true,
                () -> -1L, () -> 141 * S, () -> kills[0]++), StallPolicy.ABORTED);
        eq("screen off during the write: no kill", kills[0], 0);

        // The screen goes off during the write and only the recheck poll sees it.
        StallPolicy r2 = stalled();
        eq("screen off seen by the recheck", StallPolicy.killPath(r2, 140 * S, BOOT, new Mem(),
                x -> x.poll(141 * S, false, false, 0), () -> true, () -> -1L, () -> 141 * S, () -> kills[0]++), StallPolicy.ABORTED);
        eq("screen off seen by the recheck: no kill", kills[0], 0);

        // Overlay during the write.
        StallPolicy r3 = stalled();
        Mem pause = new Mem();
        pause.during = () -> r3.event(140 * S, StallPolicy.RESUMED, false);
        eq("pause during the write", StallPolicy.killPath(r3, 140 * S, BOOT, pause, x -> {}, () -> true,
                () -> -1L, () -> 141 * S, () -> kills[0]++), StallPolicy.ABORTED);

        // The hub setting turned off (or went stale) during the write.
        StallPolicy r4 = stalled();
        eq("setting off by the recheck", StallPolicy.killPath(r4, 140 * S, BOOT, new Mem(), x -> {}, () -> false,
                () -> -1L, () -> 141 * S, () -> kills[0]++), StallPolicy.ABORTED);
        eq("no kills in any abort", kills[0], 0);

        // The reservation fails: no kill, nothing rechecked.
        StallPolicy r5 = stalled();
        Mem bad = new Mem();
        bad.fail = true;
        eq("reserve failed", StallPolicy.killPath(r5, 140 * S, BOOT, bad, x -> { throw new AssertionError(); },
                () -> true, () -> -1L, () -> 141 * S, () -> kills[0]++), StallPolicy.RESERVE_FAILED);
        // A throwing recheck fails closed.
        StallPolicy r6 = stalled();
        eq("recheck throws", StallPolicy.killPath(r6, 140 * S, BOOT, new Mem(), x -> { throw new IllegalStateException(); },
                () -> true, () -> -1L, () -> 141 * S, () -> kills[0]++), StallPolicy.ABORTED);
        eq("still no kills", kills[0], 0);
        // Confirm without a KILL decision never passes.
        eq("confirm unarmed", onSince(0).confirm(500 * S, true, -1), false);

        // Round 2 H1: a renderer recovery (recreate) starts while commit() runs and the ping is still
        // unanswered. Seen either through the policy (recreate calls recovery()) ...
        StallPolicy v1 = stalled();
        Mem rec1 = new Mem();
        rec1.during = () -> v1.recovery(140 * S);
        eq("recovery during the write", StallPolicy.killPath(v1, 140 * S, BOOT, rec1, x -> {}, () -> true,
                () -> -1L, () -> 141 * S, () -> kills[0]++), StallPolicy.ABORTED);
        eq("recovery during the write: ping still unanswered", v1.stallMs(141 * S) > 0, true);
        // ... or only through the activity's lastRecovery field.
        StallPolicy v2 = stalled();
        long[] last = {-1};
        Mem rec2 = new Mem();
        rec2.during = () -> last[0] = 140 * S;
        eq("lastRecovery set during the write", StallPolicy.killPath(v2, 140 * S, BOOT, rec2, x -> {}, () -> true,
                () -> last[0], () -> 141 * S, () -> kills[0]++), StallPolicy.ABORTED);
        eq("no kill with a recovery starting", kills[0], 0);
        // Control: a recovery that ended long ago doesn't block the kill.
        StallPolicy v3 = stalled();
        eq("old recovery doesn't block", StallPolicy.killPath(v3, 140 * S, BOOT, new Mem(), x -> {}, () -> true,
                () -> 10 * S, () -> 141 * S, () -> kills[0]++), StallPolicy.KILL);
        eq("control killed", kills[0], 1);
        // recovery() disarms even without the quiet window (it is the start of the recovery).
        StallPolicy v4 = stalled();
        v4.recovery(0);
        eq("recovery disarms", v4.confirm(500 * S, true, -1), false);
        // A recovery can't start between confirm and kill: recovery() waits for confirmAndKill's lock.
        StallPolicy v5 = stalled();
        long[] order = {0, 0};
        Thread[] th = {null};
        boolean killed = v5.confirmAndKill(141 * S, true, -1, () -> {
            th[0] = new Thread(() -> { v5.recovery(141 * S); order[1] = System.nanoTime(); });
            th[0].start();
            try { Thread.sleep(100); } catch (InterruptedException ignored) { }
            order[0] = System.nanoTime();
        });
        try { th[0].join(); } catch (InterruptedException ignored) { }
        eq("confirmAndKill killed", killed, true);
        eq("recovery waited for the kill", order[1] > order[0], true);
    }

    /** On since 0, ping token 1 sent at 100 s, unanswered; decide at 140 s armed a KILL. */
    static StallPolicy stalled() {
        StallPolicy p = onSince(0);
        eq("token", p.ping(100 * S), 1L);
        eq("armed", decide(p, 140 * S), StallPolicy.KILL);
        return p;
    }

    static final class Mem implements StallPolicy.Ledger {
        String boot;
        List<Long> times = new ArrayList<>();
        boolean fail, boom;
        /** Runs inside commit(), as another thread would while the write blocks. */
        Runnable during;
        public String boot() { return boot; }
        public List<Long> times() { return times; }
        public boolean commit(String b, List<Long> t) {
            if (boom) throw new IllegalStateException("disk");
            if (fail) return false;
            if (during != null) during.run();
            boot = b;
            times = new ArrayList<>(t);
            return true;
        }
    }

    static void eq(String what, Object got, Object want) {
        if (got == null ? want != null : !got.equals(want)) {
            System.err.println("FAIL " + what + ": got " + got + ", want " + want);
            System.exit(1);
        }
        passed++;
    }
}
