package com.muse.questvoice;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.BufferedReader;
import java.io.FileReader;

/**
 * Async-bind guardrail (v0.5.2).
 *
 * Why: the Pixel 7a's 5.10 f_uac2 increments a STATIC AS-OUT
 * bNumEndpoints on every bind with c_sync=async (see
 * GadgetManager.Variant). Correct (2 = data + feedback) only on the
 * first async bind since boot; every later bind presents an invalid
 * configuration descriptor, and the accumulated count also poisons
 * later adaptive binds (descriptor claims endpoints that don't
 * exist). Only a reboot resets the kernel count.
 *
 * Dec 14, 2026 hardware result: adaptive sync streamed mic audio to
 * Windows after a reboot, but the Quest routed audio to USB and
 * opened no streams — leading hypothesis is the Quest/Android USB
 * audio stack wants async + feedback on the speaker path. That makes
 * the next Quest test a one-shot: reboot, select Async, start the
 * bridge exactly once. This class makes that shot foolproof and
 * self-documenting:
 *
 *  - Tracks async binds per boot in SharedPreferences
 *    {bootId, asyncBindCount}, keyed by
 *    /proc/sys/kernel/random/boot_id (read directly when SELinux
 *    allows, via root at bridge start otherwise; /proc/uptime
 *    boot-wall-clock heuristic if boot_id is unreadable).
 *  - Incremented ONLY when an async gadget actually binds to the
 *    UDC (GadgetManager.bindWithRetry), never on mere selection or
 *    a failed start.
 *
 * Honest limitation, stated in the UI: the counter only sees binds
 * made by v0.5.2+. An async bind from an earlier version earlier in
 * the same boot is invisible. Snapshot.unknownRisk() flags that
 * case — tracking first observed this boot at a large uptime — so
 * the UI/dialog can say "count unknown, reboot to be sure" instead
 * of claiming a clean boot.
 *
 * Prefs live in their own file ("qvb_boot_guard"), NOT
 * GadgetManager's "qvb_gadget": restoreUsb() clear()s that file on
 * every successful teardown, which would wipe the count on stop.
 */
public final class AsyncBindGuard {

    private static final String PREFS = "qvb_boot_guard";
    private static final String BOOT_ID_PATH =
            "/proc/sys/kernel/random/boot_id";
    /** Tracking first observed later than this into a boot = an
     *  earlier-version async bind this boot can't be ruled out. */
    public static final long UNKNOWN_UPTIME_THRESHOLD_SEC = 600;

    private AsyncBindGuard() { }

    public static final class Snapshot {
        public String bootId = "";        // "" = unreadable
        public long uptimeSec = -1;       // -1 = unreadable
        public int asyncBindCount = 0;    // tracked (v0.5.2+) binds
        public long firstSeenUptimeSec = -1;
        public boolean newBootObserved = false;

        public boolean bootIdKnown() { return !bootId.isEmpty(); }

        /** Count may under-report: tracking began late this boot. */
        public boolean unknownRisk() {
            return asyncBindCount == 0
                    && (firstSeenUptimeSec < 0
                        || firstSeenUptimeSec
                                > UNKNOWN_UPTIME_THRESHOLD_SEC);
        }

        public String shortBootId() {
            if (bootId.isEmpty()) return "<unreadable without root>";
            return bootId.length() > 13
                    ? bootId.substring(0, 13) + "…" : bootId;
        }

        /** One-line form for the exported log. */
        public String describe() {
            return "boot_id=" + (bootId.isEmpty() ? "<unreadable>" : bootId)
                    + " uptime=" + (uptimeSec < 0 ? "<unreadable>"
                            : uptimeSec + "s (" + formatUptime(uptimeSec)
                                    + ")")
                    + " trackedAsyncBindsThisBoot=" + asyncBindCount
                    + " (v0.5.2+ binds only)"
                    + " firstSeenUptime="
                    + (firstSeenUptimeSec < 0 ? "<unknown>"
                            : firstSeenUptimeSec + "s")
                    + (newBootObserved ? " [new boot observed, count reset]"
                                       : "")
                    + (unknownRisk()
                            ? " [UNKNOWN RISK: tracking started late this"
                              + " boot, earlier-version async binds would"
                              + " not be counted]"
                            : "");
        }
    }

    public static String formatUptime(long sec) {
        if (sec < 0) return "unknown";
        long d = sec / 86400, h = (sec % 86400) / 3600;
        long m = (sec % 3600) / 60, s = sec % 60;
        if (d > 0) return d + "d " + h + "h " + m + "m";
        if (h > 0) return h + "h " + m + "m";
        if (m > 0) return m + "m " + s + "s";
        return s + "s";
    }

    /**
     * Read boot identity + tracked count, resetting the count when a
     * new boot is observed. Direct /proc reads first (no Magisk
     * prompt on app open); root reads only when useRoot is set
     * (bridge start, where root is already granted) and the direct
     * read failed.
     */
    public static synchronized Snapshot snapshot(Context ctx,
                                                 boolean useRoot,
                                                 RootShell.Log log) {
        Snapshot snap = new Snapshot();
        snap.bootId = readFirstLine(BOOT_ID_PATH);
        snap.uptimeSec = readUptimeSec();
        if (useRoot && snap.bootId.isEmpty()) {
            snap.bootId = RootShell.run(
                    "cat " + BOOT_ID_PATH + " 2>/dev/null",
                    log, false).out.trim();
        }
        if (useRoot && snap.uptimeSec < 0) {
            snap.uptimeSec = parseUptime(RootShell.run(
                    "cat /proc/uptime 2>/dev/null", log, false).out);
        }
        if (!snap.bootId.matches("[A-Za-z0-9-]+")) snap.bootId = "";

        SharedPreferences p =
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String storedBootId = p.getString("bootId", "");
        long storedBootWall = p.getLong("bootWallSec", -1);
        long bootWall = snap.uptimeSec >= 0
                ? System.currentTimeMillis() / 1000 - snap.uptimeSec : -1;

        boolean sameBoot;
        if (snap.bootIdKnown()) {
            sameBoot = snap.bootId.equals(storedBootId);
        } else if (bootWall >= 0 && storedBootWall >= 0
                && storedBootId.isEmpty()) {
            // boot_id unreadable: same boot iff the implied boot
            // wall-clock matches the stored one (clock drift and
            // read jitter tolerated; a reboot moves it by the whole
            // previous uptime, far outside this window in practice).
            sameBoot = Math.abs(bootWall - storedBootWall) <= 180;
        } else {
            sameBoot = false;
        }

        if (sameBoot) {
            snap.asyncBindCount = p.getInt("asyncBindCount", 0);
            snap.firstSeenUptimeSec = p.getLong("firstSeenUptimeSec", -1);
        } else {
            // New boot (or first run ever): kernel count was reset
            // by the reboot, so the tracked count resets too. But
            // if we first observe this boot at a large uptime, an
            // earlier-version async bind may already have happened
            // — firstSeenUptimeSec records that for unknownRisk().
            snap.newBootObserved = true;
            snap.asyncBindCount = 0;
            snap.firstSeenUptimeSec = snap.uptimeSec;
            p.edit()
                    .putString("bootId", snap.bootId)
                    .putInt("asyncBindCount", 0)
                    .putLong("firstSeenUptimeSec", snap.firstSeenUptimeSec)
                    .putLong("bootWallSec", bootWall)
                    .commit();
        }
        return snap;
    }

    /**
     * Record one ACTUAL async UDC bind (called by GadgetManager only
     * after the UDC write sticks, with c_sync=async). Committed
     * synchronously: the count must survive a crash/reboot, since
     * the kernel-side corruption it mirrors does. Returns the new
     * count for this boot.
     */
    public static synchronized int recordAsyncBind(Context ctx,
                                                   RootShell.Log log) {
        Snapshot snap = snapshot(ctx, true, log);
        int next = snap.asyncBindCount + 1;
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("bootId", snap.bootId)
                .putInt("asyncBindCount", next)
                .commit();
        if (log != null) {
            log.line("[boot-guard] Async bind recorded: tracked async"
                    + " binds this boot = " + next + " (" + snap.describe()
                    + "). Kernel bNumEndpoints has now incremented;"
                    + " descriptor is valid for THIS bind only if it was"
                    + " the first async bind since boot. Any later bridge"
                    + " start this boot — any variant — presents an"
                    + " invalid descriptor until the phone reboots.");
        }
        return next;
    }

    private static String readFirstLine(String path) {
        try {
            BufferedReader r = new BufferedReader(new FileReader(path));
            try {
                String line = r.readLine();
                return line == null ? "" : line.trim();
            } finally {
                r.close();
            }
        } catch (Exception e) {
            return "";
        }
    }

    private static long readUptimeSec() {
        return parseUptime(readFirstLine("/proc/uptime"));
    }

    private static long parseUptime(String text) {
        if (text == null) return -1;
        String t = text.trim();
        if (t.isEmpty()) return -1;
        try {
            return (long) Double.parseDouble(t.split("\\s+")[0]);
        } catch (Exception e) {
            return -1;
        }
    }
}
