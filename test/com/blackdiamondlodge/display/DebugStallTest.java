package com.blackdiamondlodge.display;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/** Plain-JVM tests for {@link DebugStall}: token required, bounded, one at a time. */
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
        eq("max is 60 s", DebugStall.MAX_MS, 60_000L);
        DebugStall.Decision max = s.check("POST", true, "60000");
        eq("60000 ok", max.status, 200);
        eq("60000 ms", max.ms, 60_000L);
        s.done();
        DebugStall.Decision one = s.check("POST", true, " 1 ");
        eq("1 ok", one.ms, 1L);
        s.done();

        // One at a time: a second stall while one runs is refused, so stalls can't stack past 60 s.
        eq("first", s.check("POST", true, "45000").status, 200);
        eq("second while busy", s.check("POST", true, "45000").status, 409);
        s.done();
        eq("after done", s.check("POST", true, "45000").status, 200);
        s.done();

        // Concurrent callers: exactly one wins.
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
                if (c.check("POST", true, "30000").status == 200) wins.incrementAndGet();
            });
            ts[i].start();
        }
        go.countDown();
        for (Thread t : ts) t.join();
        eq("concurrent: one stall", wins.get(), 1);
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
