package com.blackdiamondlodge.display;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * Decides when a frozen UI (main looper silent) is bad enough to kill this process so Connect starts
 * a fresh one. Pure: the {@code stall-wd} thread feeds it the clock and acts on {@link #decide}; the
 * activity callbacks and the display/screen listeners feed it {@link #event}s. All times are
 * {@code SystemClock.uptimeMillis()}, which stops in deep sleep, so a suspend never looks like a stall.
 *
 * <p>Eligibility (all must be {@code TRUE}; any {@code null} is unknown, never eligible):
 * <ul>
 *   <li>{@link #INTERACTIVE}: {@code PowerManager.isInteractive} / screen on-off broadcasts;</li>
 *   <li>{@link #DISPLAY}: the default display is {@code STATE_ON} (DisplayListener);</li>
 *   <li>{@link #STARTED}, {@link #RESUMED}: the activity is started and resumed (an overlay pauses it);</li>
 *   <li>{@link #FOCUS}: the kiosk window has input focus (nothing on top of it).</li>
 * </ul>
 * Every change of any input is delivered as its own event (listeners and lifecycle callbacks, not only
 * the watchdog's poll), so an off-then-on that happens entirely between two polls still counts. Each
 * change starts a new generation: the outstanding ping is cancelled and the wake grace restarts, so a
 * watchdog that runs before the main looper after wake can't count the sleep as a stall. The poll
 * also passes the time spent in suspend ({@code elapsedRealtime - uptimeMillis}); if it grew, the
 * device slept, which is a change as well.
 *
 * <p>The kill is two-phase ({@link #killPath}): {@link #decide} arms it for the current ping, the
 * caller reserves it in the durable ledger ({@code commit()}), the screen state is read again, and
 * {@link #confirm} checks that the same ping is still unanswered, nothing changed and the hub
 * setting is still on. Only then the process is killed. A reservation whose confirm fails is not
 * taken back: it costs a cap slot, never an extra kill.
 */
final class StallPolicy {
    static final long STALL_MS = 30_000, GRACE_MS = 60_000, MIN_AGE_MS = 60_000, RECOVERY_QUIET_MS = 60_000,
            CAP_WINDOW_MS = 60 * 60_000;
    /** More suspend time than this between two polls counts as a sleep/wake. */
    static final long SLEEP_JUMP_MS = 1_000;
    static final int CAP = 3;

    static final String INTERACTIVE = "interactive", DISPLAY = "display", STARTED = "started",
            RESUMED = "resumed", FOCUS = "focus";
    private static final String[] INPUTS = {INTERACTIVE, DISPLAY, STARTED, RESUMED, FOCUS};

    static final String KILL = "kill", OK = "ok", OFF = "screen_off", HIDDEN = "not_in_front", UNKNOWN = "screen_unknown",
            GRACE = "wake_grace", YOUNG = "process_young", RECOVERING = "renderer_recovery",
            SETTING_OFF = "would_kill_setting_off", CAPPED = "capped", NO_BOOT = "no_boot_id",
            RESERVE_FAILED = "reserve_failed", ABORTED = "aborted_after_reserve";

    private final Map<String, Boolean> state = new HashMap<>();
    private long gen, graceFrom, sleepMs = -1;
    private long pingGen = -1, pingSent, pingToken, pongToken = -1;
    private long tokens;
    /** The ping a KILL decision was made for (gen, token), or -1. */
    private long armedGen = -1, armedToken = -1;

    /** One input changed (or was re-reported). Returns the generation. */
    synchronized long event(long now, String input, Boolean value) {
        if (!state.containsKey(input) || !same(state.get(input), value)) {
            state.put(input, value);
            bump(now);
        }
        return gen;
    }

    /**
     * The watchdog's poll: the polled inputs, plus the device's total suspend time so far
     * ({@code elapsedRealtime - uptimeMillis}, or -1 if unknown). A suspend since the last poll is a change.
     */
    synchronized long poll(long now, Boolean interactive, Boolean display, long suspendMs) {
        if (suspendMs >= 0) {
            if (sleepMs >= 0 && suspendMs - sleepMs > SLEEP_JUMP_MS) bump(now);
            sleepMs = suspendMs;
        }
        event(now, INTERACTIVE, interactive);
        event(now, DISPLAY, display);
        return gen;
    }

    private void bump(long now) {
        gen++;
        graceFrom = now;
        pingGen = -1; // the outstanding ping belonged to the old state
        armedGen = -1;
    }

    private static boolean same(Boolean a, Boolean b) {
        return a == null ? b == null : a.equals(b);
    }

    /** TRUE when every input is TRUE, FALSE when one is FALSE (and none unknown), null when any is unknown. */
    synchronized Boolean eligible() {
        boolean all = true;
        for (String k : INPUTS) {
            Boolean v = state.get(k);
            if (v == null) return null;
            all &= v;
        }
        return all;
    }

    /** Screen on (interactive and display on), for telemetry; null if unknown. */
    synchronized Boolean screenOn() {
        Boolean i = state.get(INTERACTIVE), d = state.get(DISPLAY);
        if (Boolean.FALSE.equals(i) || Boolean.FALSE.equals(d)) return false;
        return i == null || d == null ? null : true;
    }

    /** The kiosk is in front (started, resumed, focused), for telemetry; null if unknown. */
    synchronized Boolean inFront() {
        Boolean s = state.get(STARTED), r = state.get(RESUMED), f = state.get(FOCUS);
        if (Boolean.FALSE.equals(s) || Boolean.FALSE.equals(r) || Boolean.FALSE.equals(f)) return false;
        return s == null || r == null || f == null ? null : true;
    }

    /** Uptime since which the screen has been continuously eligible, or -1 if it isn't now. */
    synchronized long eligibleSince() {
        return Boolean.TRUE.equals(eligible()) ? graceFrom : -1;
    }

    synchronized long generation() { return gen; }

    /** One eligibility generation's view, read under one lock: what a render sample reports. */
    static final class Snapshot {
        final long gen, eligibleSince;
        final Boolean screenOn, inFront;

        Snapshot(long gen, long eligibleSince, Boolean screenOn, Boolean inFront) {
            this.gen = gen;
            this.eligibleSince = eligibleSince;
            this.screenOn = screenOn;
            this.inFront = inFront;
        }
    }

    synchronized Snapshot snapshot() {
        return new Snapshot(gen, eligibleSince(), screenOn(), inFront());
    }

    /**
     * A renderer recovery (recreate) is starting. Disarms any KILL decision; {@link #confirm} also
     * refuses while the recovery is within {@link #RECOVERY_QUIET_MS}. Synchronized with
     * {@link #confirmAndKill}, so a recovery either lands before the confirm (no kill) or never starts.
     */
    synchronized void recovery(long now) {
        recoveryAt = now;
        armedGen = -1;
    }

    private long recoveryAt = -1;

    private boolean recovering(long now, long lastRecovery) {
        long r = Math.max(recoveryAt, lastRecovery);
        return r >= 0 && now - r < RECOVERY_QUIET_MS;
    }

    /** A new ping token to post to the main looper, or -1 if one is still outstanding in this generation. */
    synchronized long ping(long now) {
        if (pingGen == gen && pongToken != pingToken) return -1;
        pingGen = gen;
        pingSent = now;
        pingToken = ++tokens;
        return pingToken;
    }

    /** Called on the main looper when ping {@code token} runs. */
    synchronized void pong(long token) {
        if (token == pingToken) pongToken = token;
    }

    /** How long the main looper has ignored this generation's ping; 0 if answered, -1 if no ping yet. */
    synchronized long stallMs(long now) {
        if (pingGen != gen) return -1;
        return pongToken == pingToken ? 0 : Math.max(0, now - pingSent);
    }

    /**
     * @param processStart uptime when this process started
     * @param lastRecovery uptime of the last renderer recovery (recreate), or -1
     * @param restartFrozen the hub's "Restart frozen screens" from a fresh verified reply (else false)
     * @param bootId the kernel boot id; null or empty means "don't kill"
     * @param ledgerBoot / ledger the stored kill times and the boot they belong to
     */
    synchronized String decide(long now, long processStart, long lastRecovery, boolean restartFrozen,
                               String bootId, String ledgerBoot, List<Long> ledger) {
        armedGen = -1;
        String why = gate(now);
        if (why != null) return why;
        if (now - processStart < MIN_AGE_MS) return YOUNG;
        if (recovering(now, lastRecovery)) return RECOVERING;
        if (!restartFrozen) return SETTING_OFF;
        if (bootId == null || bootId.isEmpty()) return NO_BOOT;
        if (recent(now, bootId, ledgerBoot, ledger).size() >= CAP) return CAPPED;
        armedGen = gen;
        armedToken = pingToken;
        return KILL;
    }

    /** Screen and stall gates (null = stalled on an eligible screen). */
    private String gate(long now) {
        Boolean e = eligible();
        if (e == null) return UNKNOWN;
        if (!e) return Boolean.FALSE.equals(screenOn()) ? OFF : HIDDEN;
        if (now - graceFrom < GRACE_MS) return GRACE;
        return stallMs(now) < STALL_MS ? OK : null;
    }

    /**
     * After the reservation: the KILL decision still holds for the very same ping. Nothing changed
     * (same generation, so no screen, focus or lifecycle event and no suspend), the ping is still
     * unanswered and still the current one, no renderer recovery has started, and the hub setting is
     * still on.
     */
    synchronized boolean confirm(long now, boolean restartFrozen, long lastRecovery) {
        if (armedGen < 0 || armedGen != gen || armedToken != pingToken || pingGen != gen) return false;
        if (pongToken == armedToken) return false;
        if (recovering(now, lastRecovery)) return false;
        return restartFrozen && gate(now) == null;
    }

    /** {@link #confirm}, then {@code kill} while still holding the lock (so no recovery can start in between). */
    synchronized boolean confirmAndKill(long now, boolean restartFrozen, long lastRecovery, Runnable kill) {
        if (!confirm(now, restartFrozen, lastRecovery)) return false;
        kill.run();
        return true;
    }

    /** The screen inputs the kill path reads again after the reservation. */
    interface Recheck {
        /** Polls the screen state into the policy (as {@link #poll}). */
        void run(StallPolicy p);
    }

    /**
     * The kill path after a KILL decision: reserve durably, read the screen again, confirm, kill.
     * Returns {@link #KILL} only when {@code kill} ran.
     */
    static String killPath(StallPolicy p, long now, String bootId, Ledger ledger, Recheck recheck,
                           BooleanSupplier restartFrozen, java.util.function.LongSupplier lastRecovery,
                           java.util.function.LongSupplier clock, Runnable kill) {
        if (!tryReserve(now, bootId, ledger)) return RESERVE_FAILED;
        try {
            recheck.run(p);
        } catch (RuntimeException e) {
            return ABORTED;
        }
        boolean on = restartFrozen.getAsBoolean();
        long rec = lastRecovery.getAsLong();
        return p.confirmAndKill(clock.getAsLong(), on, rec, kill) ? KILL : ABORTED;
    }

    /** The kill times within the cap window, for this boot only. */
    static List<Long> recent(long now, String bootId, String ledgerBoot, List<Long> ledger) {
        List<Long> out = new ArrayList<>();
        if (ledger == null || bootId == null || !bootId.equals(ledgerBoot)) return out;
        for (Long t : ledger) if (t != null && t <= now && now - t < CAP_WINDOW_MS) out.add(t);
        return out;
    }

    /** The ledger to commit before killing: this boot's recent kills plus now. */
    static List<Long> reserve(long now, String bootId, String ledgerBoot, List<Long> ledger) {
        List<Long> out = recent(now, bootId, ledgerBoot, ledger);
        out.add(now);
        return out;
    }

    /** Where the kill ledger is kept (prefs). {@link #commit} must be durable (SharedPreferences.commit). */
    interface Ledger {
        String boot();
        List<Long> times();
        boolean commit(String boot, List<Long> times);
    }

    /** Reserves a kill in the ledger first. False (no kill) if the write fails. */
    static boolean tryReserve(long now, String bootId, Ledger ledger) {
        if (bootId == null || bootId.isEmpty()) return false;
        try {
            return ledger.commit(bootId, reserve(now, bootId, ledger.boot(), ledger.times()));
        } catch (RuntimeException e) {
            return false;
        }
    }

    static String encode(List<Long> ledger) {
        StringBuilder sb = new StringBuilder();
        for (Long t : ledger) {
            if (sb.length() > 0) sb.append(',');
            sb.append(t);
        }
        return sb.toString();
    }

    static List<Long> decode(String s) {
        List<Long> out = new ArrayList<>();
        if (s == null || s.isEmpty()) return out;
        for (String p : s.split(",")) {
            try {
                out.add(Long.parseLong(p.trim()));
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }
}
