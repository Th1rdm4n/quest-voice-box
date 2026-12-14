package com.muse.questvoice;

import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.InputStreamReader;

/**
 * Minimal root shell helper. Every command and its output can be mirrored
 * to a log callback so failures are screenshot-able on the phone.
 */
public final class RootShell {

    public interface Log {
        void line(String s);
    }

    public static final class Result {
        public final int exit;
        public final String out;
        Result(int exit, String out) { this.exit = exit; this.out = out; }
        public boolean ok() { return exit == 0; }
    }

    /** True if `su -c id` succeeds and reports uid=0. Triggers Magisk prompt. */
    public static boolean hasRoot(Log log) {
        Result r = run("id", log, false);
        boolean ok = r.ok() && r.out.contains("uid=0");
        if (log != null) log.line("[root] id -> exit=" + r.exit + " " + r.out.trim()
                + (ok ? " (root OK)" : " (NO ROOT)"));
        return ok;
    }

    /** Run one command via su -c, capture combined output. */
    public static Result run(String cmd, Log log, boolean echo) {
        if (echo && log != null) log.line("[su] " + cmd);
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd});
            String out = readAll(p);
            int exit = p.waitFor();
            if (echo && log != null && !out.trim().isEmpty()) {
                log.line("     -> " + out.trim().replace("\n", "\n        "));
            }
            return new Result(exit, out);
        } catch (Exception e) {
            if (log != null) log.line("[su] FAILED to exec: " + e);
            return new Result(-1, String.valueOf(e));
        }
    }

    public static Result run(String cmd, Log log) {
        return run(cmd, log, true);
    }

    /**
     * Run a batch of commands in ONE su session (faster, one Magisk grant).
     * Stops are not enforced — each command's failure is reported via a
     * marker line so the log shows exactly which step broke. Returns true
     * if every command exited 0.
     */
    public static boolean runBatch(String[] cmds, Log log) {
        try {
            Process p = Runtime.getRuntime().exec("su");
            DataOutputStream os = new DataOutputStream(p.getOutputStream());
            for (int i = 0; i < cmds.length; i++) {
                os.writeBytes(cmds[i] + "\n");
                os.writeBytes("echo \"__QVB_" + i + "_$?\"\n");
            }
            os.writeBytes("exit\n");
            os.flush();
            String out = readAll(p);
            p.waitFor();

            boolean allOk = true;
            String[] lines = out.split("\n");
            int idx = 0;
            StringBuilder pending = new StringBuilder();
            for (String line : lines) {
                if (line.startsWith("__QVB_")) {
                    String[] parts = line.split("_");
                    int code = -1;
                    try { code = Integer.parseInt(parts[parts.length - 1].trim()); }
                    catch (Exception ignored) { }
                    if (log != null) {
                        log.line("[su] " + cmds[idx] + "  => " + code
                                + (pending.length() > 0
                                   ? "\n        " + pending.toString().trim()
                                           .replace("\n", "\n        ")
                                   : ""));
                    }
                    if (code != 0) allOk = false;
                    idx++;
                    pending.setLength(0);
                } else if (!line.trim().isEmpty()) {
                    pending.append(line).append('\n');
                }
            }
            return allOk;
        } catch (Exception e) {
            if (log != null) log.line("[su] batch FAILED: " + e);
            return false;
        }
    }

    private static String readAll(Process p) throws Exception {
        BufferedReader r = new BufferedReader(
                new InputStreamReader(p.getInputStream()));
        BufferedReader e = new BufferedReader(
                new InputStreamReader(p.getErrorStream()));
        StringBuilder sb = new StringBuilder();
        // Drain stderr on a side thread so a full pipe can't deadlock us.
        final StringBuilder err = new StringBuilder();
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String l;
                    while ((l = e.readLine()) != null) err.append(l).append('\n');
                } catch (Exception ignored) { }
            }
        });
        t.start();
        String l;
        while ((l = r.readLine()) != null) sb.append(l).append('\n');
        t.join(2000);
        if (err.length() > 0) sb.append(err);
        return sb.toString();
    }
}
