package com.blackdiamondlodge.display;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Plain-JVM tests for {@link StallPolicy}. Times are uptimeMillis. */
public final class StallPolicyTest {
    private static int passed;
    static final String BOOT = "11111111-2222-4333-8444-555555555555";
    static final List<Long> NONE = new ArrayList<>();

    /** A policy that has been on and visible since t=0 with the main looper answering. */
    static StallPolicy onSince(long t) {
        StallPolicy p = new StallPolicy();
        p.observe(t, true, true);
        return p;
    }

    static String decide(StallPolicy p, long now) {
        return p.decide(now, 0, -1, true, BOOT, BOOT, NONE);
    }

    public static void main(String[] args) {
        long S = 1000;

        // Screen state.
        StallPolicy u = new StallPolicy();
        u.observe(0, null, true);
        eq("unknown screen", decide(u, 500 * S), StallPolicy.UNKNOWN);
        u.observe(0, true, null);
        eq("unknown visibility", decide(u, 500 * S), StallPolicy.UNKNOWN);
        StallPolicy off = new StallPolicy();
        off.observe(0, false, true);
        off.ping(0);
        eq("screen off never kills", decide(off, 500 * S), StallPolicy.OFF);
        StallPolicy hidden = new StallPolicy();
        hidden.observe(0, true, false);
        hidden.ping(0);
        eq("hidden never kills", decide(hidden, 500 * S), StallPolicy.OFF);

        // Thresholds.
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

        // Other gates.
        StallPolicy q = onSince(0);
        q.ping(100 * S);
        eq("process young", q.decide(140 * S, 100 * S, -1, true, BOOT, BOOT, NONE), StallPolicy.YOUNG);
        eq("renderer recovery in the last 60 s", q.decide(140 * S, 0, 90 * S, true, BOOT, BOOT, NONE), StallPolicy.RECOVERING);
        eq("recovery long ago", q.decide(140 * S, 0, 70 * S, true, BOOT, BOOT, NONE), StallPolicy.KILL);
        eq("setting off", q.decide(140 * S, 0, -1, false, BOOT, BOOT, NONE), StallPolicy.SETTING_OFF);
        eq("boot id unreadable", q.decide(140 * S, 0, -1, true, "", BOOT, NONE), StallPolicy.NO_BOOT);
        eq("boot id null", q.decide(140 * S, 0, -1, true, null, BOOT, NONE), StallPolicy.NO_BOOT);

        // Cap: 3 per rolling hour per boot, kept in a ledger that outlives the process.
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

        // The reservation must be durable: a failed write means no kill.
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

        // Generations: a screen change invalidates the outstanding ping and restarts the grace.
        StallPolicy g = onSince(0);
        g.ping(100 * S);
        g.observe(110 * S, false, true); // screen off
        eq("ping invalidated", g.stallMs(120 * S), -1L);
        g.observe(200 * S, true, true); // on again
        eq("grace restarts on wake", decide(g, 230 * S), StallPolicy.GRACE);
        eq("no ping yet in the new generation", g.stallMs(230 * S), -1L);
        eq("no ping, no kill after grace", decide(g, 270 * S), StallPolicy.OK);
        g.ping(260 * S);
        eq("new generation stall counted from its own ping", decide(g, 289 * S), StallPolicy.OK);
        eq("new generation stall", decide(g, 290 * S), StallPolicy.KILL);
        // Visibility changes count too.
        StallPolicy v = onSince(0);
        v.ping(100 * S);
        v.observe(101 * S, true, false);
        v.observe(102 * S, true, true);
        eq("visibility flip restarts grace", decide(v, 140 * S), StallPolicy.GRACE);
        // Unknown in between is a change as well.
        StallPolicy n = onSince(0);
        n.ping(100 * S);
        n.observe(101 * S, null, true);
        n.observe(102 * S, true, true);
        eq("unknown flip restarts grace", decide(n, 140 * S), StallPolicy.GRACE);

        // The watchdog runs before the main looper after wake: the ping sent before sleep is old
        // (uptime stops in sleep, but even with a gap), the screen reports on again, the main looper
        // hasn't run yet. No kill: the wake is a new generation with its own grace.
        StallPolicy w = onSince(0);
        w.ping(100 * S); // sent just before the screen went off; never answered
        w.observe(100 * S + 1, false, true);
        w.observe(500 * S, true, true); // wake; watchdog thread first
        eq("after wake, before main looper", decide(w, 500 * S), StallPolicy.GRACE);
        eq("old ping not counted", w.stallMs(531 * S), -1L);
        long wt = w.ping(500 * S);
        w.pong(wt); // main looper catches up
        eq("after wake, main caught up", decide(w, 600 * S), StallPolicy.OK);
        // Same screen state reported again is not a change.
        StallPolicy same = onSince(0);
        long st = same.ping(100 * S);
        same.observe(110 * S, true, true);
        eq("same state keeps the ping", same.stallMs(130 * S), 30_000L);
        same.pong(st);

        System.out.println("StallPolicyTest: " + passed + " passed");
    }

    static final class Mem implements StallPolicy.Ledger {
        String boot;
        List<Long> times = new ArrayList<>();
        boolean fail, boom;
        public String boot() { return boot; }
        public List<Long> times() { return times; }
        public boolean commit(String b, List<Long> t) {
            if (boom) throw new IllegalStateException("disk");
            if (fail) return false;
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
