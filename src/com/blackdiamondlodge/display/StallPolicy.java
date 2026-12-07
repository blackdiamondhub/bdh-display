package com.blackdiamondlodge.display;

import java.util.ArrayList;
import java.util.List;

/**
 * Decides when a frozen UI (main looper silent) is bad enough to kill this process so Connect starts
 * a fresh one. Pure: the {@code stall-wd} thread feeds it the clock and the screen state and acts on
 * {@link #decide}. All times are {@code SystemClock.uptimeMillis()}, which stops in deep sleep, so a
 * suspend never looks like a stall.
 *
 * <p>Screen state: every change of {@code screenOn} or {@code visible} (including to or from unknown)
 * starts a new generation. That invalidates the outstanding ping and restarts the wake grace, so a
 * watchdog that runs before the main looper after wake can't count the sleep as a stall.
 *
 * <p>The kill cap is a ledger of kill times for the current boot ({@code boot_id}), stored by the
 * caller with {@code commit()} before it kills: {@link #reserve} returns the new ledger, and the
 * caller must not kill if the write fails.
 */
final class StallPolicy {
    static final long STALL_MS = 30_000, GRACE_MS = 60_000, MIN_AGE_MS = 60_000, RECOVERY_QUIET_MS = 60_000,
            CAP_WINDOW_MS = 60 * 60_000;
    static final int CAP = 3;

    static final String KILL = "kill", OK = "ok", OFF = "screen_off", UNKNOWN = "screen_unknown",
            GRACE = "wake_grace", YOUNG = "process_young", RECOVERING = "renderer_recovery",
            SETTING_OFF = "setting_off", CAPPED = "capped", NO_BOOT = "no_boot_id", STALLED = "stalled";

    private Boolean on, visible;
    private boolean seenState;
    private long gen, graceFrom;
    private long pingGen = -1, pingSent, pingToken, pongToken = -1;
    private long tokens;

    /** Feed the current screen state; returns the generation. */
    synchronized long observe(long now, Boolean screenOn, Boolean isVisible) {
        if (!seenState || !same(screenOn, on) || !same(isVisible, visible)) {
            seenState = true;
            on = screenOn;
            visible = isVisible;
            gen++;
            graceFrom = now;
            pingGen = -1; // the outstanding ping belonged to the old state
        }
        return gen;
    }

    private static boolean same(Boolean a, Boolean b) {
        return a == null ? b == null : a.equals(b);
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
     * @param restartFrozen the hub's "Restart frozen screens" setting (cached; default on)
     * @param bootId the kernel boot id; null or empty means "don't kill"
     * @param ledgerBoot / ledger the stored kill times and the boot they belong to
     */
    synchronized String decide(long now, long processStart, long lastRecovery, boolean restartFrozen,
                               String bootId, String ledgerBoot, List<Long> ledger) {
        if (on == null || visible == null) return UNKNOWN;
        if (!on || !visible) return OFF;
        if (now - graceFrom < GRACE_MS) return GRACE;
        long stall = stallMs(now);
        if (stall < STALL_MS) return OK;
        if (now - processStart < MIN_AGE_MS) return YOUNG;
        if (lastRecovery >= 0 && now - lastRecovery < RECOVERY_QUIET_MS) return RECOVERING;
        if (!restartFrozen) return SETTING_OFF;
        if (bootId == null || bootId.isEmpty()) return NO_BOOT;
        if (recent(now, bootId, ledgerBoot, ledger).size() >= CAP) return CAPPED;
        return KILL;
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
