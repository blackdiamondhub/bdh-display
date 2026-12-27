package com.blackdiamondlodge.display;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Streams the display's microphone to go2rtc's /api/talk WebSocket
 * (go2rtc-nack talkback patch): binary frames of 20 ms 16 kHz s16le mono.
 *
 * <p>Threads (1.24): the session thread owns the mic (opens, reads and releases it) and writes
 * the frames; a reader thread answers pings. {@link #stop} is called from the UI thread (a page
 * navigation, pause) and never blocks: it sets a flag and closes the socket on a short-lived
 * thread of its own. Closing is what unblocks a write stuck on a stalled socket; the session
 * thread then fails out of the write and releases the mic. A close frame is only sent when the
 * session ends by itself (limit, silence), and only if the writer lock is free within 200 ms.
 *
 * <p>Pure Java (the mic is behind {@link Mic}; {@link AndroidMic} is the real one), so the
 * stalled-socket case is unit-tested on the JVM (TalkSessionTest).
 */
final class TalkSession {
    interface Listener {
        void onState(TalkSession s, String state, String detail);
        void onLevel(TalkSession s, double dbfs);
    }

    /** A started microphone. {@link #close} is only called by the session thread. */
    interface Mic {
        int read(byte[] b, int off, int len);
        void close();
    }

    interface MicOpener {
        Mic open() throws IOException;
    }

    static final int RATE = 16000;
    static final int FRAME_BYTES = 640;
    static final long MAX_MS = 5 * 60_000;
    static final long SILENCE_MS = 60_000;
    static final double SILENCE_DBFS = -50;
    private static final long LEVEL_MS = 100;
    /** How long a self-ended session waits for the writer lock to send a close frame. */
    private static final long CLOSE_FRAME_WAIT_MS = 200;
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    final String id;
    private final String host, stream;
    private final int port;
    private final Listener listener;
    private final MicOpener micOpener;
    private final SecureRandom rnd = new SecureRandom();
    private volatile boolean stopped;
    private volatile Socket sock;
    private final ReentrantLock sendLock = new ReentrantLock();
    private volatile Thread thread;
    /** The session this one replaced: its mic must be released before this one opens its own. */
    private volatile TalkSession previous;
    /** Counted down once this session's thread has released its mic (or ends without one). */
    private final CountDownLatch micFree = new CountDownLatch(1);
    /** How long a replacement waits for the replaced session's mic (Android 9: one AudioRecord). */
    static volatile long micWaitMs = 2000;

    TalkSession(String id, String host, String stream, int port, Listener listener, MicOpener micOpener) {
        this.id = id;
        this.host = host;
        this.stream = stream;
        this.port = port;
        this.listener = listener;
        this.micOpener = micOpener;
    }

    /** Before {@link #start}: wait for {@code prev}'s mic to be released before opening this one's. */
    void after(TalkSession prev) {
        previous = prev;
    }

    void start() {
        Thread t = new Thread(this::run, "talk-" + id);
        t.setDaemon(true);
        thread = t;
        t.start();
    }

    /**
     * Ends the session from any thread without blocking; no further callbacks are sent. The
     * socket is closed on a separate thread (closing can wait on a writer stuck in a stalled
     * socket), and the session thread releases the mic as it exits.
     */
    void stop() {
        if (stopped) return;
        stopped = true;
        Thread c = new Thread(this::closeSocket, "talk-close-" + id);
        c.setDaemon(true);
        c.start();
    }

    /** Test hook: waits for the session thread to finish (it has released the mic by then). */
    boolean awaitEnd(long ms) throws InterruptedException {
        Thread t = thread;
        if (t == null) return true;
        t.join(ms);
        return !t.isAlive();
    }

    private void run() {
        String end = "stopped", detail = "";
        Mic mic = null;
        try {
            connect();
            awaitPreviousMic();
            if (stopped) return;
            mic = micOpener.open();
            if (stopped) return;
            listener.onState(this, "talking", "");
            detail = pump(mic);
        } catch (Exception e) {
            if (stopped) return;
            end = "error";
            detail = e.getClass().getSimpleName() + ": " + e.getMessage();
        } finally {
            boolean wasStopped = stopped;
            stopped = true;
            if (mic != null) mic.close();  // first: the listen mic or a replacement wants it back
            micFree.countDown();
            if (wasStopped) closeSocket();
            else closeFrameThenClose();
            if (!wasStopped) listener.onState(this, end, detail);
        }
    }

    /**
     * A self-ended session: a polite close frame from a helper thread, then the socket closes
     * whether or not that write finished (closing unblocks it if the socket is stalled).
     */
    private void closeFrameThenClose() {
        Thread t = new Thread(this::sendCloseFrameIfFree, "talk-bye-" + id);
        t.setDaemon(true);
        t.start();
        try {
            t.join(CLOSE_FRAME_WAIT_MS + 100);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        closeSocket();
    }

    /**
     * The replaced session closes its mic on its own thread, after its socket write fails; open
     * ours only once it has (bounded), so a quick restart or camera switch never meets "mic busy".
     */
    private void awaitPreviousMic() throws IOException {
        TalkSession prev = previous;
        if (prev == null) return;
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(micWaitMs);
        try {
            while (!prev.micFree.await(50, TimeUnit.MILLISECONDS)) {
                if (stopped) return;
                if (System.nanoTime() - end >= 0) throw new IOException("mic still in use by the previous talk-back");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted waiting for the mic");
        }
        previous = null;  // don't keep the old session reachable
    }

    private void connect() throws IOException {
        Socket s = new Socket();
        sock = s;
        // stop() may have run before sock was set and found nothing to close.
        if (stopped) { closeSocket(); throw new IOException("stopped"); }
        s.connect(new InetSocketAddress(host, port), 3000);
        s.setTcpNoDelay(true);
        s.setSoTimeout(5000);
        byte[] nonce = new byte[16];
        rnd.nextBytes(nonce);
        String key = Base64.getEncoder().encodeToString(nonce);
        String req = "GET /api/talk?src=" + stream + " HTTP/1.1\r\n"
                + "Host: " + host + ":" + port + "\r\n"
                + "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\nSec-WebSocket-Version: 13\r\n\r\n";
        OutputStream out = s.getOutputStream();
        out.write(req.getBytes(StandardCharsets.US_ASCII));
        out.flush();
        String head = readHead(s.getInputStream());
        String status = head.split("\r\n", 2)[0];
        if (!status.contains(" 101 ")) throw new IOException("upgrade refused: " + status);
        if (!head.toLowerCase().contains(("sec-websocket-accept: " + accept(key)).toLowerCase())) {
            throw new IOException("bad Sec-WebSocket-Accept");
        }
        s.setSoTimeout(0);
        Thread r = new Thread(this::readLoop, "talk-rd-" + id);
        r.setDaemon(true);
        r.start();
    }

    static String accept(String key) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-1")
                    .digest((key + WS_GUID).getBytes(StandardCharsets.US_ASCII));
            return Base64.getEncoder().encodeToString(d);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String readHead(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        while (sb.length() < 8192) {
            int c = in.read();
            if (c < 0) throw new IOException("closed during upgrade");
            sb.append((char) c);
            if (sb.length() >= 4 && sb.substring(sb.length() - 4).equals("\r\n\r\n")) return sb.toString();
        }
        throw new IOException("upgrade reply too long");
    }

    /**
     * Server frames: answer pings, end on close/EOF. go2rtc sends nothing else. On the way out
     * only the socket is closed: the session thread's write then fails and it releases the mic.
     */
    private void readLoop() {
        try {
            InputStream in = sock.getInputStream();
            while (!stopped) {
                int b0 = in.read(), b1 = in.read();
                if (b0 < 0 || b1 < 0) break;
                long len = b1 & 0x7f;
                if (len == 126) len = (in.read() << 8) | in.read();
                else if (len == 127) { len = 0; for (int i = 0; i < 8; i++) len = (len << 8) | in.read(); }
                if (len > 65536) break;
                byte[] p = new byte[(int) len];
                for (int n = 0; n < len; ) {
                    int k = in.read(p, n, (int) len - n);
                    if (k < 0) throw new IOException("eof");
                    n += k;
                }
                int op = b0 & 0x0f;
                if (op == 0x8) break;
                if (op == 0x9) send(0xA, p, p.length);
            }
        } catch (IOException ignored) {
        }
        if (!stopped) closeSocket();
    }

    /** Mic -> socket until stopped, the socket drops, or a cap is hit. Returns the end reason. */
    private String pump(Mic mic) throws IOException {
        byte[] buf = new byte[FRAME_BYTES];
        long start = nowMs(), lastLoud = start, lastLevel = 0;
        while (!stopped) {
            int n = 0;
            while (n < buf.length) {
                int k = mic.read(buf, n, buf.length - n);
                if (k <= 0) throw new IOException("mic read " + k);
                n += k;
            }
            send(0x2, buf, n);
            long now = nowMs();
            double db = dbfs(buf, n);
            if (db > SILENCE_DBFS) lastLoud = now;
            if (now - lastLevel >= LEVEL_MS) {
                lastLevel = now;
                listener.onLevel(this, db);
            }
            if (now - start >= MAX_MS) return "limit";
            if (now - lastLoud >= SILENCE_MS) return "silence";
        }
        return "";
    }

    private static long nowMs() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
    }

    static double dbfs(byte[] b, int n) {
        double sum = 0;
        int samples = n / 2;
        for (int i = 0; i + 1 < n; i += 2) {
            int v = (short) ((b[i] & 0xff) | (b[i + 1] << 8));
            sum += (double) v * v;
        }
        if (samples == 0 || sum == 0) return -90;
        return Math.max(-90, 20 * Math.log10(Math.sqrt(sum / samples) / 32768.0));
    }

    /** Writes one masked client frame (RFC 6455 5.3). */
    private void send(int opcode, byte[] payload, int len) throws IOException {
        byte[] f = frame(opcode, payload, len, rnd);
        Socket s = sock;
        if (s == null) throw new IOException("closed");
        sendLock.lock();
        try {
            s.getOutputStream().write(f);
        } finally {
            sendLock.unlock();
        }
    }

    static byte[] frame(int opcode, byte[] payload, int len, java.util.Random rnd) {
        int hdr = len < 126 ? 2 : 4;
        byte[] f = new byte[hdr + 4 + len];
        f[0] = (byte) (0x80 | opcode);
        if (len < 126) {
            f[1] = (byte) (0x80 | len);
        } else {
            f[1] = (byte) (0x80 | 126);
            f[2] = (byte) (len >> 8);
            f[3] = (byte) len;
        }
        byte[] mask = new byte[4];
        rnd.nextBytes(mask);
        System.arraycopy(mask, 0, f, hdr, 4);
        for (int i = 0; i < len; i++) f[hdr + 4 + i] = (byte) (payload[i] ^ mask[i & 3]);
        return f;
    }

    /** A polite close frame, but never wait behind a stuck writer for it. Helper thread only. */
    private void sendCloseFrameIfFree() {
        Socket s = sock;
        if (s == null || s.isClosed()) return;
        try {
            if (!sendLock.tryLock(CLOSE_FRAME_WAIT_MS, TimeUnit.MILLISECONDS)) return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        try {
            s.getOutputStream().write(frame(0x8, new byte[]{0x03, (byte) 0xe8}, 2, rnd));
        } catch (IOException ignored) {
        } finally {
            sendLock.unlock();
        }
    }

    /** Idempotent. Never on the UI thread: it can wait on a writer stuck in a stalled socket. */
    private void closeSocket() {
        Socket s = sock;
        if (s != null) try { s.close(); } catch (IOException ignored) { }
    }
}
