package com.blackdiamondlodge.display;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebMessage;
import android.webkit.WebMessagePort;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import android.app.ActivityManager;
import android.graphics.Bitmap;
import android.os.Debug;
import android.view.PixelCopy;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Kiosk wrapper for the BlackDiamondHub UI on UniFi Connect displays.
 * Recovers from renderer crashes/hangs, retries when the hub is unreachable,
 * recycles the WebView nightly, and grants the hub page microphone access.
 */
public class MainActivity extends Activity {
    private static final String TAG = "BDHDisplay";

    private static final long WATCHDOG_INTERVAL_MS = 60_000;
    private static final long WATCHDOG_TIMEOUT_MS = 20_000;
    private static final int RECYCLE_HOUR = 3, RECYCLE_MINUTE = 30;

    private final Handler h = new Handler(Looper.getMainLooper());
    private static final long HEARTBEAT_MS = 5 * 60_000;

    private final ArrayDeque<Long> crashTimes = new ArrayDeque<>();
    private final long startedAt = SystemClock.elapsedRealtime();

    private FrameLayout root;
    private WebView web;
    private TextView overlay;
    private View fullscreenView;
    private WebChromeClient.CustomViewCallback fullscreenCallback;
    private SharedPreferences prefs;
    private volatile String hubUrl;
    private boolean mainFrameError;
    private long retryDelayMs = 5_000;
    private int crashes, hangs, recycles, loadErrors;
    private long pingSeq, pongSeq;
    private int cornerTaps;
    private long firstCornerTap;
    private volatile String currentUrl = "";
    private DebugServer debugServer;

    // ---- Crash/OOM diagnostics ----
    private static final long SAMPLE_MS = 30_000;
    private static final int SAMPLE_RING = 20;
    private static final long MEM_DUMP_THROTTLE_MS = 2 * 60_000;
    private static final String[] COUNTERS = {"starts", "renderer_crashes", "renderer_oom", "hangs",
            "process_deaths", "reboots", "upgrades", "bg_kills", "low_memory", "ui_stalls"};
    private final ArrayDeque<String> memRing = new ArrayDeque<>();
    private final long startedWallMs = System.currentTimeMillis();
    private HandlerThread diagThread;
    private Handler diag;
    private RunMarker marker;
    private String bootId = "";
    private volatile String pageStats = "";
    private volatile int lastTrimLevel = -1;
    private volatile boolean stopped, destroyed;
    private long lastMemDump;

    // ---- Time zone (TimeZoneCheck) ----
    private static final long TZ_CHECK_MS = 60 * 60_000;
    private volatile String tzState = "unchecked";

    // ---- Wake-word listening (ListenSession); all fields UI-thread only ----
    private static final long LISTEN_DISCOVER_MS = 5 * 60_000;
    private static final long LISTEN_OFF_RETRY_MS = 5 * 60_000;
    /** How often the listen socket's liveness is checked. */
    private static final long LISTEN_WATCH_MS = 5_000;
    /** A session that got its hello and lived this long was good: restart the backoff. */
    private static final long LISTEN_HEALTHY_MS = 30_000;
    private volatile ListenSession listen;
    /** The hub page's screen id (BDHDisplay.screenId), passed on to the voice app; "" until set. */
    private volatile String screenId = "";
    private String listenOrigin;
    private String listenState = "idle";
    private int listenFailures;
    private int listenConnects, listenStale;
    private long listenOffUntil;
    private boolean paused;
    private double listenLevel = Double.NaN;
    private String lastWake;
    private int wakes;
    /** Set by the page (BDHDisplay.listenHold) while it plays sound the mic shouldn't hear. */
    private final ListenHold listenHold = new ListenHold();
    /** The hub's voice assistant switch (1.16): off = no listen socket, mic not opened for it. */
    private final AssistantSwitch assistantSwitch = new AssistantSwitch();
    private String holdLogged;
    private int holds;
    private View micDot;

    // ---- Voice assistant (a conversation on the listen socket) ----
    // player is driven from the socket reader thread; the rest is UI-thread only.
    private final Object playerLock = new Object();
    private volatile AssistantPlayer player;
    private volatile boolean conversation;
    private String assistantState = "idle";
    private int conversations;
    private String lastEnd, lastUser, lastReply;
    /** The full-screen assistant overlay (1.23, #18); replaces the old pill and wake flash. */
    private volatile AssistantOverlay juniper;
    /** Yield to the page: an alert is up or a voice "open" screen is showing (UI thread). */
    private final OverlayYield overlayYield = new OverlayYield();
    /** Removes the hub's one-shot #bdh-assist landing marker from the address (keeps history state). */
    private static final String STRIP_MARKER_JS = "(function(){try{if(location.hash==='"
            + OverlayYield.MARKER + "')history.replaceState(history.state,'',location.pathname+location.search);}catch(e){}})();";
    /** Test-only state injector (POST /debug/wave): synthetic levels instead of the meters. */
    private volatile boolean waveSynthetic;
    private volatile boolean synthAudible;
    private long synthStart;
    private volatile String synthPlan;
    private int synthStep;
    private final LevelMeter synthMeter = new LevelMeter(1000, 1);

    // ---- Remote sign-in (RemoteSignin, 1.18) ----
    private RemoteSignin signin;
    private HandlerThread signinThread;
    private Handler signinH;
    /** Which document may use the sign-in port (UI thread). */
    private final WallBridge wallBridge = new WallBridge();
    /** Talk-back or a conversation in progress (1.24): what the page's announcements wait on. */
    private final AudioBusy audioBusy = new AudioBusy();
    /** This app's end of the current hub page's port, or null. */
    private WebMessagePort wallPort;
    private final java.security.SecureRandom random = new java.security.SecureRandom();

    // ---- Render telemetry and the frozen-UI watchdog (1.19) ----
    /** Signed sample to the hub this often (render-tx thread). */
    private static final long RENDER_MS = 30_000;
    /** The stall watchdog's tick (its own plain thread: no Handler, no log I/O before a kill). */
    private static final long STALL_TICK_MS = 2_000;
    /** The pulse view forces one window frame this often, so frame_age_s means something on a still page. */
    private static final long PULSE_MS = 10_000;
    private static final String P_STALL_BOOT = "stall_kill_boot", P_STALL_TIMES = "stall_kills",
            P_STALL_LAST = "last_stall_kill";
    private HandlerThread renderThread, framesThread;
    private Handler renderH;
    private RenderClient render;
    private FaultScanner scanner;
    private final StallPolicy stallPolicy = new StallPolicy();
    private final long processStartUptime = SystemClock.uptimeMillis();
    /** uptimeMillis of the last renderer recovery (recreate), or -1. */
    private volatile long lastRecovery = -1;
    /** uptimeMillis of the last frame the window's RenderThread finished, or -1. */
    private volatile long lastFrameAt = -1;
    private volatile String stallDecision = "idle";
    /** The previous process (same boot) logged graphics faults; sent until one sample is accepted. */
    private volatile boolean faultInherited;
    private volatile boolean lastLogOk;
    /** Static: one per process (an activity recreate() must not grant another stall). */
    private static final DebugStall debugStall = new DebugStall();
    private volatile int lastLogLines;
    /** Lines of the last render read that didn't parse (a format we don't understand). */
    private volatile int lastLogParseFail;
    private volatile long faultsSeen;
    private volatile String lastFaultKinds = "";
    /** Fault lines found too late to act on (backlog, or logged while the screen wasn't eligible). */
    private volatile long faultsStale;
    /** Fault lines from incomplete log reads (diagnostics only, never sent). */
    private volatile long faultsUnread;
    private volatile String lastLogStatus = "idle";
    /** Stalls that would have been killed if the hub's "Restart frozen screens" were on (fresh, verified). */
    private volatile long wouldKills;
    private long wouldKillGen = -1;
    private android.hardware.display.DisplayManager.DisplayListener displayListener;
    private android.content.BroadcastReceiver screenReceiver;
    /** Bounds for one logcat read (render: every RENDER_MS; others: once per start or on request). */
    private static final long LOG_RENDER_TIMEOUT_MS = 3_000, LOG_TIMEOUT_MS = 5_000;
    private static final int LOG_RENDER_MAX = 512 * 1024, LOG_MAX = 2 * 1024 * 1024;
    /** A fault line counts toward a sample only if logged within this long before the read. */
    private static final long FAULT_WINDOW_MS = RENDER_MS + 15_000;
    private long probeN;
    private Thread stallWd;
    private View pulse;
    private boolean pulseOn;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        DebugLog.init(getFilesDir());
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, ex) -> {
            DebugLog.e("UNCAUGHT in " + t.getName() + ": " + android.util.Log.getStackTraceString(ex));
            if (prev != null) prev.uncaughtException(t, ex);
        });
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WebView.setWebContentsDebuggingEnabled(true);
        prefs = getSharedPreferences("bdh", MODE_PRIVATE);
        diagThread = new HandlerThread("diag");
        diagThread.start();
        diag = new Handler(diagThread.getLooper());
        signinThread = new HandlerThread("signin");
        signinThread.start();
        signinH = new Handler(signinThread.getLooper());
        RemoteSignin.Store store = new RemoteSignin.Store() {
            @Override public String get(String k) { return prefs.getString(k, null); }
            @Override public boolean put(Map<String, String> v) {
                SharedPreferences.Editor e = prefs.edit();
                for (Map.Entry<String, String> x : v.entrySet()) {
                    if (x.getValue() == null) e.remove(x.getKey()); else e.putString(x.getKey(), x.getValue());
                }
                return e.commit();
            }
        };
        signin = new RemoteSignin(store, new RemoteSignin.Cookies() {
            @Override public String get(String url) { return CookieManager.getInstance().getCookie(url); }
            @Override public void set(String url, String c) { CookieManager.getInstance().setCookie(url, c); }
            @Override public void flush() { CookieManager.getInstance().flush(); }
        }, random, versionName());
        render = new RenderClient(store, RenderClient.urlHttp(10_000), random);
        scanner = new FaultScanner(android.os.Process.myUid(), startedWallMs);
        marker = new RunMarker(new File(getFilesDir(), "run.marker"));
        checkPreviousRun();
        bump("starts");

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        overlay = new TextView(this);
        overlay.setTextColor(0xffdddddd);
        overlay.setTextSize(22);
        overlay.setGravity(Gravity.CENTER);
        overlay.setBackgroundColor(0xcc000000);
        overlay.setVisibility(View.GONE);
        setContentView(root);

        log("start v" + versionName() + " webview " + webViewVersion() + " android " + android.os.Build.VERSION.RELEASE
                + " " + android.os.Build.MODEL + " ip " + localIp());
        debugServer = new DebugServer(this::route);
        debugServer.start();
        h.postDelayed(heartbeat, HEARTBEAT_MS);
        h.post(sampler);
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
        }
        createWebView();
        loadHub();
        h.postDelayed(watchdog, WATCHDOG_INTERVAL_MS);
        h.postDelayed(tzCheck, 60_000);
        h.postDelayed(listenDiscover, 10_000);
        h.postDelayed(listenWatch, LISTEN_WATCH_MS);
        scheduleRecycle();
        startRenderWatch();
    }

    // ---- Render telemetry and the frozen-UI watchdog ------------------------------

    private void startRenderWatch() {
        // Frames: the time of the last finished window frame, recorded off the main thread.
        framesThread = new HandlerThread("frames");
        framesThread.start();
        try {
            getWindow().addOnFrameMetricsAvailableListener(
                    (w, m, dropped) -> {
                        lastFrameAt = SystemClock.uptimeMillis();
                        AssistantOverlay o = juniper;
                        if (o != null) o.frameMetrics(m.getMetric(android.view.FrameMetrics.TOTAL_DURATION));
                    }, new Handler(framesThread.getLooper()));
        } catch (Throwable t) {
            DebugLog.w("frame metrics unavailable: " + t);
        }
        // Screen and display changes as events (not only the watchdog's poll): an off-then-on between two
        // polls still restarts the wake grace and cancels the outstanding ping.
        Handler ev = new Handler(framesThread.getLooper());
        try {
            final android.hardware.display.DisplayManager dm =
                    (android.hardware.display.DisplayManager) getSystemService(DISPLAY_SERVICE);
            displayListener = new android.hardware.display.DisplayManager.DisplayListener() {
                @Override public void onDisplayAdded(int id) {}
                @Override public void onDisplayRemoved(int id) {}
                @Override public void onDisplayChanged(int id) {
                    if (id == android.view.Display.DEFAULT_DISPLAY) {
                        stallPolicy.event(SystemClock.uptimeMillis(), StallPolicy.DISPLAY, displayOn());
                    }
                }
            };
            dm.registerDisplayListener(displayListener, ev);
        } catch (Throwable t) {
            DebugLog.w("display listener unavailable: " + t);
        }
        screenReceiver = new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(android.content.Context c, android.content.Intent i) {
                stallPolicy.event(SystemClock.uptimeMillis(), StallPolicy.INTERACTIVE,
                        android.content.Intent.ACTION_SCREEN_ON.equals(i.getAction()));
            }
        };
        android.content.IntentFilter f = new android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_ON);
        f.addAction(android.content.Intent.ACTION_SCREEN_OFF);
        registerReceiver(screenReceiver, f, null, ev);
        pollScreen();

        pulse = new View(this);
        root.addView(pulse, new FrameLayout.LayoutParams(1, 1, Gravity.BOTTOM | Gravity.END));
        h.postDelayed(pulser, PULSE_MS);

        renderThread = new HandlerThread("render-tx");
        renderThread.start();
        renderH = new Handler(renderThread.getLooper());
        renderH.postDelayed(renderTick, 15_000);

        stallWd = new Thread(this::stallLoop, "stall-wd");
        stallWd.setDaemon(true);
        stallWd.start();
    }

    /** Flips a 1x1 pixel between two blacks: invisible, but the window must draw a frame. */
    private final Runnable pulser = new Runnable() {
        @Override
        public void run() {
            h.postDelayed(this, PULSE_MS);
            pulseOn = !pulseOn;
            pulse.setBackgroundColor(pulseOn ? 0xff010101 : 0xff000000);
        }
    };

    private Boolean interactive() {
        try {
            return ((android.os.PowerManager) getSystemService(POWER_SERVICE)).isInteractive();
        } catch (Throwable t) {
            return null;
        }
    }

    private Boolean displayOn() {
        try {
            return getWindowManager().getDefaultDisplay().getState() == android.view.Display.STATE_ON;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Polls the screen into the policy (with the suspend time, so a sleep/wake is a change). */
    private void pollScreen() {
        stallPolicy.poll(SystemClock.uptimeMillis(), interactive(), displayOn(),
                SystemClock.elapsedRealtime() - SystemClock.uptimeMillis());
    }

    /**
     * The stall watchdog. Pings the main looper (front of queue) and asks {@link StallPolicy} whether
     * the silence is a freeze worth a process kill. Before killing it reserves the kill in prefs with
     * commit(); if that write fails it does not kill. No log I/O on this path before the kill.
     */
    private void stallLoop() {
        StallPolicy.Ledger ledger = new StallPolicy.Ledger() {
            @Override public String boot() { return prefs.getString(P_STALL_BOOT, null); }
            @Override public List<Long> times() { return StallPolicy.decode(prefs.getString(P_STALL_TIMES, null)); }
            @Override public boolean commit(String boot, List<Long> times) {
                long now = SystemClock.uptimeMillis();
                return prefs.edit().putString(P_STALL_BOOT, boot).putString(P_STALL_TIMES, StallPolicy.encode(times))
                        .putLong("n_ui_stalls", prefs.getLong("n_ui_stalls", 0) + 1)
                        .putString(P_STALL_LAST, "stall_ms=" + stallPolicy.stallMs(now) + " at_wall_ms="
                                + System.currentTimeMillis() + " pid=" + android.os.Process.myPid())
                        .commit();
            }
        };
        while (!destroyed) {
            try {
                Thread.sleep(STALL_TICK_MS);
            } catch (InterruptedException e) {
                return;
            }
            try {
                pollScreen();
                long now = SystemClock.uptimeMillis();
                final long tok = stallPolicy.ping(now);
                if (tok >= 0) h.postAtFrontOfQueue(() -> stallPolicy.pong(tok));
                String d = stallPolicy.decide(now, processStartUptime, lastRecovery, render.restartFrozen(now),
                        bootId, ledger.boot(), ledger.times());
                if (StallPolicy.KILL.equals(d)) {
                    // Reserve, poll the screen again, confirm the same ping is still unanswered, then kill.
                    d = StallPolicy.killPath(stallPolicy, now, bootId, ledger, pol -> pollScreen(),
                            () -> render.restartFrozen(SystemClock.uptimeMillis()), () -> lastRecovery,
                            SystemClock::uptimeMillis,
                            () -> android.os.Process.killProcess(android.os.Process.myPid()));
                } else if (StallPolicy.SETTING_OFF.equals(d)) {
                    if (wouldKillGen != stallPolicy.generation()) {
                        wouldKillGen = stallPolicy.generation();
                        wouldKills++;
                        final long st = stallPolicy.stallMs(now);
                        diag.post(() -> DebugLog.w("ui stall " + st + " ms on a showing screen: would restart, but "
                                + "\"Restart frozen screens\" is off or not confirmed by the hub"));
                    }
                }
                stallDecision = d;
            } catch (Throwable t) {
                stallDecision = "error " + t.getClass().getSimpleName();
            }
        }
    }

    /** Every RENDER_MS on render-tx: read our own native log lines, then send one signed sample. */
    private final Runnable renderTick = new Runnable() {
        @Override
        public void run() {
            if (destroyed) return;
            renderH.postDelayed(this, RENDER_MS);
            try {
                renderOnce();
            } catch (Throwable t) {
                DebugLog.w("render: " + t);
            }
        }
    };

    private void renderOnce() {
        String hub = hubUrl;
        String origin = RemoteSignin.origin(hub);
        String cred = signin.credential(hub);
        String k = render.ensureKey(origin, cred, SystemClock.uptimeMillis());

        String probe = "probe " + (++probeN);
        Log.i("BDHRender", probe);
        long since = scanner.since();
        LogReader.Result rd = LogReader.run(logcatCmd("-d", "-v", "threadtime", "-v", "epoch", "-v", "uid",
                "-b", "main,system,crash", "-T", String.format(Locale.US, "%d.%03d", since / 1000, since % 1000)),
                LOG_RENDER_TIMEOUT_MS, LOG_RENDER_MAX);
        lastLogStatus = rd.status;
        // Only faults logged in the last sample interval (plus slack), and since the screen last became
        // eligible, count; a backlog or lines from while the screen was off are diagnostics only. The
        // cutoff and the screen_on/visible flags come from one eligibility generation (snap).
        pollScreen();
        StallPolicy.Snapshot snap = stallPolicy.snapshot();
        long from = FaultScanner.actionableFrom(System.currentTimeMillis(), SystemClock.uptimeMillis(),
                snap.eligibleSince, FAULT_WINDOW_MS);
        FaultScanner.Batch b = scanner.scan(rd.lines, android.os.Process.myPid(), probe, from);
        // A read that didn't complete is never evidence: its faults become diagnostics only.
        if (FaultScanner.quarantine(rd, b) && b.unread > 0) {
            faultsUnread += b.unread;
            DebugLog.w("render: logcat " + rd.status + "; " + b.unread + " fault line(s) kept as diagnostics");
        }
        // The screen changed after the cutoff was taken: this batch's faults don't match the flags.
        if (FaultScanner.settle(b, snap.gen, stallPolicy.generation())) {
            DebugLog.w("render: screen changed while reading the log; faults kept as diagnostics");
        }
        lastLogOk = FaultScanner.logOk(rd, b);
        lastLogLines = b.lines;
        lastLogParseFail = b.parseFail;
        if (b.parseFail > 0 && b.parsed == 0) {
            DebugLog.w("render: logcat returned " + b.parseFail + " line(s), none parsed");
        }
        if (b.faults > 0) {
            faultsSeen += b.faults;
            lastFaultKinds = String.join(",", b.kinds);
            DebugLog.w("render: " + b.faults + " graphics fault line(s): " + lastFaultKinds);
        }
        if (b.stale > 0) {
            faultsStale += b.stale;
            DebugLog.w("render: " + b.stale + " old graphics fault line(s), not counted");
        }
        if (!"ok".equals(k)) return;

        long now = SystemClock.uptimeMillis();
        Boolean on = snap.screenOn, front = snap.inFront;
        boolean showing = Boolean.TRUE.equals(on) && Boolean.TRUE.equals(front);
        long frame = lastFrameAt;
        long stall = stallPolicy.stallMs(now);
        RenderClient.Sample s = new RenderClient.Sample();
        s.bootId = bootId;
        s.uptimeS = (SystemClock.elapsedRealtime() - startedAt) / 1000;
        s.screenOn = on;
        s.visible = front;
        // Only meaningful while the window is meant to draw; unknown otherwise (never "fresh").
        s.frameAgeS = showing && frame >= 0 ? (now - frame) / 1000 : null;
        s.mainStallS = stall < 0 ? null : stall / 1000;
        s.faultLines = b.faults;
        s.faultKinds = b.kinds;
        s.faultInherited = faultInherited;
        s.logOk = lastLogOk;
        s.logLines = b.lines;
        s.stallKills = (int) Math.min(Integer.MAX_VALUE, prefs.getLong("n_ui_stalls", 0));
        s.measuredAt = now;
        String r = render.send(origin, cred, s, SystemClock.uptimeMillis(), System.currentTimeMillis() / 1000);
        if ("ok".equals(r)) faultInherited = false;
    }

    private JSONObject renderJson() throws Exception {
        long now = SystemClock.uptimeMillis();
        long stall = stallPolicy.stallMs(now);
        long frame = lastFrameAt;
        String cred = signin == null ? null : signin.credential(hubUrl);
        return new JSONObject()
                .put("state", render == null ? "off" : render.last())
                .put("key", render != null && render.hasKey(RenderClient.screenId(cred)))
                .put("nonce", render != null && render.nonce() != null)
                .put("restart_frozen", render != null && render.restartFrozen(now))
                .put("watchdog", stallDecision)
                .put("would_kills", wouldKills)
                .put("log_status", lastLogStatus)
                .put("faults_stale", faultsStale)
                .put("faults_unread", faultsUnread)
                .put("main_stall_s", stall < 0 ? JSONObject.NULL : stall / 1000)
                .put("frame_age_s", frame < 0 ? JSONObject.NULL : (now - frame) / 1000)
                .put("log_ok", lastLogOk)
                .put("log_lines", lastLogLines)
                .put("log_parse_fail", lastLogParseFail)
                .put("faults_seen", faultsSeen)
                .put("last_fault_kinds", lastFaultKinds)
                .put("fault_inherited", faultInherited)
                .put("last_sample", render == null ? JSONObject.NULL : jsonOrNull(render.lastBody()));
    }

    // ---- Wake-word listening ---------------------------------------------------

    /** Every 5 min: ask the hub where the voice app is; (re)start or stop listening. */
    private final Runnable listenDiscover = new Runnable() {
        @Override
        public void run() {
            h.postDelayed(this, LISTEN_DISCOVER_MS);
            final String hub = hubUrl;
            if (hub == null || hub.isEmpty()) return;
            diag.post(() -> {
                String url = ListenTarget.kioskUrl(hub);
                String reply = url == null ? null : httpGet(url);
                h.post(() -> {
                    if (reply == null) return; // hub unreachable: keep whatever we have
                    Boolean on = AssistantSwitch.fromKiosk(reply);
                    String origin = ListenTarget.voiceOrigin(reply);
                    if (origin == null ? listenOrigin != null : !origin.equals(listenOrigin)) {
                        log("listen: voice app " + (origin == null ? "gone" : "at " + origin));
                        listenOrigin = origin;
                        listenFailures = 0;
                        stopListen("voice app moved");
                    }
                    // Hubs without the switch: a listed voice app means on.
                    setAssistantEnabled(on != null ? on : origin != null, "hub");
                    ensureListen();
                });
            });
        }
    };

    private final Runnable listenRetry = this::ensureListen;

    /**
     * Every 5 s: drop a listen socket the voice app no longer answers on (no
     * hello, or its keepalive pings stopped); the session then fails and is
     * retried with the usual backoff.
     */
    private final Runnable listenWatch = new Runnable() {
        @Override
        public void run() {
            h.postDelayed(this, LISTEN_WATCH_MS);
            ListenSession s = listen;
            if (s == null) return;
            String why = s.liveness.stale(SystemClock.elapsedRealtime());
            if (why != null && s.abort(why)) {
                listenStale++;
                log("listen: " + why + ", reconnecting");
            }
        }
    };

    /** Starts listening if everything allows it; safe to call any time on the UI thread. */
    private void ensureListen() {
        h.removeCallbacks(listenRetry);
        if (listen != null || destroyed || paused || listenOrigin == null) return;
        if (!assistantSwitch.allowsListen()) { setListenState("voice assistant off"); return; }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            setListenState("no mic permission");
            return;
        }
        synchronized (talkLock) {
            if (talk != null) { setListenState("paused (talk)"); return; }
        }
        long now = SystemClock.elapsedRealtime();
        if (now < listenOffUntil) {
            h.postDelayed(listenRetry, listenOffUntil - now);
            return;
        }
        ListenTarget t = ListenTarget.of(listenOrigin, localIp(), versionName(), screenId);
        if (t == null) { setListenState("bad origin " + listenOrigin); return; }
        listen = new ListenSession(t, listenListener, listenHold);
        // A conversation already on screen (talk-back returned the mic mid-listen) keeps its meter.
        listen.meter.setActive(juniper != null && juniper.state.micActive());
        setListenState("connecting " + t);
        listen.start();
    }

    /**
     * Follows the hub's voice assistant switch. Off: drop the listen socket (and its mic) and
     * don't reconnect until it's back on. On: listen again now, rediscovering the app if the
     * hub left it out while off. Talk-back is unaffected. UI thread.
     */
    private void setAssistantEnabled(boolean on, String from) {
        if (!assistantSwitch.set(on)) return;
        log("listen: voice assistant " + (on ? "on" : "off") + " (" + from + ")");
        listenOffUntil = 0;
        listenFailures = 0;
        if (!on) {
            stopListen("voice assistant off");
            setListenState("voice assistant off");
        } else if (listenOrigin == null) {
            h.removeCallbacks(listenDiscover);
            h.post(listenDiscover);
        } else {
            ensureListen();
        }
    }

    private void stopListen(String why) {
        h.removeCallbacks(listenRetry);
        ListenSession s = listen;
        endAssistant(why, true);
        listen = null;
        listenLevel = Double.NaN;
        showMicDot(false);
        if (s != null) {
            s.stop();
            setListenState("stopped (" + why + ")");
        }
    }

    private void setListenState(String s) {
        if (!s.equals(listenState)) log("listen: " + s);
        listenState = s;
    }

    private final ListenSession.Listener listenListener = new ListenSession.Listener() {
        @Override
        public void onState(ListenSession s, String state, String detail) {
            h.post(() -> {
                if (listen != s) return;
                if ("listening".equals(state)) {
                    if (detail.isEmpty()) listenConnects++;
                    else log("listen: " + detail);
                    setListenState("listening " + s.target);
                    showMicDot(true);
                    return;
                }
                listen = null;
                listenLevel = Double.NaN;
                showMicDot(false);
                endAssistant("disconnected", false);
                // A session that was greeted and ran a while was healthy: restart the backoff.
                if (s.liveness.healthy(SystemClock.elapsedRealtime(), LISTEN_HEALTHY_MS)) listenFailures = 0;
                long wait = ListenTarget.backoffMs(listenFailures++);
                setListenState(state + (detail.isEmpty() ? "" : " " + detail) + "; retry in " + wait / 1000 + "s");
                h.postDelayed(listenRetry, wait);
            });
        }

        @Override
        public void onMessage(ListenSession s, String json) {
            AssistantMessage m = AssistantMessage.parse(json);
            if (m != null && m.isAssistant()) {
                if (listen != s) return;
                // Playback control runs here, in order with the audio frames.
                assistantAudio(m);
                h.post(() -> { if (listen == s) onAssistant(m, json); });
                return;
            }
            // The page may have got a new screen id while this socket was connecting.
            String sm = ListenTarget.screenMessage(screenId);
            if (sm != null && "hello".equals(ListenTarget.field(json, "type"))) s.sendText(sm);
            h.post(() -> {
                if (listen != s) return;
                String type = ListenTarget.field(json, "type");
                if ("wake".equals(type)) {
                    onWake(ListenTarget.field(json, "word"), ListenTarget.num(json, "score"));
                } else if (AssistantSwitch.offMessage(json)) {
                    setAssistantEnabled(false, "voice app");
                } else if ("config".equals(type) && Boolean.FALSE.equals(ListenTarget.bool(json, "listen"))) {
                    listenOffUntil = SystemClock.elapsedRealtime() + LISTEN_OFF_RETRY_MS;
                    stopListen("listening off in the voice app");
                    h.postDelayed(listenRetry, LISTEN_OFF_RETRY_MS);
                } else if ("hello".equals(type)) {
                    log("listen: hello " + json);
                }
            });
        }

        @Override
        public void onAudio(ListenSession s, byte[] pcm) {
            AssistantPlayer p = player;
            if (listen == s && p != null && !p.released()) p.write(pcm);
        }

        @Override
        public void onLevel(ListenSession s, double dbfs) {
            h.post(() -> { if (listen == s) listenLevel = dbfs; });
        }
    };

    // ---- Voice assistant ------------------------------------------------------

    /** speak_* and conversation_end on the socket reader thread. */
    private void assistantAudio(AssistantMessage m) {
        AssistantPlayer p = player;
        switch (m.type) {
            case "speak_start":
                synchronized (playerLock) {
                    if (p == null || p.released()) player = p = new AssistantPlayer();
                }
                p.begin();
                break;
            case "speak_end":
                if (p != null) p.end();
                break;
            case "speak_stop":
                if (p != null) p.flush();
                h.post(() -> { if (juniper != null) juniper.playbackChanged(); });
                break;
            case "conversation_end":
                if (p != null) p.release();
                h.post(() -> { if (juniper != null) juniper.playbackChanged(); });
                break;
            default:
        }
    }

    /** Assistant messages on the UI thread: indicator, captions, page events. */
    private void onAssistant(AssistantMessage m, String json) {
        switch (m.type) {
            case "state": {
                String st = m.str("state");
                if (st == null) break;
                if (!"idle".equals(st) && !conversation) {
                    conversation = true;
                    conversations++;
                    log("assistant: conversation started");
                    audioBusyChanged();
                }
                assistantState = st;
                if (!waveSynthetic) juniper().wire(st);
                break;
            }
            case "transcript": {
                String text = m.str("text");
                boolean user = "user".equals(m.str("role"));
                if (text == null) break;
                if (m.bool("final")) {
                    if (user) lastUser = text; else lastReply = text;
                    log("assistant: " + (user ? "user: " : "reply: ") + text);
                }
                if (!waveSynthetic) juniper().transcript(user, text);
                break;
            }
            case "conversation_end": {
                String reason = m.str("reason"), msg = m.str("message");
                lastEnd = isoNow() + " " + reason + (msg == null ? "" : " (" + msg + ")");
                log("assistant: conversation end " + lastEnd);
                conversation = false;
                assistantState = "idle";
                audioBusyChanged();
                if (!waveSynthetic) juniper().conversationEnd(reason, msg);
                break;
            }
            default:
        }
        if (web != null) {
            web.evaluateJavascript("window.dispatchEvent(new CustomEvent('bdh-assistant',{detail:JSON.parse("
                    + JSONObject.quote(json) + ")}))", null);
        }
    }

    /** Ends any conversation locally (socket gone, talk, pause); tells the app when it can. */
    private void endAssistant(String why, boolean tellApp) {
        AssistantPlayer p = player;
        if (p != null) p.release();
        h.post(() -> {
            if (juniper == null || waveSynthetic) return;
            if ("disconnected".equals(why)) juniper.lost();
            else juniper.stop();
        });
        if (tellApp) {
            ListenSession l = listen;
            if (l != null && conversation) l.sendText("{\"type\":\"end\"}");
        }
        if (!conversation) return;
        conversation = false;
        audioBusyChanged();
        lastEnd = isoNow() + " " + why + " (kiosk)";
        log("assistant: conversation end " + lastEnd);
        h.post(() -> {
            assistantState = "idle";
            if (web != null) {
                web.evaluateJavascript("window.dispatchEvent(new CustomEvent('bdh-assistant',{detail:"
                        + "{type:'conversation_end',reason:" + JSONObject.quote(why) + "}}))", null);
            }
        });
    }

    // ---- Assistant overlay (1.23, #18) ------------------------------------------

    /** Tells the overlay when an alert or a voice "show" screen opens or closes (hub alerts.js). */
    private static final String YIELD_JS = "(function(){if(window.__bdhWaveYield||!window.BDHDisplay)return;"
            + "window.__bdhWaveYield=1;function y(on){try{BDHDisplay.assistantYield(on)}catch(e){}}"
            + "function s(){y(!!(window.BDHAlerts&&BDHAlerts.isOpen&&BDHAlerts.isOpen()))}"
            + "document.addEventListener('bdh:alert-show',function(){y(true)});"
            + "document.addEventListener('bdh:alert-close',function(){setTimeout(s,0)});s()})()";

    /** The overlay, created on first use above the WebView. UI thread. */
    private AssistantOverlay juniper() {
        if (juniper == null) {
            juniper = new AssistantOverlay(this, new AssistantOverlay.Source() {
                @Override public float mic(long now) {
                    if (waveSynthetic) return synthMeter.smoothed(now);
                    ListenSession l = listen;
                    return l == null ? 0f : l.meter.smoothed(now);
                }
                @Override public float playback(long now) {
                    if (waveSynthetic) return synthMeter.smoothed(now);
                    AssistantPlayer p = player;
                    return p == null ? 0f : p.meter.smoothed(now);
                }
                @Override public boolean audible() {
                    if (waveSynthetic) return synthAudible;
                    AssistantPlayer p = player;
                    return p != null && p.audible();
                }
                @Override public void micActive(boolean on) {
                    ListenSession l = listen;
                    if (l != null) l.meter.setActive(on);
                }
                @Override public void changed(AssistantOverlayState.Mode m) {
                    log("assistant overlay: " + m);
                    if (m == AssistantOverlayState.Mode.IDLE && overlayYield.action()) {
                        overlayYield.conversationOver();
                        h.post(MainActivity.this::applyYield);
                    }
                }
                @Override public void blocking(boolean on) {
                    if (web != null) web.evaluateJavascript(blockJs(on), null);
                }
            });
            root.addView(juniper, new FrameLayout.LayoutParams(-1, -1));
            applyYield();
        }
        return juniper;
    }

    private void applyYield() {
        if (juniper != null) juniper.setYielded(overlayYield.yielded());
    }

    /**
     * While the overlay takes the taps, the page hides its own tap prompts (the
     * screensaver's "Tap anywhere"): a class on the root element and one style rule.
     */
    static String blockJs(boolean on) {
        return "(function(on){var d=document,e=d.documentElement;if(!e)return;"
                + "if(on&&!d.getElementById('bdh-juniper-css')){var s=d.createElement('style');s.id='bdh-juniper-css';"
                + "s.textContent='html.bdh-juniper-on .bdh-saver .hint{visibility:hidden!important}';(d.head||e).appendChild(s)}"
                + "if(on)e.classList.add('bdh-juniper-on');else e.classList.remove('bdh-juniper-on')})(" + on + ")";
    }

    /** The overlay is showing a conversation (not idle). */
    private boolean overlayActive() {
        return juniper != null && juniper.state.mode() != AssistantOverlayState.Mode.IDLE;
    }

    // Test-only injector (POST /debug/wave): off unless called; real assistant events are ignored meanwhile.

    static final List<String> WAVE_HOLDS =
            java.util.Arrays.asList("wake", "listening", "thinking", "speaking", "end", "offline", "error");
    private static final String SAMPLE_ASK = "What\u2019s the snow looking like up at the hill tomorrow morning?";
    private static final String SAMPLE_REPLY = "Tomorrow should bring about eight centimetres of fresh snow overnight, "
            + "with a high of minus four and light winds. The Sunburst chair opens at eight thirty, so an early start "
            + "should get you first tracks before the crowds arrive.";
    private static final String SAMPLE_ERROR = "Sorry, I can\u2019t reach the assistant right now.";
    /** The cycle: ms from its start of each step (see synthCycle), then it repeats. */
    private static final long[] CYCLE_AT = {0, 900, 1600, 3200, 4400, 6600, 11800, 12800, 12900, 14600, 15500,
            20200, 21100, 22300, 23300, 28200};

    private void waveInject(String plan) {
        AssistantOverlay o = juniper();
        h.removeCallbacks(synthTick);
        synthAudible = false;
        synthMeter.clear();
        Replay r = replay;
        if (r != null) r.cancel();
        if ("off".equals(plan)) {
            if (waveSynthetic || r != null) log("debug API wave: off");
            waveSynthetic = false;
            synthPlan = null;
            AssistantOverlay.paletteOverride = null;
            o.stop();
            return;
        }
        log("debug API wave: " + plan);
        waveSynthetic = true;
        synthPlan = plan;
        o.stop();
        synthStart = SystemClock.uptimeMillis();
        synthStep = 0;
        h.post(synthTick);
    }

    private final Runnable synthTick = new Runnable() {
        @Override
        public void run() {
            if (!waveSynthetic) return;
            long now = SystemClock.uptimeMillis();
            long t = now - synthStart;
            synthMeter.publish(juniper().state.mode() == AssistantOverlayState.Mode.SPEAKING
                    ? phraseLevel(SPEAK_PHRASE, 235, t) : phraseLevel(LISTEN_PHRASE, 280, t), now);
            if ("cycle".equals(synthPlan)) synthCycle(juniper(), t, now);
            else synthHold(juniper(), synthPlan, t);
            h.postDelayed(this, 40);
        }
    };

    /** The approved prototype's representative phrases (issue #18): levels per step, looped. */
    static final float[] SPEAK_PHRASE = {0f, .53f, .79f, .45f, .68f, 0f, .58f, .92f, .55f, .32f, .06f};
    static final float[] LISTEN_PHRASE = {0f, .3f, .65f, 0f, .82f, .28f, .55f, .9f, .35f, .06f};

    /** The phrase level at {@code ms}, stepping every {@code stepMs} with a short glide between steps. */
    static float phraseLevel(float[] phrase, long stepMs, long ms) {
        long k = Math.max(0, ms) / stepMs;
        float a = phrase[(int) (k % phrase.length)], b = phrase[(int) ((k + 1) % phrase.length)];
        float f = (Math.max(0, ms) % stepMs) / (float) stepMs;
        // Hold most of the step, glide in the last quarter (the meter's smoothing does the rest).
        float g = f < .75f ? 0f : (f - .75f) / .25f;
        return a + (b - a) * g;
    }

    // Test-only replays (POST /debug/wave?replay=barge|listen): scripted voice-app messages and reply PCM fed
    // through the real listen paths (listenListener, assistantAudio, the player and its meter), output muted.

    private volatile Replay replay;

    private static final String REPLY_2 = "Saturday looks sunny and cold, minus nine at the top, with light winds.";

    /** One replay on its own thread, standing in for the listen socket's reader. */
    private final class Replay implements Runnable {
        final String plan;
        final ListenSession s;
        final long t0 = SystemClock.uptimeMillis();
        private volatile boolean cancelled;
        private final java.util.ArrayDeque<String> trace = new java.util.ArrayDeque<>();
        private volatile String step = "start";
        private final Thread th;

        Replay(String plan, ListenSession s) {
            this.plan = plan;
            this.s = s;
            th = new Thread(this, "wave-replay");
            th.setDaemon(true);
        }

        void start() {
            AssistantPlayer.mute = true;
            th.start();
            h.post(tracer);
        }

        void cancel() {
            cancelled = true;
            th.interrupt();
            try { th.join(500); } catch (InterruptedException ignored) { }
            h.removeCallbacks(tracer);
            // Drop any reply audio it queued before the speaker is unmuted.
            AssistantPlayer p = player;
            if (p != null) p.release();
            AssistantPlayer.mute = false;
            if (replay == this) replay = null;
        }

        private void msg(String json) {
            step = json;
            log("replay: " + json);
            listenListener.onMessage(s, json);
        }

        /** Waits until {@code atMs} from the start, streaming reply PCM in real time when {@code phrase} is set. */
        private void until(long atMs, float[] phrase, long[] audioT0) throws InterruptedException {
            while (!cancelled) {
                long t = SystemClock.uptimeMillis() - t0;
                if (t >= atMs) return;
                if (phrase != null) {
                    // 40 ms of reply audio per 40 ms, a little ahead (the socket delivers in bursts).
                    long at = t - audioT0[0];
                    while (audioT0[1] < at + 200) {
                        listenListener.onAudio(s, speech(phrase, audioT0[1], 40));
                        audioT0[1] += 40;
                    }
                }
                Thread.sleep(20);
            }
            throw new InterruptedException();
        }

        @Override
        public void run() {
            try {
                long[] a = {0, 0};
                h.post(() -> { if (!waveSynthetic) juniper().wake(); });  // no chime: the real wake plays one aloud
                until(900, null, a);
                msg("{\"type\":\"state\",\"state\":\"listening\"}");
                until(1500, null, a);
                msg("{\"type\":\"transcript\",\"role\":\"user\",\"text\":\"What\\u2019s the snow looking like\",\"final\":false}");
                until(2500, null, a);
                msg("{\"type\":\"transcript\",\"role\":\"user\",\"text\":" + JSONObject.quote(SAMPLE_ASK) + ",\"final\":true}");
                if ("listen".equals(plan)) { step = "holding listening"; return; }
                until(3000, null, a);
                msg("{\"type\":\"state\",\"state\":\"thinking\"}");
                until(4000, null, a);
                msg("{\"type\":\"speak_start\"}");
                msg("{\"type\":\"state\",\"state\":\"speaking\"}");
                msg("{\"type\":\"transcript\",\"role\":\"assistant\",\"text\":" + JSONObject.quote(SAMPLE_REPLY) + ",\"final\":true}");
                a[0] = 4000; a[1] = 0;
                until(7000, SPEAK_PHRASE, a);
                // Barge-in: the user talks over the reply.
                msg("{\"type\":\"speak_stop\"}");
                msg("{\"type\":\"state\",\"state\":\"listening\"}");
                msg("{\"type\":\"transcript\",\"role\":\"user\",\"text\":\"Actually, what about Saturday?\",\"final\":true}");
                until(8200, null, a);
                msg("{\"type\":\"state\",\"state\":\"thinking\"}");
                until(9000, null, a);
                msg("{\"type\":\"speak_start\"}");
                msg("{\"type\":\"state\",\"state\":\"speaking\"}");
                msg("{\"type\":\"transcript\",\"role\":\"assistant\",\"text\":" + JSONObject.quote(REPLY_2) + ",\"final\":true}");
                a[0] = 9000; a[1] = 0;
                until(12000, SPEAK_PHRASE, a);
                // The app is done talking while the tail still plays: the drain rule holds the speaking wave.
                msg("{\"type\":\"speak_end\"}");
                msg("{\"type\":\"state\",\"state\":\"idle\"}");
                until(14000, null, a);
                msg("{\"type\":\"conversation_end\",\"reason\":\"done\"}");
                until(16000, null, a);
                step = "done";
            } catch (InterruptedException ignored) {
                step = "cancelled";
            } finally {
                if (!"listen".equals(plan) || cancelled) {
                    AssistantPlayer.mute = false;
                    h.postDelayed(() -> {
                        h.removeCallbacks(tracer);
                        if (replay == this) replay = null;
                    }, 500);
                }
            }
        }

        /** Every 50 ms on the UI thread: t, overlay mode, the level the wave uses, audible. */
        private final Runnable tracer = new Runnable() {
            @Override
            public void run() {
                if (cancelled || juniper == null) return;
                long now = SystemClock.uptimeMillis();
                AssistantPlayer p = player;
                ListenSession l = listen;
                AssistantOverlayState.Mode m = juniper.state.mode();
                float lvl = m == AssistantOverlayState.Mode.SPEAKING ? (p == null ? 0f : p.meter.smoothed(now))
                        : l == null ? 0f : l.meter.raw(now);
                String e = String.format(Locale.US, "%d %s %.2f %s", now - t0, m.name().toLowerCase(Locale.US), lvl,
                        p != null && p.audible() ? "A" : "-");
                synchronized (trace) {
                    trace.addLast(e);
                    while (trace.size() > 400) trace.removeFirst();
                }
                h.postDelayed(this, 50);
            }
        };

        JSONObject json() throws Exception {
            org.json.JSONArray a = new org.json.JSONArray();
            synchronized (trace) { for (String e : trace) a.put(e); }
            return new JSONObject().put("plan", plan).put("step", step).put("ms", SystemClock.uptimeMillis() - t0)
                    .put("trace", a);
        }
    }

    /** Last finished or running replay, kept for /status. */
    private volatile Replay lastReplay;

    /** {@code ms} of 24 kHz speech-like PCM at the phrase's level (a 180 Hz square wave; never audible: muted). */
    static byte[] speech(float[] phrase, long fromMs, int ms) {
        int n = 24 * ms;
        byte[] b = new byte[n * 2];
        for (int i = 0; i < n; i++) {
            long t = fromMs + i / 24;
            float lv = phraseLevel(phrase, 235, t);
            double db = LevelMeter.FLOOR_DBFS + lv * (LevelMeter.TOP_DBFS - LevelMeter.FLOOR_DBFS);
            int amp = lv <= 0 ? 0 : (int) Math.min(32000, 32768 * Math.pow(10, db / 20));
            int v = ((fromMs * 24 + i) / 67) % 2 == 0 ? amp : -amp;
            b[2 * i] = (byte) v;
            b[2 * i + 1] = (byte) (v >> 8);
        }
        return b;
    }

    /** Starts a replay (UI thread); needs a live listen socket. */
    private String startReplay(String plan) {
        ListenSession s = listen;
        if (s == null) return "no listen socket (" + listenState + ")";
        waveInject("off");
        Replay r = new Replay(plan, s);
        replay = r;
        lastReplay = r;
        log("debug API wave replay: " + plan);
        r.start();
        return null;
    }

    private void synthCycle(AssistantOverlay o, long t, long now) {
        while (synthStep < CYCLE_AT.length && t >= CYCLE_AT[synthStep]) {
            switch (synthStep++) {
                case 0: o.wake(); break;
                case 1: o.wire("listening"); break;
                case 2: o.transcript(true, "What\u2019s the snow looking like"); break;
                case 3: o.transcript(true, SAMPLE_ASK); break;
                case 4: o.wire("thinking"); break;
                case 5: synthAudible = true; o.wire("speaking"); o.transcript(false, SAMPLE_REPLY); break;
                case 6: o.wire("idle"); break;  // still audible: the speaking wave stays (drain rule)
                case 7: synthAudible = false; synthMeter.clear(); o.playbackChanged(); break;
                case 8: o.conversationEnd("done", null); break;
                case 9: o.wake(); break;
                case 10: o.conversationEnd("not_configured", null); break;
                case 11: o.wake(); break;
                case 12: o.wire("listening"); o.transcript(true, SAMPLE_ASK); break;
                case 13: o.wire("thinking"); break;
                case 14: o.wire("idle"); o.conversationEnd("error", SAMPLE_ERROR); break;
                default:
                    synthStart = now;
                    synthStep = 0;
                    return;
            }
        }
    }

    /** Holds one state for measuring: re-enters it when it would end on its own. */
    private void synthHold(AssistantOverlay o, String plan, long t) {
        switch (plan) {
            case "wake": {
                int k = (int) (t / 1200);
                if (k >= synthStep) { synthStep = k + 1; o.stop(); o.wake(); }
                break;
            }
            case "end": {
                int k = (int) (t / 1600);
                if (k >= synthStep) {
                    synthStep = k + 1;
                    o.stop();
                    o.wire("listening");
                    o.transcript(false, "Have a great day on the hill.");
                    o.wire("idle");
                }
                break;
            }
            case "offline": case "error": {
                int k = (int) (t / 3000);
                if (k >= synthStep) {
                    synthStep = k + 1;
                    if ("offline".equals(plan)) o.conversationEnd("not_configured", null);
                    else o.conversationEnd("error", SAMPLE_ERROR);
                }
                break;
            }
            default:  // listening, thinking, speaking
                if (synthStep == 0) { synthStep = 1; o.wake(); }
                else if (synthStep == 1 && t >= 900) {
                    synthStep = 2;
                    if ("speaking".equals(plan)) synthAudible = true;
                    o.wire(plan);
                    if ("speaking".equals(plan)) o.transcript(false, SAMPLE_REPLY);
                    else o.transcript(true, SAMPLE_ASK);
                }
        }
    }
    private JSONObject assistantJson() throws Exception {
        AssistantPlayer p = player;
        ListenSession s = listen;
        android.media.AudioManager am = (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
        int stream = android.media.AudioManager.STREAM_VOICE_CALL;
        return new JSONObject().put("state", assistantState).put("active", conversation)
                .put("conversations", conversations)
                .put("last_end", lastEnd == null ? JSONObject.NULL : lastEnd)
                .put("last_user", lastUser == null ? JSONObject.NULL : lastUser)
                .put("last_reply", lastReply == null ? JSONObject.NULL : lastReply)
                .put("mic_aec", s == null ? JSONObject.NULL : s.aec())
                .put("voice_call_volume", am.getStreamVolume(stream) + "/" + am.getStreamMaxVolume(stream))
                .put("playback", p == null ? JSONObject.NULL : p.stats())
                .put("overlay", juniper == null ? JSONObject.NULL : juniper.json())
                .put("wave_injector", waveSynthetic ? synthPlan : JSONObject.NULL)
                .put("wave_replay", lastReplay == null ? JSONObject.NULL : lastReplay.json());
    }

    private void onWake(String word, Double score) {
        wakes++;
        lastWake = String.format(Locale.US, "%s %s %.2f", isoNow(), word, score == null ? 0.0 : score);
        log("listen: WAKE " + lastWake);
        try {
            android.media.ToneGenerator tg = new android.media.ToneGenerator(android.media.AudioManager.STREAM_NOTIFICATION, 80);
            tg.startTone(android.media.ToneGenerator.TONE_PROP_ACK, 250);
            h.postDelayed(tg::release, 600);
        } catch (Exception e) {
            DebugLog.w("wake chime failed: " + e);
        }
        if (!waveSynthetic) juniper().wake();
        if (web != null) {
            String detail = "{word:" + JSONObject.quote(word == null ? "" : word) + ",score:" + (score == null ? 0 : score) + "}";
            web.evaluateJavascript("window.dispatchEvent(new CustomEvent('bdh-wake',{detail:" + detail + "}))", null);
        }
    }

    /** Small dot in the bottom-right corner while the mic is streaming. */
    private void showMicDot(boolean on) {
        if (micDot == null) {
            if (!on) return;
            android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
            g.setShape(android.graphics.drawable.GradientDrawable.OVAL);
            g.setColor(0x9966bb6a);
            micDot = new View(this);
            micDot.setBackground(g);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(8), dp(8), Gravity.BOTTOM | Gravity.END);
            lp.setMargins(0, 0, dp(6), dp(6));
            root.addView(micDot, lp);
        }
        micDot.setVisibility(on ? View.VISIBLE : View.GONE);
        if (on) micDot.bringToFront();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private static String isoNow() {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US);
        return f.format(new Date());
    }

    private JSONObject listenJson() throws Exception {
        ListenSession s = listen;
        return new JSONObject().put("state", listenState).put("origin", listenOrigin)
                .put("source", s == null ? JSONObject.NULL : s.source())
                .put("level_dbfs", Double.isNaN(listenLevel) ? JSONObject.NULL : Math.round(listenLevel * 10) / 10.0)
                .put("failures", listenFailures).put("wakes", wakes)
                .put("socket", listenSocketJson(s))
                .put("last_wake", lastWake == null ? JSONObject.NULL : lastWake)
                .put("hold", holdJson())
                .put("assistant_switch", assistantSwitch.off() ? "off" : "on")
                .put("assistant", assistantJson());
    }

    private JSONObject holdJson() throws Exception {
        long now = SystemClock.elapsedRealtime();
        String why = listenHold.reason(now);
        return new JSONObject().put("reason", why == null ? JSONObject.NULL : why)
                .put("remaining_s", listenHold.remainingMs(now) / 1000).put("holds", holds);
    }

    /** The listen socket's health: is it up, how often it (re)connected, when the app last spoke. */
    private JSONObject listenSocketJson(ListenSession s) throws Exception {
        long now = SystemClock.elapsedRealtime();
        JSONObject o = new JSONObject().put("open", s != null && s.liveness.sinceRxMs(now) >= 0)
                .put("connects", listenConnects).put("reconnects", Math.max(0, listenConnects - 1))
                .put("stale_drops", listenStale);
        if (s == null) return o;
        long rx = s.liveness.sinceRxMs(now);
        return o.put("hello", s.liveness.helloSeen())
                .put("ping_s", s.liveness.pingMs() / 1000)
                .put("idle_limit_s", s.liveness.idleLimitMs() / 1000)
                .put("since_rx_s", rx < 0 ? JSONObject.NULL : rx / 1000)
                .put("messages", s.liveness.messages())
                .put("age_s", (now - s.startedAt) / 1000);
    }

    // ---- Time zone -----------------------------------------------------------

    /** Hourly: hub offset (diag thread) vs the page's offset (UI thread), reported in /status. */
    private final Runnable tzCheck = new Runnable() {
        @Override
        public void run() {
            h.postDelayed(this, TZ_CHECK_MS);
            final String hub = hubUrl;
            if (hub == null || hub.isEmpty()) return;
            diag.post(() -> {
                Integer hubOff = TimeZoneCheck.parseHubOffset(httpGet(TimeZoneCheck.clockUrl(hub)));
                h.post(() -> {
                    if (web == null) return;
                    web.evaluateJavascript("-new Date().getTimezoneOffset()", v -> {
                        Integer pageOff = null;
                        try { pageOff = Integer.valueOf(v.trim()); } catch (Exception ignored) {}
                        recordZone(hubOff, pageOff);
                    });
                });
            });
        }
    };

    private void recordZone(Integer hubOff, Integer pageOff) {
        String verdict = TimeZoneCheck.verdict(hubOff, pageOff);
        String prev = tzState;
        tzState = "zone=" + TimeZone.getDefault().getID() + " hub=" + hubOff + " page=" + pageOff + " " + verdict;
        if (!prev.endsWith(" " + verdict)) log("time zone: " + tzState);
    }

    /** Diag thread only. Body of a small GET, or null. */
    private static String httpGet(String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new java.net.URL(url).openConnection();
            c.setConnectTimeout(5_000);
            c.setReadTimeout(5_000);
            if (c.getResponseCode() != 200) return null;
            try (BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                for (String l; (l = br.readLine()) != null && sb.length() < 4096; ) sb.append(l);
                return sb.toString();
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    // ---- WebView lifecycle -------------------------------------------------

    private void createWebView() {
        if (web != null) destroyWebView();
        web = new WebView(this);
        web.setBackgroundColor(Color.BLACK);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        s.setUserAgentString(s.getUserAgentString() + " BDHDisplay/" + versionName());
        web.addJavascriptInterface(new Bridge(), "BDHDisplay");
        web.setWebViewClient(new Client());
        web.setWebChromeClient(new Chrome());
        root.addView(web, 0, new FrameLayout.LayoutParams(-1, -1));
        if (overlay.getParent() == null) root.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
        pongSeq = pingSeq;
    }

    private void destroyWebView() {
        stopTalk("webview");
        exitFullscreen();
        WebView w = web;
        web = null;
        if (w == null) return;
        root.removeView(w);
        try {
            w.stopLoading();
            w.setWebChromeClient(null);
            w.setWebViewClient(null);
            w.destroy();
        } catch (Throwable t) {
            log("destroy error: " + t);
        }
    }

    private void recreate(String why, long delayMs) {
        // Tell the stall watchdog first: it disarms, and a kill already confirming finishes before this returns.
        long t = SystemClock.uptimeMillis();
        if (stallPolicy != null) stallPolicy.recovery(t);
        lastRecovery = t;
        log("recreating webview: " + why);
        destroyWebView();
        h.removeCallbacks(retryLoad);
        h.postDelayed(() -> { createWebView(); loadHub(); }, delayMs);
    }

    private void loadHub() {
        hubUrl = resolveHubUrl();
        if (web == null) return;
        if (hubUrl.isEmpty()) {
            log("no hub configured; prompting");
            showSettings();
            return;
        }
        mainFrameError = false;
        log("loading " + hubUrl);
        web.loadUrl(hubUrl);
    }

    private final Runnable retryLoad = this::loadHub;

    private class Client extends WebViewClient {
        @Override
        public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
            return false;
        }

        @Override
        public void onPageStarted(WebView v, String url, android.graphics.Bitmap icon) {
            mainFrameError = false;
            currentUrl = url;
            // A new document: the old one's sign-in port is dead.
            wallBridge.pageStarted();
            closeWallPort();
            // Talk-back belongs to the page that started it (1.24): a new document ends it, so the
            // screen never stays busy for a page that has gone.
            stopTalk("navigation");
            log("page started " + url);
            // The old document's alert is gone. Only a redeemed voice "open" yields: the hub's
            // ticket redirect lands on the page with the #bdh-assist marker (OverlayYield).
            if (overlayYield.pageStarted(url, overlayActive())) log("assistant overlay: voice-opened page");
            applyYield();
        }

        @Override
        public void onPageFinished(WebView v, String url) {
            log("page finished " + url + (mainFrameError ? " (with error)" : ""));
            if (!mainFrameError) {
                overlay.setVisibility(View.GONE);
                retryDelayMs = 5_000;
                wallScreenPageLoaded(v, url);
                v.evaluateJavascript(YIELD_JS, null);
                // One-shot marker: drop it from the address so a later reload (say, in the
                // next conversation) isn't taken for a new voice "open".
                if (OverlayYield.hasMarker(url)) v.evaluateJavascript(STRIP_MARKER_JS, null);
                if (juniper != null && juniper.blocking()) v.evaluateJavascript(blockJs(true), null);
            }
        }

        @Override
        public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
            if (r.isForMainFrame()) mainFrameFailed("error " + e.getErrorCode() + " " + e.getDescription());
            else DebugLog.w("net error " + e.getErrorCode() + " " + e.getDescription() + " " + LogRedact.url(String.valueOf(r.getUrl())));
        }

        @Override
        public void onReceivedHttpError(WebView v, WebResourceRequest r, WebResourceResponse resp) {
            // Path only: a signed speech clip URL's query never reaches the log (1.24).
            DebugLog.w("http " + resp.getStatusCode() + " " + r.getMethod() + " " + LogRedact.url(String.valueOf(r.getUrl()))
                    + (r.isForMainFrame() ? " (main frame)" : ""));
            if (r.isForMainFrame() && resp.getStatusCode() >= 500) {
                mainFrameFailed("HTTP " + resp.getStatusCode());
            }
        }

        @Override
        public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail d) {
            crashes++;
            long now = SystemClock.elapsedRealtime();
            crashTimes.addLast(now);
            while (!crashTimes.isEmpty() && now - crashTimes.peekFirst() > 10 * 60_000) crashTimes.removeFirst();
            boolean loop = crashTimes.size() >= 5;
            // didCrash=false: the system killed the renderer to reclaim memory.
            bump(d.didCrash() ? "renderer_crashes" : "renderer_oom");
            dumpMemHistory("renderer gone");
            showOverlay(loop ? "Display recovering (repeated crashes)…" : "Reloading…");
            recreate("renderer gone (crashed=" + d.didCrash() + ", priority=" + d.rendererPriorityAtExit()
                            + ", url=" + currentUrl + ", total " + crashes + ")",
                    loop ? 60_000 : 1_000);
            return true;
        }
    }

    private void mainFrameFailed(String why) {
        mainFrameError = true;
        loadErrors++;
        log("hub load failed: " + why + ", retry in " + retryDelayMs / 1000 + "s");
        showOverlay("Hub unreachable – retrying in " + retryDelayMs / 1000 + "s\n" + hubUrl);
        h.removeCallbacks(retryLoad);
        h.postDelayed(retryLoad, retryDelayMs);
        retryDelayMs = Math.min(retryDelayMs * 2, 60_000);
    }

    // Element fullscreen (requestFullscreen) only works if the host app shows
    // the view WebView hands us; without this every request is rejected.
    private void exitFullscreen() {
        if (fullscreenView == null) return;
        root.removeView(fullscreenView);
        fullscreenView = null;
        WebChromeClient.CustomViewCallback cb = fullscreenCallback;
        fullscreenCallback = null;
        if (cb != null) {
            try { cb.onCustomViewHidden(); } catch (Throwable t) { log("fullscreen hide error: " + t); }
        }
        log("fullscreen exit");
    }

    private class Chrome extends WebChromeClient {
        // WebView otherwise paints a grey play-triangle on every <video> until its first frame.
        @Override
        public Bitmap getDefaultVideoPoster() {
            return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
        }

        @Override
        public void onShowCustomView(View v, CustomViewCallback cb) {
            if (fullscreenView != null) {
                cb.onCustomViewHidden();
                return;
            }
            fullscreenView = v;
            fullscreenCallback = cb;
            v.setBackgroundColor(Color.BLACK);
            root.addView(v, new FrameLayout.LayoutParams(-1, -1));
            if (overlay.getParent() == root) overlay.bringToFront();
            log("fullscreen enter");
        }

        @Override
        public void onHideCustomView() {
            exitFullscreen();
        }

        @Override
        public void onPermissionRequest(PermissionRequest r) {
            runOnUiThread(() -> {
                Uri o = r.getOrigin();
                Uri hub = Uri.parse(hubUrl);
                if (o != null && o.getHost() != null && o.getHost().equals(hub.getHost())) {
                    log("granted " + String.join(",", r.getResources()) + " to " + o);
                    r.grant(r.getResources());
                } else {
                    log("denied permission request from " + o);
                    r.deny();
                }
            });
        }

        @Override
        public boolean onConsoleMessage(ConsoleMessage m) {
            String lvl;
            switch (m.messageLevel()) {
                case ERROR: lvl = "E"; break;
                case WARNING: lvl = "W"; break;
                default: lvl = "I";
            }
            String src = m.sourceId() == null ? "" : m.sourceId();
            DebugLog.add(lvl, "js " + m.messageLevel().name().toLowerCase(Locale.US) + ": " + m.message()
                    + (src.isEmpty() ? "" : " @" + src + ":" + m.lineNumber()));
            return true;
        }
    }

    // ---- Watchdog / maintenance ---------------------------------------------

    /** Detects a hung renderer: evaluateJavascript callbacks stop arriving. */
    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            h.postDelayed(this, WATCHDOG_INTERVAL_MS);
            if (web == null || mainFrameError) return;
            final long seq = ++pingSeq;
            web.evaluateJavascript("1", v -> pongSeq = seq);
            h.postDelayed(() -> {
                if (web != null && pingSeq == seq && pongSeq < seq) {
                    hangs++;
                    bump("hangs");
                    dumpMemHistory("renderer hang");
                    showOverlay("Reloading…");
                    recreate("renderer unresponsive (total " + hangs + ")", 1_000);
                }
            }, WATCHDOG_TIMEOUT_MS);
        }
    };

    private final Runnable recycle = new Runnable() {
        @Override
        public void run() {
            recycles++;
            recreate("nightly recycle", 500);
            scheduleRecycle();
        }
    };

    private void scheduleRecycle() {
        Calendar c = Calendar.getInstance();
        c.set(Calendar.HOUR_OF_DAY, RECYCLE_HOUR);
        c.set(Calendar.MINUTE, RECYCLE_MINUTE);
        c.set(Calendar.SECOND, 0);
        if (c.getTimeInMillis() <= System.currentTimeMillis() + 60_000) c.add(Calendar.DAY_OF_MONTH, 1);
        h.removeCallbacks(recycle);
        h.postDelayed(recycle, c.getTimeInMillis() - System.currentTimeMillis());
    }

    // ---- Hub URL ------------------------------------------------------------

    private String resolveHubUrl() {
        String u = normalizeHubUrl(prefs.getString("hub_url", ""));
        return u == null ? "" : u;
    }

    /** "host:8000" -> "http://host:8000/". Returns null for anything that isn't an http(s) URL with a host. */
    static String normalizeHubUrl(String s) {
        s = s == null ? "" : s.trim();
        if (s.isEmpty()) return null;
        if (!s.contains("://")) s = "http://" + s;
        Uri u = Uri.parse(s);
        String scheme = u.getScheme();
        if (u.getHost() == null || u.getHost().isEmpty()
                || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) return null;
        String path = u.getEncodedPath();
        return (path == null || path.isEmpty()) ? s + "/" : s;
    }

    private void saveHubUrl(String url) {
        prefs.edit().putString("hub_url", url).apply();
        log("hub set to " + url);
        recreate("hub changed", 200);
    }

    private static String localIp() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address) return a.getHostAddress();
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    // ---- Hidden settings: tap the top-left corner 5 times within 3 s --------

    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN && e.getX() < 100 && e.getY() < 100) {
            long now = SystemClock.elapsedRealtime();
            if (now - firstCornerTap > 3_000) { firstCornerTap = now; cornerTaps = 0; }
            if (++cornerTaps >= 5) { cornerTaps = 0; showSettings(); }
        }
        return super.dispatchTouchEvent(e);
    }

    private AlertDialog settingsDialog;

    private void showSettings() {
        if (settingsDialog != null && settingsDialog.isShowing()) return;
        final boolean firstRun = resolveHubUrl().isEmpty();
        final EditText url = new EditText(this);
        url.setSingleLine(true);
        url.setHint("hub address, e.g. http://hub-host:8000");
        url.setText(prefs.getString("hub_url", ""));
        final TextView err = new TextView(this);
        err.setTextColor(0xffe8243a);
        err.setVisibility(View.GONE);
        final TextView found = new TextView(this);
        found.setText("Searching for Black Diamond Hub\u2026");
        final android.widget.LinearLayout hubList = new android.widget.LinearLayout(this);
        hubList.setOrientation(android.widget.LinearLayout.VERTICAL);
        TextView st = new TextView(this);
        st.setTextSize(12);
        st.setText((firstRun ? "Pick your hub, or enter its address.\n\n" : "")
                + status() + "\ndebug http://" + localIp() + ":" + DebugServer.PORT + "/\n\n"
                + String.join("\n", DebugLog.recent(80)));
        ScrollView sv = new ScrollView(this);
        android.widget.LinearLayout ll = new android.widget.LinearLayout(this);
        ll.setOrientation(android.widget.LinearLayout.VERTICAL);
        ll.setPadding(32, 16, 32, 16);
        ll.addView(found);
        ll.addView(hubList);
        ll.addView(url);
        ll.addView(err);
        ll.addView(st);
        sv.addView(ll);
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle(firstRun ? "BDH Display setup" : "BDH Display " + versionName())
                .setView(sv)
                .setCancelable(!firstRun)
                .setPositiveButton("Save & connect", null);
        if (!firstRun) {
            b.setNeutralButton("Reload", (d, w) -> recreate("manual reload", 200))
             .setNegativeButton("Close", null);
        }
        settingsDialog = b.create();
        settingsDialog.setOnShowListener(d -> settingsDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String n = normalizeHubUrl(url.getText().toString());
            if (n == null) {
                err.setText("Enter a hub address like http://hub-host:8000");
                err.setVisibility(View.VISIBLE);
                return;
            }
            settingsDialog.dismiss();
            saveHubUrl(n);
        }));

        final String initialText = url.getText().toString();
        final List<HubDiscovery.Hub> latest = new java.util.ArrayList<>();
        // First run: connect by itself when exactly one hub answers and nobody has started typing.
        final Runnable autoPick = () -> {
            if (!firstRun || latest.size() != 1 || !settingsDialog.isShowing()
                    || !url.getText().toString().equals(initialText)) return;
            log("auto-selecting the only hub: " + latest.get(0).label());
            settingsDialog.dismiss();
            saveHubUrl(latest.get(0).url);
        };
        final Runnable nothingFound = () -> {
            if (latest.isEmpty()) found.setText("No hub found on this network. Enter its address below.");
        };
        final HubDiscovery disc = new HubDiscovery(this, hubs -> {
            latest.clear();
            latest.addAll(hubs);
            hubList.removeAllViews();
            found.setText(hubs.isEmpty() ? "Searching for Black Diamond Hub\u2026"
                    : hubs.size() == 1 ? "Found a hub:" : "Found " + hubs.size() + " hubs. Pick one:");
            String current = resolveHubUrl();
            for (HubDiscovery.Hub hub : hubs) {
                android.widget.Button btn = new android.widget.Button(this);
                btn.setAllCaps(false);
                btn.setText(hub.label() + "\n" + hub.url + (hub.url.equals(current) ? "  (current)" : ""));
                btn.setOnClickListener(v -> { settingsDialog.dismiss(); saveHubUrl(hub.url); });
                hubList.addView(btn);
            }
            h.removeCallbacks(autoPick);
            // Short settle so a second hub on the network gets a chance to show up.
            if (hubs.size() == 1) h.postDelayed(autoPick, 2_500);
        });
        settingsDialog.setOnDismissListener(d -> {
            disc.stop();
            h.removeCallbacks(autoPick);
            h.removeCallbacks(nothingFound);
        });
        settingsDialog.show();
        disc.start();
        h.postDelayed(nothingFound, 10_000);
    }

    // ---- Misc ---------------------------------------------------------------

    private String status() {
        long up = (SystemClock.elapsedRealtime() - startedAt) / 1000;
        return String.format(Locale.US,
                "hub %s\nip %s | webview %s\nuptime %dh%02dm | crashes %d | hangs %d | load errors %d | recycles %d",
                hubUrl, localIp(), webViewVersion(), up / 3600, (up / 60) % 60, crashes, hangs, loadErrors, recycles);
    }

    /** Exposed to the hub page as window.BDHDisplay. */
    private class Bridge {
        @JavascriptInterface
        public String info() {
            long up = (SystemClock.elapsedRealtime() - startedAt) / 1000;
            return String.format(Locale.US,
                    "{\"app\":\"bdh-display\",\"version\":\"%s\",\"webview\":\"%s\",\"uptime_s\":%d,"
                            + "\"crashes\":%d,\"hangs\":%d,\"load_errors\":%d,\"recycles\":%d}",
                    versionName(), webViewVersion(), up, crashes, hangs, loadErrors, recycles);
        }

        @JavascriptInterface
        public void reload() {
            runOnUiThread(() -> recreate("requested by page", 200));
        }

        @JavascriptInterface
        public boolean talkAvailable() {
            return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        }

        /** Streams the mic to go2rtc talk stream `stream` on the hub. Returns a session id, or "" if refused. */
        @JavascriptInterface
        public String talkStart(String stream, int port) {
            String id = Integer.toString(++talkSeq);
            String host = hubUrl == null ? null : Uri.parse(hubUrl).getHost();
            if (host == null || stream == null || !stream.matches("[A-Za-z0-9_]{1,64}") || port < 1024 || port > 65535) {
                DebugLog.w("talk refused: stream=" + stream + " port=" + port);
                h.post(() -> talkJs("state", "'error','refused','" + id + "'"));
                return id;
            }
            if (!talkAvailable()) {
                h.post(() -> talkJs("state", "'error','no mic permission','" + id + "'"));
                return id;
            }
            TalkSession old;
            // Android 9 allows one AudioRecord: free the listen mic before talk opens its own.
            ListenSession l = listen;
            if (l != null) {
                if (conversation) l.sendText("{\"type\":\"end\"}");
                AssistantPlayer p = player;
                if (p != null) p.release();
                l.stop();
            }
            synchronized (talkLock) {
                old = talk;
                if (old != null) old.stop();
                talk = new TalkSession(id, host, stream, port, talkListener);
                talk.start();
            }
            h.post(() -> { stopListen("talk"); setListenState("paused (talk)"); });
            if (old != null) {
                String oldId = old.id;
                h.post(() -> talkJs("state", "'stopped','replaced','" + oldId + "'"));
            }
            log("talk " + id + " start " + stream + " @" + host + ":" + port);
            audioBusyChanged();
            return id;
        }

        @JavascriptInterface
        public void talkStop() {
            stopTalk("page");
        }

        /**
         * 1.24 (hub #597): {"talk": bool, "conversation": bool}. Talk-back (doorbell or camera) or
         * a voice conversation in progress; an announcement doesn't start over either. Read-only.
         * Changes also come as a {@code bdh-audio-busy} event on the main frame.
         */
        @JavascriptInterface
        public String audioBusy() {
            boolean t;
            synchronized (talkLock) { t = talk != null; }
            return AudioBusy.json(t, conversation);
        }

        /**
         * Keeps the wake-word mic quiet for {@code seconds} (renew to extend, 0 to release), e.g. while
         * a camera plays sound out of the speaker. The listen socket gets silence meanwhile.
         */
        /**
         * The hub's voice assistant switch, from the home page (1.16): false drops the wake-word
         * socket and its mic at once and keeps it closed; true listens again. Only the assistant:
         * talkStart still opens the mic.
         */
        /**
         * The hub's id for the page on this screen (1.17), from {@code ws/hub/alerts/}: passed to
         * the voice app (listen URL, or a {@code screen} message on a live socket) so what the
         * assistant shows reaches this screen. A new page load brings a new id.
         */
        @JavascriptInterface
        public void screenId(String id) {
            String msg = ListenTarget.screenMessage(id);
            if (msg == null || id.equals(screenId)) return;
            screenId = id;
            ListenSession l = listen;
            if (l != null) l.sendText(msg);
        }

        /** An alert or a voice "show" screen opened (true) or closed: the assistant overlay yields to it. */
        @JavascriptInterface
        public void assistantYield(boolean on) {
            h.post(() -> { overlayYield.alert(on); applyYield(); });
        }

        @JavascriptInterface
        public void assistantEnabled(boolean on) {
            h.post(() -> setAssistantEnabled(on, "page"));
        }

        @JavascriptInterface
        public boolean listenHold(String reason, int seconds) {
            boolean held = listenHold.set(reason, seconds, SystemClock.elapsedRealtime());
            String why = held ? ListenHold.clean(reason) : null;
            h.post(() -> logHold(why));
            return held;
        }
    }

    // ---- Remote sign-in ------------------------------------------------------------
    // The page talks to RemoteSignin only over a message port this app hands the
    // top-level hub document (WallBridge). No @JavascriptInterface method can sign
    // in or set up: an app's iframe sees BDHDisplay too, but never gets the port.

    /** UI thread. */
    private void closeWallPort() {
        if (wallPort != null) {
            try { wallPort.close(); } catch (Exception ignored) { }
            wallPort = null;
        }
    }

    /** UI thread, a top-frame page finished loading: hand a hub page its port, then check in (if set up). */
    private void wallScreenPageLoaded(WebView v, String url) {
        if (v != web) return;
        final int gen = wallBridge.offer(hubUrl, url);
        if (gen < 0) return;
        final String hub = hubUrl;
        final WebMessagePort[] ports;
        try {
            ports = v.createWebMessageChannel();
        } catch (Exception e) {
            DebugLog.w("signin: no message channel: " + e);
            return;
        }
        closeWallPort();
        wallPort = ports[0];
        final WebMessagePort mine = ports[0];
        mine.setWebMessageCallback(new WebMessagePort.WebMessageCallback() {
            @Override
            public void onMessage(WebMessagePort port, WebMessage message) {
                wallMessage(gen, mine, message == null ? null : message.getData());
            }
        }, h);
        // Delivered to the main frame only, and only if its origin is the hub's.
        v.postWebMessage(new WebMessage(WallBridge.HELLO, new WebMessagePort[]{ports[1]}),
                Uri.parse(RemoteSignin.origin(hub)));
        boolean enrolled = signin.enrolledFor(hub);
        toPage(gen, mine, WallBridge.hello(enrolled));
        if (!enrolled) return;
        checkInForPage(gen, mine, hub);
    }

    /**
     * Worker: checks in for the page handed out under {@code gen} and gives it the hub's speaker
     * ticket (1.24). Run after the page loads and after a set-up or sign-in, because the ticket is
     * bound to the session the check-in leaves this WebView with. Never logs the ticket.
     */
    private void checkInForPage(int gen, WebMessagePort mine, String hub) {
        signinH.post(() -> {
            RemoteSignin.CheckIn c = signin.checkIn(hub, () -> wallBridge.alive(gen));
            if (c == null || c.fenced) return;
            if (c.forgotten) log("signin: removed at the hub, credential forgotten");
            else if (!c.ok) DebugLog.w("signin: check-in failed");
            if (c.ok && c.cookieChanged) h.post(() -> toPage(gen, mine, WallBridge.CHECKED_IN));
            String speaker = c.ok ? WallBridge.speaker(c.speaker) : null;
            if (speaker != null) h.post(() -> toPage(gen, mine, speaker));
        });
    }

    /** UI thread: a message on the port handed out under {@code gen}. */
    private void wallMessage(int gen, WebMessagePort port, String data) {
        if (web == null || port != wallPort || !wallBridge.current(gen, hubUrl, web.getUrl())) {
            DebugLog.w("signin: refused a message from a page that's gone");
            return;
        }
        final WallBridge.Msg m = WallBridge.parse(data);
        if (m == null) {
            DebugLog.w("signin: refused a malformed message");
            return;
        }
        final String hub = hubUrl;
        // Fenced by document: if the page navigates before the worker runs (or while the
        // hub answers), nothing is sent for it and no sign-in cookie is installed.
        final RemoteSignin.Fence fence = () -> wallBridge.alive(gen);
        signinH.post(() -> {
            String result = WallBridge.ENROL.equals(m.type) ? signin.enrol(hub, m.code, m.csrf, fence)
                    : signin.redeem(hub, m.grant, fence);
            boolean ok = result.startsWith("{\"ok\":true");
            log("signin: " + (WallBridge.ENROL.equals(m.type) ? (ok ? "set up" : "set-up failed " + result)
                    : (ok ? "signed in" : "not signed in " + result)));
            h.post(() -> toPage(gen, port, WallBridge.reply(m.type, result)));
            // Set up or signed in: the session changed, so the page needs a ticket for the new one.
            if (ok) h.post(() -> {
                if (port == wallPort && wallBridge.alive(gen)) checkInForPage(gen, port, hub);
            });
        });
    }

    /** UI thread: to the page on {@code port}, if it is still the one showing. */
    private void toPage(int gen, WebMessagePort port, String json) {
        if (web == null || port != wallPort || !wallBridge.current(gen, hubUrl, web.getUrl())) return;
        try {
            port.postMessage(new WebMessage(json));
        } catch (Exception e) {
            DebugLog.w("signin: page port closed: " + e);
        }
    }
    /** Logs a hold starting or ending (not every renewal). UI thread. */
    private void logHold(String why) {
        if (why == null ? holdLogged == null : why.equals(holdLogged)) return;
        if (why != null && holdLogged == null) holds++;
        log(why == null ? "listen: hold released" : "listen: held (" + why + ")");
        holdLogged = why;
        if (why != null) {
            h.removeCallbacks(holdExpiry);
            h.postDelayed(holdExpiry, ListenHold.MAX_S * 1000L + 500);
        }
    }

    /** Logs a hold that lapsed because the page stopped renewing it. */
    private final Runnable holdExpiry = new Runnable() {
        @Override public void run() {
            long left = listenHold.remainingMs(SystemClock.elapsedRealtime());
            if (left > 0) { h.postDelayed(this, left + 500); return; }
            if (holdLogged != null) { log("listen: hold expired"); holdLogged = null; }
        }
    };

    private final Object talkLock = new Object();
    private TalkSession talk;
    private int talkSeq;

    private final TalkSession.Listener talkListener = new TalkSession.Listener() {
        @Override
        public void onState(TalkSession s, String state, String detail) {
            log("talk " + s.id + " " + state + (detail.isEmpty() ? "" : " " + detail));
            if (!"talking".equals(state)) {
                synchronized (talkLock) { if (talk == s) talk = null; }
                h.postDelayed(MainActivity.this::ensureListen, 500);
                audioBusyChanged();
            }
            String d = JSONObject.quote(detail);
            h.post(() -> talkJs("state", "'" + state + "'," + d + ",'" + s.id + "'"));
        }

        @Override
        public void onLevel(TalkSession s, double dbfs) {
            String v = String.format(Locale.US, "%.1f", dbfs);
            h.post(() -> talkJs("level", v));
        }
    };

    /**
     * evaluateJavascript only runs in the top frame, but the talking page is
     * usually an app iframe inside the hub shell, so callbacks are also
     * posted to every nested frame as {bdhTalk:{fn,args}}.
     */
    private void talkJs(String fn, String args) {
        if (web == null) return;
        web.evaluateJavascript("(function(fn,a){"
                + "try{var t=window.bdhTalk;if(t&&t[fn])t[fn].apply(t,a)}catch(e){}"
                + "(function p(w){var n=0;try{n=w.frames.length}catch(e){}"
                + "for(var i=0;i<n;i++){try{var f=w.frames[i];f.postMessage({bdhTalk:{fn:fn,args:a}},'*');p(f)}catch(e){}}"
                + "})(window)})('" + fn + "',[" + args + "])", null);
    }

    private void stopTalk(String why) {
        TalkSession s;
        synchronized (talkLock) { s = talk; talk = null; }
        if (s != null) {
            s.stop();
            log("talk " + s.id + " stop (" + why + ")");
            if (!"page".equals(why)) talkJs("state", "'stopped','" + why + "','" + s.id + "'");
            h.postDelayed(this::ensureListen, 500);
            audioBusyChanged();
        }
    }

    /**
     * Any thread (1.24): re-reads talk-back and the conversation and, if that changed what the
     * page was last told, sends {@code bdh-audio-busy} to the main frame.
     */
    private void audioBusyChanged() {
        h.post(() -> {
            boolean t;
            synchronized (talkLock) { t = talk != null; }
            String d = audioBusy.set(t, conversation);
            if (d != null && web != null) web.evaluateJavascript(AudioBusy.eventJs(d), null);
        });
    }

    private void showOverlay(String msg) {
        overlay.setText(msg);
        overlay.setVisibility(View.VISIBLE);
        overlay.bringToFront();
    }

    private void log(String m) {
        DebugLog.i(m);
    }

    // ---- Debug HTTP API (see README) -----------------------------------------

    private final Runnable heartbeat = new Runnable() {
        @Override
        public void run() {
            h.postDelayed(this, HEARTBEAT_MS);
            try {
                JSONObject m = memory();
                log("heartbeat url=" + currentUrl + " page=" + pageStats + " mem=" + m);
            } catch (Exception e) {
                log("heartbeat failed: " + e);
            }
        }
    };

    private JSONObject memory() throws Exception {
        ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        Debug.MemoryInfo dm = new Debug.MemoryInfo();
        Debug.getMemoryInfo(dm);
        Runtime rt = Runtime.getRuntime();
        return new JSONObject()
                .put("sys_avail_mb", mi.availMem >> 20).put("sys_total_mb", mi.totalMem >> 20)
                .put("sys_low", mi.lowMemory).put("app_pss_mb", dm.getTotalPss() >> 10)
                .put("java_used_mb", (rt.totalMemory() - rt.freeMemory()) >> 20)
                .put("native_heap_mb", Debug.getNativeHeapAllocatedSize() >> 20);
    }

    /**
     * Redacts every string in {@code o} in place, before it is serialized (bdh-app-voice#47):
     * org.json writes {@code /} as {@code \/}, so a pass over the serialized text alone would see
     * a value split by escapes. The egress pass in DebugServer stays as a second line of defence.
     */
    private static JSONObject redacted(JSONObject o) throws Exception {
        JSONArray names = o.names();
        for (int i = 0; names != null && i < names.length(); i++) {
            String k = names.getString(i);
            o.put(k, redactedValue(o.get(k)));
        }
        return o;
    }

    private static Object redactedValue(Object v) throws Exception {
        if (v instanceof String) return LogRedact.redact((String) v);
        if (v instanceof JSONObject) return redacted((JSONObject) v);
        if (v instanceof JSONArray) {
            JSONArray a = (JSONArray) v;
            for (int i = 0; i < a.length(); i++) a.put(i, redactedValue(a.get(i)));
        }
        return v;
    }

    private JSONObject statusJson() throws Exception {
        long up = (SystemClock.elapsedRealtime() - startedAt) / 1000;
        return new JSONObject()
                .put("app", "bdh-display").put("version", versionName()).put("webview", webViewVersion())
                .put("android", android.os.Build.VERSION.RELEASE).put("model", android.os.Build.MODEL)
                .put("ip", localIp()).put("hub", hubUrl).put("url", currentUrl)
                .put("remote_signin", signin != null && signin.enrolledFor(hubUrl))
                .put("uptime_s", up).put("crashes", crashes).put("hangs", hangs)
                .put("load_errors", loadErrors).put("recycles", recycles)
                .put("main_frame_error", mainFrameError)
                .put("overlay", overlay.getVisibility() == View.VISIBLE ? String.valueOf(overlay.getText()) : null)
                .put("mic_permission", checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                .put("log_seq", DebugLog.lastSeq())
                .put("memory", memory())
                .put("page", pageStats)
                .put("last_trim_level", lastTrimLevel)
                .put("mem_history", memHistory())
                .put("lifetime", lifetimeCounters())
                .put("last_unclean_exit", jsonOrNull(prefs.getString("last_unclean_exit", null)))
                .put("token_configured", !BuildInfo.DEBUG_TOKEN_SHA256.isEmpty())
                .put("time_zone", tzState)
                .put("listen", listenJson())
                .put("render", renderJson());
    }

    private static Object jsonOrNull(String s) {
        try {
            return s == null ? JSONObject.NULL : new JSONObject(s);
        } catch (Exception e) {
            return s;
        }
    }

    // ---- Crash/OOM diagnostics -----------------------------------------------

    private synchronized void bump(String counter) {
        prefs.edit().putLong("n_" + counter, prefs.getLong("n_" + counter, 0) + 1).apply();
    }

    private JSONObject lifetimeCounters() throws Exception {
        JSONObject j = new JSONObject();
        for (String c : COUNTERS) j.put(c, prefs.getLong("n_" + c, 0));
        return j;
    }

    private JSONArray memHistory() {
        synchronized (memRing) {
            return new JSONArray(memRing);
        }
    }

    /** Classifies how the previous process ended; for unexplained deaths, recovers its logcat. */
    private void checkPreviousRun() {
        bootId = readBootId();
        Properties prev = marker.readPrevious();
        if (prev == null) return;
        long pkgUpdated = 0;
        String version = "?";
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            pkgUpdated = pi.lastUpdateTime;
            version = String.valueOf(pi.versionCode);
        } catch (Exception ignored) {
        }
        String reason = RunMarker.classify(prev, bootId, SystemClock.elapsedRealtime(), version, pkgUpdated);
        switch (reason) {
            case RunMarker.EXIT_REBOOT: bump("reboots"); break;
            case RunMarker.EXIT_UPGRADE: bump("upgrades"); break;
            case RunMarker.EXIT_BACKGROUND: bump("bg_kills"); break;
            default: bump("process_deaths");
        }
        try {
            JSONObject j = new JSONObject().put("reason", reason)
                    .put("detected_at", new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).format(new Date()));
            for (String k : prev.stringPropertyNames()) j.put(k, prev.getProperty(k));
            prefs.edit().putString("last_unclean_exit", j.toString()).apply();
        } catch (Exception ignored) {
        }
        DebugLog.w("previous run ended uncleanly: " + reason + " " + prev);
        String stallKill = prefs.getString(P_STALL_LAST, null);
        if (stallKill != null) {
            DebugLog.w("previous run was ended by the stall watchdog: " + stallKill);
            prefs.edit().remove(P_STALL_LAST).apply();
        }
        if (RunMarker.EXIT_DIED.equals(reason)) {
            // EXIT_DIED means the same kernel boot (a reboot classifies as EXIT_REBOOT).
            final String pid = prev.getProperty("pid", "");
            long started;
            try {
                started = Long.parseLong(prev.getProperty("started_wall_ms", "0"));
            } catch (NumberFormatException e) {
                started = 0;
            }
            final long prevStarted = started;
            diag.post(() -> {
                // Same uid survives a restart, so the dead pid's lines (and its tombstone) are still readable.
                List<String> lines = RunMarker.filterLogcat(
                        logcatLines("-d", "-v", "threadtime", "-b", "main,system,crash", "-t", "5000"), pid, 200);
                DebugLog.w("prev-logcat pid " + pid + " (" + lines.size() + " lines):\n" + String.join("\n", lines));
                try {
                    int p = Integer.parseInt(pid);
                    if (prevStarted <= 0) return;
                    FaultScanner prevScan = new FaultScanner(android.os.Process.myUid(), prevStarted);
                    FaultScanner.Batch b = prevScan.scan(logcatLines("-d", "-v", "threadtime", "-v", "epoch",
                            "-v", "uid", "-b", "main,system,crash", "-t", "5000"), p, null);
                    if (b.faults > 0) {
                        faultInherited = true;
                        DebugLog.w("previous run (pid " + pid + ") logged " + b.faults + " graphics fault line(s): "
                                + String.join(",", b.kinds));
                    }
                } catch (NumberFormatException ignored) {
                }
            });
        }
    }

    private static String readBootId() {
        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                new FileInputStream("/proc/sys/kernel/random/boot_id"), StandardCharsets.UTF_8))) {
            String s = br.readLine();
            return s == null ? "" : s.trim();
        } catch (Exception e) {
            return "";
        }
    }

    private static final String PAGE_STATS_JS = "(function(){var v=0,p=0,f=0;"
            + "function s(d){try{var vs=d.querySelectorAll('video');v+=vs.length;"
            + "for(var i=0;i<vs.length;i++)if(!vs[i].paused&&!vs[i].ended&&vs[i].readyState>2)p++;"
            + "var fr=d.querySelectorAll('iframe');f+=fr.length;"
            + "for(var j=0;j<fr.length;j++){try{s(fr[j].contentDocument)}catch(e){}}}catch(e){}}"
            + "s(document);var m=performance.memory;"
            + "return 'videos='+v+' playing='+p+' iframes='+f"
            + "+(m?' heap='+Math.round(m.usedJSHeapSize/1048576)+'MB':'')+' path='+location.pathname})()";

    /** Every SAMPLE_MS: page stats (UI thread), then memory sample + marker write (diag thread). */
    private final Runnable sampler = new Runnable() {
        @Override
        public void run() {
            h.postDelayed(this, SAMPLE_MS);
            if (web != null && !mainFrameError) {
                web.evaluateJavascript(PAGE_STATS_JS, v -> {
                    try {
                        pageStats = new JSONArray("[" + v + "]").optString(0, "");
                    } catch (Exception e) {
                        pageStats = String.valueOf(v);
                    }
                });
            }
            diag.post(MainActivity.this::sampleAndMark);
        }
    };

    /** Diag thread only. */
    private void sampleAndMark() {
        String mem;
        try {
            JSONObject m = memory();
            mem = "pss=" + m.optLong("app_pss_mb") + " native=" + m.optLong("native_heap_mb")
                    + " java=" + m.optLong("java_used_mb") + " sys_avail=" + m.optLong("sys_avail_mb")
                    + (m.optBoolean("sys_low") ? " SYS_LOW" : "");
        } catch (Exception e) {
            mem = "mem? " + e;
        }
        String entry = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()) + " " + mem
                + (lastTrimLevel >= 0 ? " trim=" + lastTrimLevel : "") + " " + pageStats;
        synchronized (memRing) {
            memRing.addLast(entry);
            while (memRing.size() > SAMPLE_RING) memRing.removeFirst();
        }
        writeMarker(mem);
    }

    /** Diag thread only. */
    private void writeMarker(String mem) {
        boolean talking;
        synchronized (talkLock) { talking = talk != null; }
        Map<String, String> s = new HashMap<>();
        s.put("pid", String.valueOf(android.os.Process.myPid()));
        try {
            s.put("version", String.valueOf(getPackageManager().getPackageInfo(getPackageName(), 0).versionCode));
        } catch (Exception ignored) {
        }
        s.put("boot_id", bootId);
        s.put("started_wall_ms", String.valueOf(startedWallMs));
        s.put("updated_wall_ms", String.valueOf(System.currentTimeMillis()));
        s.put("elapsed_ms", String.valueOf(SystemClock.elapsedRealtime()));
        s.put("uptime_s", String.valueOf((SystemClock.elapsedRealtime() - startedAt) / 1000));
        s.put("url", currentUrl);
        s.put("mem", mem);
        s.put("page", pageStats);
        s.put("trim", String.valueOf(lastTrimLevel));
        s.put("talk", talking ? "1" : "0");
        s.put("crashes", String.valueOf(crashes));
        s.put("hangs", String.valueOf(hangs));
        s.put("stopped", stopped ? "1" : "0");
        try {
            synchronized (marker) {
                if (!destroyed) marker.write(s);
            }
        } catch (Exception e) {
            DebugLog.w("marker write failed: " + e);
        }
    }

    /** Logs the recent memory samples (plus a fresh one), at most once per MEM_DUMP_THROTTLE_MS. */
    private void dumpMemHistory(String why) {
        long now = SystemClock.elapsedRealtime();
        synchronized (memRing) {
            if (lastMemDump != 0 && now - lastMemDump < MEM_DUMP_THROTTLE_MS) return;
            lastMemDump = now;
        }
        diag.post(() -> {
            sampleAndMark();
            List<String> copy;
            synchronized (memRing) { copy = new ArrayList<>(memRing); }
            DebugLog.w("mem history (" + why + "):\n" + String.join("\n", copy));
        });
    }

    private DebugServer.Response route(DebugServer.Request r) throws Exception {
        switch (r.path) {
            case "/":
                return DebugServer.Response.text(200, "BDH Display " + versionName() + " debug API\n"
                        + "GET  /status                 app/webview/memory state\n"
                        + "GET  /logs?since=SEQ&n=500   app log (ring buffer); X-Log-Seq = last seq\n"
                        + "GET  /logs/file?kb=256       persisted log incl. previous runs\n"
                        + "GET  /logcat?n=500           this process's logcat\n"
                        + "GET  /screenshot?scale=0.5   JPEG of the window (includes video)\n"
                        + "GET  /discover?secs=6        browse mDNS for hubs (_bdh-hub._tcp)\n"
                        + "POST /eval   body=JS         [token] run JS in the main frame, returns JSON\n"
                        + "POST /reload                 [token] recreate the WebView\n"
                        + "POST /navigate?url=URL       [token] load a URL\n"
                        + "POST /hub?url=URL            [token] set the hub address and reconnect\n"
                        + "POST /debug/stall?ms=N       [token] block the main thread N ms (max 60000; stall-watchdog test)\n"
                        + "POST /debug/wave?mode=cycle  [token] test-only: drive the assistant overlay with synthetic levels\n"
                        + "     ?state=wake|listening|thinking|speaking|end|offline|error  hold one state; ?mode=off stops;\n"
                        + "     ?stats=reset clears the overlay's frame stats (in /status assistant.overlay)\n"
                        + "     ?replay=barge|listen  scripted voice-app messages + muted reply PCM through the real paths\n"
                        + "     ?palette=night|day|auto  force the overlay palette from its next show\n"
                        + "token: X-Debug-Token header\n");
            case "/status":
                return DebugServer.Response.json(redacted(statusJson()).toString(2));
            case "/logs": {
                long since = Long.parseLong(r.q("since", "0"));
                int n = Integer.parseInt(r.q("n", "500"));
                List<DebugLog.Entry> es = DebugLog.since(since, n);
                if ("json".equals(r.q("format", ""))) {
                    JSONArray a = new JSONArray();
                    for (DebugLog.Entry e : es) a.put(new JSONObject().put("seq", e.seq).put("line", e.line));
                    return DebugServer.Response.json(redacted(new JSONObject().put("last", DebugLog.lastSeq()).put("lines", a)).toString());
                }
                StringBuilder sb = new StringBuilder();
                for (DebugLog.Entry e : es) sb.append(e.seq).append(' ').append(e.line).append('\n');
                return DebugServer.Response.text(200, sb.toString());
            }
            case "/logs/file":
                return new DebugServer.Response(200, "text/plain; charset=utf-8",
                        DebugLog.fileTail(Integer.parseInt(r.q("kb", "256")) * 1024));
            case "/logcat":
                return DebugServer.Response.text(200, logcat(Integer.parseInt(r.q("n", "500"))));
            case "/screenshot":
                return screenshot(Float.parseFloat(r.q("scale", "0.5")));
            case "/discover": {
                final AtomicReference<List<HubDiscovery.Hub>> res = new AtomicReference<>(Collections.emptyList());
                final AtomicReference<HubDiscovery> d = new AtomicReference<>();
                runOnUiThread(() -> { d.set(new HubDiscovery(this, res::set)); d.get().start(); });
                Thread.sleep(Math.min(20, Long.parseLong(r.q("secs", "6"))) * 1000);
                runOnUiThread(() -> { if (d.get() != null) d.get().stop(); });
                JSONArray a = new JSONArray();
                for (HubDiscovery.Hub hub : res.get())
                    a.put(new JSONObject().put("service", hub.service).put("name", hub.name)
                            .put("location", hub.location).put("url", hub.url));
                return DebugServer.Response.json(redacted(new JSONObject().put("type", HubDiscovery.TYPE).put("hubs", a)).toString(2));
            }
            case "/eval":
            case "/reload":
            case "/navigate":
            case "/hub":
                if (!"POST".equals(r.method)) return DebugServer.Response.text(400, "POST only\n");
                if (!r.authorized()) return DebugServer.Response.text(401, "missing/invalid X-Debug-Token\n");
                return control(r);
            case "/debug/stall": {
                DebugStall.Decision d = debugStall.check(r.method, r.authorized(), r.q("ms", ""));
                if (d.status != 200) return DebugServer.Response.text(d.status, d.message + "\n");
                final long ms = d.ms;
                DebugLog.w("debug API stall: blocking the main thread for " + ms + " ms");
                runOnUiThread(() -> {
                    try {
                        SystemClock.sleep(ms);
                    } finally {
                        debugStall.done();
                    }
                });
                return DebugServer.Response.json(new JSONObject().put("ok", true).put("ms", ms).toString());
            }
            case "/debug/wave": {
                if (!"POST".equals(r.method)) return DebugServer.Response.text(400, "POST only\n");
                if (!r.authorized()) return DebugServer.Response.text(401, "missing/invalid X-Debug-Token\n");
                final String mode = r.q("mode", ""), st = r.q("state", ""), stats = r.q("stats", "");
                final String rp = r.q("replay", ""), pal = r.q("palette", "");
                final String plan = !st.isEmpty() ? st : mode;
                if (!plan.isEmpty() && !"off".equals(plan) && !"cycle".equals(plan) && !WAVE_HOLDS.contains(plan)) {
                    return DebugServer.Response.text(400, "mode=cycle|off or state=" + WAVE_HOLDS + "\n");
                }
                if (!rp.isEmpty() && !"barge".equals(rp) && !"listen".equals(rp)) {
                    return DebugServer.Response.text(400, "replay=barge|listen\n");
                }
                if (!pal.isEmpty() && !"night".equals(pal) && !"day".equals(pal) && !"auto".equals(pal)) {
                    return DebugServer.Response.text(400, "palette=night|day|auto\n");
                }
                final String[] err = {null};
                final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
                runOnUiThread(() -> {
                    try {
                        if ("reset".equals(stats)) juniper().stats.reset();
                        if (!plan.isEmpty()) waveInject(plan);
                        if (!rp.isEmpty()) err[0] = startReplay(rp);
                        // After startReplay (its waveInject("off") clears the override); the replay's wake is
                        // posted behind this runnable, so its show() sees the palette.
                        if (!pal.isEmpty()) AssistantOverlay.paletteOverride = "auto".equals(pal) ? null : pal;
                    } finally {
                        done.countDown();
                    }
                });
                done.await(3, java.util.concurrent.TimeUnit.SECONDS);
                if (err[0] != null) return DebugServer.Response.text(409, err[0] + "\n");
                return DebugServer.Response.json(new JSONObject().put("ok", true).put("plan", plan)
                        .put("replay", rp).put("palette", pal).toString());
            }
            default:
                return DebugServer.Response.text(404, "not found\n");
        }
    }

    private DebugServer.Response control(DebugServer.Request r) throws Exception {
        if ("/reload".equals(r.path)) {
            runOnUiThread(() -> recreate("debug API reload", 200));
            return DebugServer.Response.json("{\"ok\":true}");
        }
        if ("/navigate".equals(r.path)) {
            final String url = r.q("url", r.body.trim());
            if (url.isEmpty()) return DebugServer.Response.text(400, "url required\n");
            runOnUiThread(() -> { log("debug API navigate " + url); if (web != null) web.loadUrl(url); });
            return DebugServer.Response.json("{\"ok\":true}");
        }
        if ("/hub".equals(r.path)) {
            final String n = normalizeHubUrl(r.q("url", r.body.trim()));
            if (n == null) return DebugServer.Response.text(400, "valid http(s) url required\n");
            runOnUiThread(() -> {
                if (settingsDialog != null && settingsDialog.isShowing()) settingsDialog.dismiss();
                saveHubUrl(n);
            });
            return DebugServer.Response.json(redacted(new JSONObject().put("ok", true).put("hub", n)).toString());
        }
        final String code = r.body;
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicReference<String> res = new AtomicReference<>();
        runOnUiThread(() -> {
            if (web == null) { res.set("null"); done.countDown(); return; }
            web.evaluateJavascript(code, v -> { res.set(v); done.countDown(); });
        });
        if (!done.await(Long.parseLong(r.q("timeout", "10")), TimeUnit.SECONDS)) {
            return DebugServer.Response.text(504, "eval timed out (renderer busy or hung?)\n");
        }
        // The page's own JSON (no tree here to walk): DebugServer redacts it per string value.
        return DebugServer.Response.json(res.get() == null ? "null" : res.get());
    }

    private DebugServer.Response screenshot(float scale) throws Exception {
        final View dv = getWindow().getDecorView();
        final int w = dv.getWidth(), ht = dv.getHeight();
        if (w <= 0 || ht <= 0) return DebugServer.Response.text(503, "window not laid out\n");
        final Bitmap full = Bitmap.createBitmap(w, ht, Bitmap.Config.ARGB_8888);
        final CountDownLatch done = new CountDownLatch(1);
        final int[] result = {-1};
        h.post(() -> PixelCopy.request(getWindow(), full, rc -> { result[0] = rc; done.countDown(); }, h));
        if (!done.await(10, TimeUnit.SECONDS)) return DebugServer.Response.text(504, "screenshot timed out\n");
        if (result[0] != PixelCopy.SUCCESS) return DebugServer.Response.text(500, "PixelCopy failed: " + result[0] + "\n");
        scale = Math.max(0.1f, Math.min(1f, scale));
        Bitmap out = scale < 1f ? Bitmap.createScaledBitmap(full, (int) (w * scale), (int) (ht * scale), true) : full;
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        out.compress(Bitmap.CompressFormat.JPEG, 80, bos);
        return new DebugServer.Response(200, "image/jpeg", bos.toByteArray());
    }

    private static String logcat(int n) {
        List<String> lines = logcatLines("-d", "-v", "time", "-t", String.valueOf(Math.max(1, n)));
        StringBuilder sb = new StringBuilder();
        for (String l : lines) sb.append(l).append('\n');
        return sb.toString();
    }

    private static List<String> logcatCmd(String... args) {
        List<String> cmd = new ArrayList<>();
        cmd.add("logcat");
        Collections.addAll(cmd, args);
        return cmd;
    }

    /** A bounded logcat read (LOG_TIMEOUT_MS, LOG_MAX): a hung or flooding child is destroyed. */
    private static List<String> logcatLines(String... args) {
        LogReader.Result r = LogReader.run(logcatCmd(args), LOG_TIMEOUT_MS, LOG_MAX);
        if (r.ok()) return r.lines;
        List<String> out = new ArrayList<>(r.lines);
        out.add("logcat " + r.status);
        return out;
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        lastTrimLevel = level;
        DebugLog.w("onTrimMemory level=" + level);
        if (level == TRIM_MEMORY_RUNNING_CRITICAL) bump("low_memory");
        if (level == TRIM_MEMORY_RUNNING_LOW || level == TRIM_MEMORY_RUNNING_CRITICAL || level >= TRIM_MEMORY_MODERATE) {
            dumpMemHistory("onTrimMemory " + level);
        }
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        DebugLog.w("onLowMemory");
        bump("low_memory");
        dumpMemHistory("onLowMemory");
    }

    @Override
    protected void onStart() {
        super.onStart();
        stopped = false;
        stallPolicy.event(SystemClock.uptimeMillis(), StallPolicy.STARTED, true);
        diag.post(this::sampleAndMark);
    }

    @Override
    protected void onStop() {
        log("onStop");
        stopped = true;
        stallPolicy.event(SystemClock.uptimeMillis(), StallPolicy.STARTED, false);
        diag.post(this::sampleAndMark);
        super.onStop();
    }

    private String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    private static String webViewVersion() {
        PackageInfo p = WebView.getCurrentWebViewPackage();
        return p == null ? "?" : p.versionName;
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        stallPolicy.event(SystemClock.uptimeMillis(), StallPolicy.FOCUS, hasFocus);
        if (hasFocus) {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    @Override
    public void onBackPressed() {
        if (fullscreenView != null) exitFullscreen();
        else if (web != null && web.canGoBack()) web.goBack();
    }

    @Override
    protected void onResume() {
        super.onResume();
        stallPolicy.event(SystemClock.uptimeMillis(), StallPolicy.RESUMED, true);
        log("onResume");
        if (web != null) { web.onResume(); web.resumeTimers(); }
        paused = false;
        ensureListen();
    }

    @Override
    protected void onPause() {
        // Keep the hub running even if Connect briefly overlays something.
        log("onPause");
        stallPolicy.event(SystemClock.uptimeMillis(), StallPolicy.RESUMED, false);
        stopTalk("pause");
        paused = true;
        stopListen("pause");
        // Test-only injector and replays: never left running behind a pause.
        if (waveSynthetic || replay != null) waveInject("off");
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        log("onDestroy");
        stallPolicy.event(SystemClock.uptimeMillis(), StallPolicy.STARTED, null);
        h.removeCallbacksAndMessages(null);
        try {
            if (screenReceiver != null) unregisterReceiver(screenReceiver);
            if (displayListener != null) {
                ((android.hardware.display.DisplayManager) getSystemService(DISPLAY_SERVICE))
                        .unregisterDisplayListener(displayListener);
            }
        } catch (Throwable ignored) {
        }
        stopListen("destroy");
        if (debugServer != null) debugServer.shutdown();
        destroyWebView();
        // Clean shutdown: no marker means the next start won't count this run as a death.
        synchronized (marker) {
            destroyed = true;
            marker.clear();
        }
        diagThread.quitSafely();
        signinThread.quitSafely();
        if (renderThread != null) renderThread.quitSafely();
        if (framesThread != null) framesThread.quitSafely();
        if (stallWd != null) stallWd.interrupt();
        super.onDestroy();
    }
}
