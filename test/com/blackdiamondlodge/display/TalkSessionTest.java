package com.blackdiamondlodge.display;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Plain-JVM tests (no JUnit); run by build.sh. Exits non-zero on the first failure.
 *
 * <p>1.24 (hub #597): leaving a page ends its talk-back from the UI thread (onPageStarted). Before
 * the fix, stop() sent a close frame under the writer lock, so with go2rtc not reading (a stalled
 * socket) the UI thread waited behind the blocked mic writer forever. Here a fake go2rtc accepts
 * the upgrade and then never reads; the session's writer fills the socket and blocks; a "UI
 * thread" then does exactly what MainActivity.stopTalk does (TalkSlot.stop, then the busy flag).
 */
public final class TalkSessionTest {
    private static int passed;

    /** Interactive budget for the UI thread's part of a stop. */
    private static final long UI_BUDGET_MS = 100;

    public static void main(String[] args) throws Exception {
        stalledSocketNavigateAway();
        stopBeforeConnect();
        serverClosesSelfEnds();
        replaceWaitsForTheMic();
        replaceGivesUpCleanly();
        System.out.println("TalkSessionTest: " + passed + " passed");
        System.exit(0);  // fake servers' threads are daemons, but don't wait on held sockets
    }

    /** Navigation during talk-back with the writer blocked in a stalled socket. */
    private static void stalledSocketNavigateAway() throws Exception {
        FakeGo2rtc srv = new FakeGo2rtc(false);
        FakeMic mic = new FakeMic();
        Events ev = new Events();
        TalkSlot slot = new TalkSlot();
        AudioBusy busy = new AudioBusy();

        TalkSession s = new TalkSession("1", "127.0.0.1", "doorbell", srv.port(), ev, () -> mic.opened());
        eq("nothing replaced", slot.replace(s), null);
        s.start();
        eq("talking", ev.awaitState("talking", 5000), true);
        eq("busy while talking", busy.set(slot.busy(), false), "{\"talk\":true,\"conversation\":false}");

        // The writer must really be stuck: the mic stops being read once the socket is full.
        eq("writer blocked on the stalled socket", mic.awaitStall(500, 15000), true);
        eq("blocked thread is in a socket write", stackHas("talk-1", "write"), true);

        // The UI thread's part, as in MainActivity.stopTalk("navigation") + audioBusyChanged().
        AtomicLong uiMs = new AtomicLong(-1);
        final String[] busyAfter = new String[1];
        CountDownLatch uiDone = new CountDownLatch(1);
        Thread ui = new Thread(() -> {
            long t0 = System.nanoTime();
            TalkSession stopped = slot.stop();
            busyAfter[0] = busy.set(slot.busy(), false);
            uiMs.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0));
            if (stopped == s) uiDone.countDown();
        }, "ui");
        ui.start();
        eq("UI thread returns", uiDone.await(2, TimeUnit.SECONDS), true);
        if (uiMs.get() > UI_BUDGET_MS) throw new AssertionError("UI thread took " + uiMs.get() + " ms");
        passed++;
        eq("busy cleared", slot.busy(), false);
        eq("page told idle", busyAfter[0], "{\"talk\":false,\"conversation\":false}");

        // The session thread unblocks (the socket was closed off the UI thread) and frees the mic.
        eq("session thread ends", s.awaitEnd(3000), true);
        eq("mic released once", mic.closes.get(), 1);
        eq("released by the session thread", mic.closedBy, "talk-1");
        eq("no callback after stop", ev.statesAfter("talking"), Collections.<String>emptyList());
        eq("a later stop is a no-op", slot.stop(), null);
        srv.close();
    }

    /** Navigation before talk-back has even connected: no mic is left open. */
    private static void stopBeforeConnect() throws Exception {
        FakeGo2rtc srv = new FakeGo2rtc(true);  // accepts, never answers the upgrade
        FakeMic mic = new FakeMic();
        Events ev = new Events();
        TalkSlot slot = new TalkSlot();
        TalkSession s = new TalkSession("2", "127.0.0.1", "doorbell", srv.port(), ev, () -> mic.opened());
        slot.replace(s);
        s.start();
        long t0 = System.nanoTime();
        slot.stop();
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        if (ms > UI_BUDGET_MS) throw new AssertionError("stop before connect took " + ms + " ms");
        passed++;
        eq("ends while connecting", s.awaitEnd(3000), true);
        eq("mic never left open", mic.opens.get() - mic.closes.get(), 0);
        eq("no callbacks", ev.states(), Collections.<String>emptyList());
        srv.close();
    }

    /** go2rtc hangs up: the session ends by itself, frees the mic, and the slot clears. */
    private static void serverClosesSelfEnds() throws Exception {
        FakeGo2rtc srv = new FakeGo2rtc(false);
        FakeMic mic = new FakeMic();
        Events ev = new Events();
        TalkSlot slot = new TalkSlot();
        TalkSession s = new TalkSession("3", "127.0.0.1", "doorbell", srv.port(), ev, () -> mic.opened());
        slot.replace(s);
        s.start();
        eq("talking (3)", ev.awaitState("talking", 5000), true);
        srv.hangUp();
        eq("session ends", s.awaitEnd(5000), true);
        eq("mic released (3)", mic.closes.get(), 1);
        List<String> after = ev.statesAfter("talking");
        eq("one end callback", after.size(), 1);
        eq("listener clears the slot", slot.ended(s), true);
        eq("not busy", slot.busy(), false);
        srv.close();
    }

    /**
     * A quick restart or camera switch: the new session must not open the mic while the old one
     * still holds it (Android 9 allows one AudioRecord), and the UI thread must not wait for it.
     * The old session's writer is stuck on a stalled socket and its mic takes 400 ms to release.
     */
    private static void replaceWaitsForTheMic() throws Exception {
        FakeGo2rtc srv1 = new FakeGo2rtc(false), srv2 = new FakeGo2rtc(false);
        ExclusiveMic hw = new ExclusiveMic(400);
        Events ev1 = new Events(), ev2 = new Events();
        TalkSlot slot = new TalkSlot();
        TalkSession a = new TalkSession("4", "127.0.0.1", "doorbell", srv1.port(), ev1, hw::open);
        slot.replace(a);
        a.start();
        eq("first talking", ev1.awaitState("talking", 5000), true);
        eq("first writer blocked", hw.mic.awaitStall(500, 15000), true);

        TalkSession b = new TalkSession("5", "127.0.0.1", "front", srv2.port(), ev2, hw::open);
        long t0 = System.nanoTime();
        TalkSession old = slot.replace(b);  // the UI/JS-bridge thread's part
        b.start();
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
        if (ms > UI_BUDGET_MS) throw new AssertionError("replace took " + ms + " ms");
        passed++;
        eq("replace returns the old one", old, a);
        eq("replacement talking", ev2.awaitState("talking", 5000), true);
        eq("never opened while held", hw.busyRefusals.get(), 0);
        eq("opened twice in all", hw.opens.get(), 2);
        eq("replacement no error", ev2.states().contains("error"), false);
        eq("old session ended", a.awaitEnd(3000), true);
        eq("still busy (the new one)", slot.busy(), true);
        slot.stop();
        eq("replacement ends", b.awaitEnd(3000), true);
        eq("mic free at the end", hw.held.get(), false);
        srv1.close();
        srv2.close();
    }

    /** The old mic never comes back within the bound: the replacement fails cleanly, opens nothing. */
    private static void replaceGivesUpCleanly() throws Exception {
        long saved = TalkSession.micWaitMs;
        TalkSession.micWaitMs = 300;
        try {
            FakeGo2rtc srv1 = new FakeGo2rtc(false), srv2 = new FakeGo2rtc(false);
            ExclusiveMic hw = new ExclusiveMic(1500);  // slower than the bound
            Events ev1 = new Events(), ev2 = new Events();
            TalkSlot slot = new TalkSlot();
            TalkSession a = new TalkSession("6", "127.0.0.1", "doorbell", srv1.port(), ev1, hw::open);
            slot.replace(a);
            a.start();
            eq("first talking (6)", ev1.awaitState("talking", 5000), true);
            TalkSession b = new TalkSession("7", "127.0.0.1", "front", srv2.port(), ev2, hw::open);
            long t0 = System.nanoTime();
            slot.replace(b);
            b.start();
            long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
            if (ms > UI_BUDGET_MS) throw new AssertionError("replace took " + ms + " ms");
            passed++;
            eq("replacement reports an error", ev2.awaitState("error", 5000), true);
            eq("its detail says why", ev2.lastDetail.contains("mic still in use"), true);
            eq("replacement opened nothing", hw.opens.get(), 1);
            eq("never opened while held (7)", hw.busyRefusals.get(), 0);
            eq("replacement ended", b.awaitEnd(3000), true);
            eq("listener clears the slot (7)", slot.ended(b), true);
            eq("old one still releases", a.awaitEnd(5000), true);
            eq("mic free at the end (7)", hw.held.get(), false);
            srv1.close();
            srv2.close();
        } finally {
            TalkSession.micWaitMs = saved;
        }
    }

    /** One hardware mic: a second open while it is held fails with "mic busy", like Android 9's AudioRecord. */
    static final class ExclusiveMic {
        final java.util.concurrent.atomic.AtomicBoolean held = new java.util.concurrent.atomic.AtomicBoolean();
        final AtomicInteger opens = new AtomicInteger(), busyRefusals = new AtomicInteger();
        final long releaseMs;
        volatile FakeMic mic = new FakeMic();

        ExclusiveMic(long releaseMs) { this.releaseMs = releaseMs; }

        TalkSession.Mic open() throws IOException {
            if (!held.compareAndSet(false, true)) {
                busyRefusals.incrementAndGet();
                throw new IOException("mic busy");
            }
            opens.incrementAndGet();
            FakeMic m = opens.get() == 1 ? mic : new FakeMic();
            return new TalkSession.Mic() {
                @Override
                public int read(byte[] b, int off, int len) { return m.read(b, off, len); }

                @Override
                public void close() {
                    sleep(releaseMs);  // a slow AudioRecord.stop()/release()
                    m.close();
                    held.set(false);
                }
            };
        }
    }

    private static boolean stackHas(String threadName, String frag) {
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (!threadName.equals(t.getName())) continue;
            for (StackTraceElement e : t.getStackTrace()) {
                if (e.getMethodName().toLowerCase().contains(frag)) return true;
            }
        }
        return false;
    }

    // ---- fakes ---------------------------------------------------------------------------

    /** go2rtc's /api/talk that answers the upgrade and then never reads (or never answers). */
    static final class FakeGo2rtc {
        private final ServerSocket ss;
        private volatile Socket peer;

        FakeGo2rtc(boolean silent) throws IOException {
            ss = new ServerSocket();
            ss.setReceiveBufferSize(4096);  // small, so the client's writes back up quickly
            ss.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            Thread t = new Thread(() -> {
                try {
                    Socket c = ss.accept();
                    peer = c;
                    if (silent) return;
                    String head = readHead(c.getInputStream());
                    String key = "";
                    for (String l : head.split("\r\n")) {
                        if (l.toLowerCase().startsWith("sec-websocket-key:")) key = l.substring(18).trim();
                    }
                    OutputStream o = c.getOutputStream();
                    o.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                            + "Sec-WebSocket-Accept: " + TalkSession.accept(key) + "\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
                    o.flush();
                    // ...and never read again.
                } catch (IOException ignored) {
                }
            }, "fake-go2rtc");
            t.setDaemon(true);
            t.start();
        }

        int port() { return ss.getLocalPort(); }

        void hangUp() throws IOException {
            long end = System.currentTimeMillis() + 3000;
            while (peer == null && System.currentTimeMillis() < end) sleep(10);
            if (peer != null) peer.close();
        }

        void close() throws IOException {
            if (peer != null) peer.close();
            ss.close();
        }

        private static String readHead(InputStream in) throws IOException {
            StringBuilder sb = new StringBuilder();
            int c;
            while ((c = in.read()) >= 0) {
                sb.append((char) c);
                if (sb.length() >= 4 && sb.substring(sb.length() - 4).equals("\r\n\r\n")) break;
            }
            return sb.toString();
        }
    }

    /** A mic that delivers loud frames as fast as it is read. */
    static final class FakeMic implements TalkSession.Mic {
        final AtomicInteger opens = new AtomicInteger(), closes = new AtomicInteger();
        final AtomicLong reads = new AtomicLong();
        volatile String closedBy;

        TalkSession.Mic opened() {
            opens.incrementAndGet();
            return this;
        }

        @Override
        public int read(byte[] b, int off, int len) {
            for (int i = off; i < off + len; i++) b[i] = (byte) ((i & 1) == 0 ? 0x00 : 0x40);
            reads.incrementAndGet();
            return len;
        }

        @Override
        public void close() {
            closedBy = Thread.currentThread().getName();
            closes.incrementAndGet();
        }

        /** True once no read has happened for {@code quietMs} (the writer is stuck). */
        boolean awaitStall(long quietMs, long maxMs) {
            long end = System.currentTimeMillis() + maxMs;
            long last = reads.get(), since = System.currentTimeMillis();
            while (System.currentTimeMillis() < end) {
                sleep(50);
                long r = reads.get();
                if (r != last) { last = r; since = System.currentTimeMillis(); }
                else if (r > 0 && System.currentTimeMillis() - since >= quietMs) return true;
            }
            return false;
        }
    }

    static final class Events implements TalkSession.Listener {
        private final List<String> states = new ArrayList<>();
        volatile String lastDetail = "";

        @Override
        public synchronized void onState(TalkSession s, String state, String detail) {
            states.add(state);
            lastDetail = detail;
            notifyAll();
        }

        @Override
        public void onLevel(TalkSession s, double dbfs) { }

        synchronized boolean awaitState(String st, long ms) throws InterruptedException {
            long end = System.currentTimeMillis() + ms;
            while (!states.contains(st)) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) return false;
                wait(left);
            }
            return true;
        }

        synchronized List<String> states() { return new ArrayList<>(states); }

        synchronized List<String> statesAfter(String st) throws InterruptedException {
            wait(300);  // give a stray callback time to arrive
            int i = states.indexOf(st);
            return new ArrayList<>(states.subList(i + 1, states.size()));
        }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static void eq(String what, Object got, Object want) {
        if (want == null ? got != null : !want.equals(got)) {
            throw new AssertionError(what + ": got " + got + ", want " + want);
        }
        passed++;
    }
}
