package com.blackdiamondlodge.display;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/** Plain-JVM tests for {@link DebugStall}: token required, bounded, one stall per process. */
public final class DebugStallTest {
    private static int passed;

    public static void main(String[] args) throws Exception {
        DebugStall s = new DebugStall();
        // No token: refused, whatever else is right, and nothing is reserved.
        eq("no token", s.check("POST", false, "45000").status, 401);
        eq("no token, no reservation", s.busy(), false);
        eq("GET", s.check("GET", true, "45000").status, 400);
        eq("GET without token is still refused", s.check("GET", false, "45000").status, 400);

        // Bounds: 1..60000 ms.
        for (String bad : new String[]{"", "0", "-1", "60001", "999999999999", "abc", "1e4", "4.5", null}) {
            eq("bad ms " + bad, s.check("POST", true, bad).status, 400);
        }
        eq("bad ms reserved nothing", s.busy(), false);
        eq("refusals don't use up the one stall", s.used(), false);
        eq("max is 60 s", DebugStall.MAX_MS, 60_000L);
        DebugStall.Decision max = s.check("POST", true, "60000");
        eq("60000 ok", max.status, 200);
        eq("60000 ms", max.ms, 60_000L);
        eq("busy while stalling", s.busy(), true);
        eq("second while busy", s.check("POST", true, "45000").status, 409);
        s.done();
        eq("not busy after done", s.busy(), false);

        // One stall per process: once the first has finished, every later call is refused, so
        // back-to-back calls can't hold the UI frozen past one 60 s bound.
        eq("second after the first finished", s.check("POST", true, "45000").status, 409);
        eq("short one after the first finished", s.check("POST", true, "1").status, 409);
        for (int i = 0; i < 5; i++) {
            DebugStall.Decision again = s.check("POST", true, "60000");
            eq("repeat " + i + " refused", again.status, 409);
            eq("repeat " + i + " stalls 0 ms", again.ms, 0L);
        }
        eq("token still checked first after use", s.check("POST", false, "1").status, 401);
        eq("ms still checked after use", s.check("POST", true, "0").status, 400);

        // A new process (new instance) gets one again.
        DebugStall fresh = new DebugStall();
        DebugStall.Decision one = fresh.check("POST", true, " 1 ");
        eq("new process: 1 ok", one.status, 200);
        eq("new process: 1 ms", one.ms, 1L);
        fresh.done();
        eq("new process: then refused", fresh.check("POST", true, "1").status, 409);

        // Concurrent callers, including after the winner finishes: exactly one stall ever.
        DebugStall c = new DebugStall();
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger wins = new AtomicInteger();
        Thread[] ts = new Thread[16];
        for (int i = 0; i < ts.length; i++) {
            ts[i] = new Thread(() -> {
                try {
                    go.await();
                } catch (InterruptedException ignored) {
                }
                for (int k = 0; k < 50; k++) {
                    if (c.check("POST", true, "30000").status == 200) {
                        wins.incrementAndGet();
                        c.done(); // finishing frees nothing: later calls must still be refused
                    }
                }
            });
            ts[i].start();
        }
        go.countDown();
        for (Thread t : ts) t.join();
        eq("concurrent: one stall per process", wins.get(), 1);
        System.out.println("DebugStallTest: " + passed + " passed");
    }

    static void eq(String what, Object got, Object want) {
        if (got == null ? want != null : !got.equals(want)) {
            System.err.println("FAIL " + what + ": got " + got + ", want " + want);
            System.exit(1);
        }
        passed++;
    }
}
