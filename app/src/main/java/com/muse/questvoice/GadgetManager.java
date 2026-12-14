package com.muse.questvoice;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * ConfigFS UAC2 gadget setup/teardown via root shell.
 *
 * The overall approach — modify the existing g1 gadget in place, soft
 * unbind (write empty to UDC) with hard-unbind fallback
 * (sys.usb.config=none), live SELinux policy so the app can open
 * /dev/snd/*, stop adbd during the session, restore via
 * `svc usb setFunctions` on teardown — is adapted from
 * Flopster101/usbaudiobridge (GPLv3, https://github.com/Flopster101/
 * usbaudiobridge), simplified for Pixel/AOSP devices. This file is
 * therefore GPLv3; see LICENSE-GPLv3-usbaudiobridge.txt in the project.
 *
 * Pixel notes: Pixels expose the gadget at /config/usb_gadget/g1 with
 * config b.1, managed by the AOSP USB gadget HAL (libpixelusb). Creating
 * a second gadget is not reliable on Pixels, so we reconfigure g1 and
 * put it back afterwards. Saved original state is persisted in
 * SharedPreferences so a crash mid-session can still restore USB.
 */
public final class GadgetManager {

    private static final String G = "/config/usb_gadget/g1";
    private static final String PREFS = "qvb_gadget";
    public static final int RATE = 48000;

    public static final class Preflight {
        public boolean root;
        public String uac2 = "unknown";   // y / n / unknown
        public String uac1 = "unknown";
        public boolean configfs;
        public String udcs = "";
        public String sysUsbConfig = "";
    }

    /**
     * Gadget descriptor profiles for A/B testing against the Quest host.
     * Direction naming follows f_uac2/u_audio kernel semantics, which
     * are from the ALSA/gadget side and easy to get backwards:
     *   p_* = ALSA Playback = USB-IN  = mic audio phone -> host
     *   c_* = ALSA Capture  = USB-OUT = game audio host -> phone
     * (f_uac2.c: "Playback(USB-IN)", "Capture(USB-OUT)"; u_audio.c
     * uac_pcm_open: PLAYBACK substream channels = num_channels(p_chmask),
     * CAPTURE = num_channels(c_chmask), channels_min = channels_max.)
     * v0.3.0 had these swapped, so the "mono mic" profile actually
     * configured a stereo mic + mono speaker, and opening the mic PCM
     * with 1 channel against channels_min=max=2 failed hw_params on
     * every period combo. v0.2.1's stereo mic enumerated on the Quest
     * (speakers muted) but no stream ever opened; real USB headsets the
     * Quest is tested with are stereo-out / MONO mic and Horizon OS
     * capture is mono 48 kHz, so mono mic is the default. The other
     * profiles isolate which direction the Quest's HAL objects to.
     * Note: this 5.10 kernel's f_uac2 exposes only c/p_chmask, srate,
     * ssize, c_sync, fb_max, req_number — no volume/mute/terminal
     * attrs, so feature units are unavailable; don't claim otherwise.
     */
    public enum Profile {
        QUEST_HEADSET("Quest headset (mono mic)", 1, 3),
        STEREO_MIC("Stereo mic (v0.2 style)", 3, 3),
        MIC_ONLY("Mic only (mono, no game audio)", 1, 0),
        SPEAKER_ONLY("Speaker only (no mic)", 0, 3);

        public final String label;
        public final int pChmask;   // USB-IN: mic, phone -> host
        public final int cChmask;   // USB-OUT: game audio, host -> phone
        Profile(String label, int p, int c) {
            this.label = label; this.pChmask = p; this.cChmask = c;
        }
        public int micChannels() { return Integer.bitCount(pChmask); }
        public int gameChannels() { return Integer.bitCount(cChmask); }
    }

    private final Context ctx;
    private final RootShell.Log log;
    private String boundUdc = "";

    /** UDC name the gadget is bound to (for state polling), or "". */
    public String boundUdc() { return boundUdc; }

    public GadgetManager(Context ctx, RootShell.Log log) {
        this.ctx = ctx;
        this.log = log;
    }

    // ------------------------------------------------------------ preflight

    public Preflight preflight() {
        Preflight pf = new Preflight();
        pf.root = RootShell.hasRoot(log);
        if (!pf.root) {
            log.line("[preflight] No root — gadget route unavailable. "
                    + "Root with Magisk first, then tap Start bridge and grant the prompt.");
            return pf;
        }
        RootShell.Result cfg = RootShell.run(
                "zcat /proc/config.gz 2>/dev/null | grep -E 'CONFIG_USB_CONFIGFS_F_UAC[12][= ]'",
                log);
        pf.uac2 = parseConfig(cfg.out, "CONFIG_USB_CONFIGFS_F_UAC2");
        pf.uac1 = parseConfig(cfg.out, "CONFIG_USB_CONFIGFS_F_UAC1");
        log.line("[preflight] UAC2=" + pf.uac2 + " UAC1=" + pf.uac1);

        pf.configfs = RootShell.run("test -d " + G, log).ok();
        log.line("[preflight] " + G + " present: " + pf.configfs);

        pf.udcs = RootShell.run("ls /sys/class/udc 2>/dev/null", log).out.trim();
        log.line("[preflight] UDC controllers: " + pf.udcs.replace("\n", " "));

        pf.sysUsbConfig = RootShell.run("getprop sys.usb.config", log).out.trim();
        log.line("[preflight] sys.usb.config=" + pf.sysUsbConfig);
        RootShell.run("ls " + G + "/configs/b.1/ 2>/dev/null; cat " + G + "/UDC 2>/dev/null", log);
        return pf;
    }

    private static String parseConfig(String out, String key) {
        for (String line : out.split("\n")) {
            line = line.trim();
            if (line.startsWith(key + "=")) {
                return line.substring(key.length() + 1).trim().toLowerCase();
            }
            if (line.equals("# " + key + " is not set")) return "n";
        }
        return out.trim().isEmpty() ? "unknown" : "n";
    }

    // --------------------------------------------------------------- enable

    /**
     * Configure + bind the UAC2 gadget. Returns the ALSA card index of
     * the gadget, or -1 on failure (log explains which step).
     */
    public int enable(Profile profile) {
        log.line("[gadget] Profile: " + profile.label
                + " (p_chmask=" + profile.pChmask + " mic " + profile.micChannels()
                + "ch, c_chmask=" + profile.cChmask + " game "
                + profile.gameChannels() + "ch, 48 kHz S16)");
        saveOriginalState();

        if (!softUnbind()) {
            log.line("[gadget] Soft unbind failed (HAL rebinding) — hard unbind. "
                    + "ADB will drop until bridge stops.");
            if (!hardUnbind()) {
                log.line("[gadget] ERROR: could not release USB hardware. Aborting.");
                return -1;
            }
        }
        softUnbind(); // ensure fully unbound; result ignored

        applySelinuxPolicy();

        String fn = G + "/functions/uac2.0";
        String[] cmds = {
            "rm -f " + G + "/configs/b.1/f* || true",
            "rmdir " + G + "/functions/uac1.0 2>/dev/null || true",
            "rmdir " + G + "/functions/uac2.0 2>/dev/null || true",
            // Identity: Linux Foundation VID/PID forces the host to
            // re-enumerate instead of reusing a cached Pixel descriptor.
            "echo 0x1d6b > " + G + "/idVendor",
            "echo 0x0104 > " + G + "/idProduct",
            "echo 0x0248 > " + G + "/bcdDevice",
            "echo 0x0200 > " + G + "/bcdUSB",
            // Device class: f_uac2 emits an Interface Association
            // Descriptor grouping its AudioControl + AudioStreaming
            // interfaces. The IAD ECN / ADC spec require the device
            // descriptor to declare EF/02/01 (Miscellaneous / Common
            // Class / IAD) or Windows won't detect the IAD and group
            // the interfaces properly (Microsoft IAD doc). We used to
            // inherit whatever the Pixel HAL left here — for adb/mtp
            // that's typically 00/00/00. Set it explicitly.
            "echo 0xEF > " + G + "/bDeviceClass",
            "echo 0x02 > " + G + "/bDeviceSubClass",
            "echo 0x01 > " + G + "/bDeviceProtocol",
            // EP0 packet size: 64 is the high-speed value. Inherited
            // value could be the SuperSpeed encoding (9) if the HAL
            // set it for SS MTP/adb, which is invalid at HS.
            "echo 64 > " + G + "/bMaxPacketSize0 2>/dev/null || true",
            // Force high-speed so the link speed matches bcdUSB=0x0200
            // and bMaxPacketSize0=64. The Pixel 7a is SS-capable; on a
            // PC SS port with an SS cable the gadget could otherwise
            // enumerate at SuperSpeed presenting USB 2.0 descriptors
            // (no BOS, wrong EP0 size) — a classic Windows "Invalid
            // Configuration Descriptor" trigger. UAC2 headsets are HS
            // devices anyway; the Quest link is HS. Guarded: attr
            // absent on some kernels. Original restored on teardown.
            "echo high-speed > " + G + "/max_speed 2>/dev/null || true",
            // Neutralize Microsoft OS descriptors. Android init sets
            // os_desc/use=1, qw_sign="MSFT100", b_vendor_code=0x1 on g1
            // for MTP/adb Windows compat. Kernel bug (fixed upstream
            // Aug 2025, present in this 5.10.107): configfs bind only
            // ever SETS cdev->use_os_string, never clears it, so after
            // adb/mtp has bound once, rebinding with a function that
            // has no OS descriptors (uac2) still answers the OS string
            // descriptor — incorrectly — making the device
            // unrecognizable on Windows. Writing os_desc/use=0 does
            // NOT clear the stuck flag. Workaround: keep use=1 so
            // this bind copies OUR qw_sign into cdev, but make the
            // signature non-Microsoft so Windows ignores OS
            // descriptors entirely and enumerates normally. Original
            // qw_sign/use restored on teardown (MTP needs MSFT100).
            "printf '%s' 'QVB1000' > " + G + "/os_desc/qw_sign 2>/dev/null || true",
            "echo 1 > " + G + "/os_desc/use 2>/dev/null || true",
            "mkdir -p " + fn,
            // What attrs does this kernel's f_uac2 actually expose?
            // (terminal_type etc. only exist on newer kernels.)
            "ls " + fn,
            // p_* = mic to host (USB-IN), c_* = game audio from host
            // (USB-OUT). See Profile comment — v0.3.0 had this swapped.
            "echo " + RATE + " > " + fn + "/p_srate",
            "echo " + profile.pChmask + " > " + fn + "/p_chmask",
            "echo 2 > " + fn + "/p_ssize",
            "echo " + RATE + " > " + fn + "/c_srate",
            "echo " + profile.cChmask + " > " + fn + "/c_chmask",
            "echo 2 > " + fn + "/c_ssize",
            // No volume/mute feature units or terminal-type writes:
            // the 7a's 5.10 f_uac2 doesn't expose those attrs at all
            // (ls above shows the full set), so v0.3.0's guarded
            // writes silently no-op'd. Feature units unavailable.
            "echo 2 > " + fn + "/req_number 2>/dev/null || true",
            // Config power attrs: log what the Pixel HAL left, then
            // present plain bus-powered 500 mA like a headset dongle.
            "cat " + G + "/configs/b.1/bmAttributes " + G
                    + "/configs/b.1/MaxPower 2>/dev/null",
            "echo 0x80 > " + G + "/configs/b.1/bmAttributes 2>/dev/null || true",
            "echo 500 > " + G + "/configs/b.1/MaxPower 2>/dev/null || true",
            // Read back the effective function config for the log.
            "for a in p_chmask c_chmask p_srate c_srate p_ssize c_ssize"
                    + " c_sync fb_max req_number; do echo -n \"$a=\";"
                    + " cat " + fn + "/$a 2>/dev/null || echo '?'; done",
            "mkdir -p " + G + "/strings/0x409",
            "echo 'Quest Voice Box' > " + G + "/strings/0x409/manufacturer",
            "echo 'Quest Voice Box Mic' > " + G + "/strings/0x409/product",
            "echo 'QVB-0001' > " + G + "/strings/0x409/serialnumber",
            "mkdir -p " + G + "/configs/b.1/strings/0x409",
            "echo 'Quest Voice Box' > " + G + "/configs/b.1/strings/0x409/configuration",
            "ln -s " + fn + " " + G + "/configs/b.1/f1",
        };
        boolean ok = RootShell.runBatch(cmds, log);
        boolean fnExists = RootShell.run("test -d " + fn, log).ok();
        if (!fnExists) {
            log.line("[gadget] ERROR: could not create uac2.0 function — kernel "
                    + "likely lacks CONFIG_USB_CONFIGFS_F_UAC2. See preflight above.");
            restoreUsb();
            return -1;
        }
        if (!ok) {
            log.line("[gadget] WARNING: some config writes failed (see log). "
                    + "Trying to bind anyway.");
        }
        logDescriptorReadback("pre-bind, what the host will see");

        // adbd would fight over the composite; park it for the session.
        RootShell.run("setprop ctl.stop adbd", log);
        sleep(500);

        if (!bindWithRetry()) {
            log.line("[gadget] ERROR: UDC bind failed after retries.");
            restoreUsb();
            return -1;
        }
        RootShell.run("setprop sys.usb.state uac2", log);
        log.line("[gadget] UAC2 gadget bound. Plug into the Quest now "
                + "(or replug if already connected).");
        // Negotiated speed/state at bind time (host may not be attached
        // yet; UDC watcher logs transitions during the session).
        RootShell.run("for u in /sys/class/udc/*; do echo -n \"$u state=\";"
                + " cat $u/state 2>/dev/null; echo -n ' speed=';"
                + " cat $u/current_speed 2>/dev/null; echo; done", log);

        int card = findCard(profile);
        if (card < 0) {
            log.line("[gadget] ERROR: gadget bound but no UAC2 ALSA card found "
                    + "in /proc/asound/cards.");
            RootShell.run("cat /proc/asound/cards", log);
            return -1;
        }
        RootShell.runBatch(new String[]{
            "chmod 666 /dev/snd/pcmC" + card + "D0c 2>/dev/null || true",
            "chmod 666 /dev/snd/pcmC" + card + "D0p 2>/dev/null || true",
            "chmod 666 /dev/snd/controlC" + card + " 2>/dev/null || true",
            "ls -l /dev/snd/ | grep -E 'pcmC" + card + "|controlC" + card + "'",
        }, log);
        log.line("[gadget] Gadget ALSA card = " + card + ". Bridge audio starting.");
        return card;
    }

    // -------------------------------------------------------------- disable

    public void disable() {
        log.line("[gadget] Disabling gadget, restoring USB to system control...");
        RootShell.runBatch(new String[]{
            "rm -f " + G + "/configs/b.1/f1 || true",
            "rm -f " + G + "/configs/b.1/f2 || true",
            "rmdir " + G + "/functions/uac2.0 2>/dev/null || true",
            "rmdir " + G + "/functions/uac1.0 2>/dev/null || true",
        }, log);
        restoreIdentity();
        restoreUsb();
        log.line("[gadget] Gadget disabled. If USB/ADB looks dead, toggle "
                + "USB debugging or reboot — state was saved, nothing is permanent.");
    }

    // -------------------------------------------------------------- helpers

    private boolean softUnbind() {
        String udc = udcContent();
        if (udc.isEmpty() || udc.equals("none")) {
            log.line("[gadget] UDC already unbound.");
            return true;
        }
        log.line("[gadget] Soft unbind (UDC='" + udc + "')...");
        RootShell.run("chmod 666 " + G + "/UDC; echo '' > " + G + "/UDC", log);
        for (int i = 0; i < 8; i++) {
            sleep(400);
            String cur = udcContent();
            if (cur.isEmpty() || cur.equals("none")) {
                log.line("[gadget] Soft unbind OK.");
                return true;
            }
        }
        log.line("[gadget] Soft unbind failed — system keeps rebinding.");
        return false;
    }

    private boolean hardUnbind() {
        RootShell.run("setprop sys.usb.config none", log);
        for (int i = 0; i < 10; i++) {
            sleep(500);
            String cur = udcContent();
            if (cur.isEmpty() || cur.equals("none")) {
                log.line("[gadget] Hard unbind OK.");
                return true;
            }
        }
        return false;
    }

    private String udcContent() {
        return RootShell.run("cat " + G + "/UDC 2>/dev/null", null, false).out.trim();
    }

    private boolean bindWithRetry() {
        String udcs = RootShell.run("ls /sys/class/udc", log).out.trim();
        String udc = null;
        for (String u : udcs.split("\n")) {
            u = u.trim();
            if (!u.isEmpty() && !u.contains("dummy")) { udc = u; break; }
            if (udc == null && !u.isEmpty()) udc = u;
        }
        if (udc == null) {
            log.line("[gadget] ERROR: no UDC controller in /sys/class/udc.");
            return false;
        }
        for (int attempt = 1; attempt <= 5; attempt++) {
            log.line("[gadget] Binding to " + udc + " (attempt " + attempt + ")...");
            RootShell.run("chmod 666 " + G + "/UDC; echo '' > " + G + "/UDC", log);
            sleep(200);
            RootShell.Result r = RootShell.run(
                    "echo '" + udc + "' > " + G + "/UDC 2>&1; cat " + G + "/UDC", log);
            String[] lines = r.out.trim().split("\n");
            String current = lines.length > 0 ? lines[lines.length - 1].trim() : "";
            if (current.equals(udc)) {
                sleep(300);
                if (udcContent().equals(udc)) {
                    boundUdc = udc;
                    log.line("[gadget] Bound to " + udc + ".");
                    return true;
                }
            }
            log.line("[gadget] Bind did not stick (UDC='" + current + "').");
            sleep(800);
        }
        return false;
    }

    private int findCard(Profile profile) {
        for (int i = 0; i < 10; i++) {
            RootShell.Result r = RootShell.run(
                    "cat /proc/asound/cards | grep -iE 'UAC[12][[:space:]_-]*Gadget|UAC[12]Gadget' "
                    + "| head -n1 | awk '{print $1}'", log);
            String digits = r.out.replaceAll("[^0-9]", "");
            if (!digits.isEmpty()) {
                int card = Integer.parseInt(digits);
                // ALSA capture node (D0c) = game audio from host;
                // playback node (D0p) = mic to host. Only the nodes
                // for enabled directions need to exist.
                boolean needC = profile.gameChannels() > 0;
                boolean needP = profile.micChannels() > 0;
                boolean hasC = RootShell.run(
                        "test -e /dev/snd/pcmC" + card + "D0c", log).ok();
                boolean hasP = RootShell.run(
                        "test -e /dev/snd/pcmC" + card + "D0p", log).ok();
                if ((!needC || hasC) && (!needP || hasP)) {
                    return card;
                }
                log.line("[gadget] Card " + card + " listed but pcm device missing, retrying...");
            }
            sleep(500);
        }
        return -1;
    }

    /**
     * Without this, SELinux denies the app process access to /dev/snd/*
     * even with chmod 666. Live policy via Magisk's magiskpolicy.
     */
    private void applySelinuxPolicy() {
        String[] rules = {
            "typeattribute audio_device mlstrustedobject",
            "allow untrusted_app_all audio_device chr_file { read write open ioctl getattr map }",
            "allow untrusted_app_all audio_device dir { search getattr read open }",
        };
        String[] candidates = {
            "/data/adb/magisk/magiskpolicy",
            "/data/adb/magisk/supolicy",
            "/sbin/magiskpolicy",
            "/data/adb/ap/bin/magiskpolicy",
        };
        String bin = null;
        for (String c : candidates) {
            if (RootShell.run("test -f " + c, null, false).ok()) { bin = c; break; }
        }
        if (bin == null) {
            RootShell.Result mp = RootShell.run("magisk --path 2>/dev/null", log);
            String tmp = mp.out.trim();
            if (!tmp.isEmpty()
                    && RootShell.run("test -f " + tmp + "/magiskpolicy", null, false).ok()) {
                bin = tmp + "/magiskpolicy";
            }
        }
        if (bin == null) {
            // KernelSU fallback
            if (RootShell.run("test -f /data/adb/ksu/bin/ksud", null, false).ok()) {
                StringBuilder sb = new StringBuilder();
                for (String rule : rules) sb.append(rule).append('\n');
                RootShell.run("printf '%s' '" + sb + "' > /data/local/tmp/qvb_policy.te", log);
                RootShell.run("/data/adb/ksu/bin/ksud sepolicy apply /data/local/tmp/qvb_policy.te", log);
                log.line("[gadget] SELinux rules applied via ksud.");
                return;
            }
            log.line("[gadget] WARNING: no magiskpolicy found — /dev/snd access "
                    + "may be denied by SELinux. If PCM open fails, this is why.");
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (String rule : rules) sb.append(rule).append('\n');
        RootShell.run("printf '%s' '" + sb + "' > /data/local/tmp/qvb_policy.te", log);
        RootShell.Result r = RootShell.run(bin + " --live --apply /data/local/tmp/qvb_policy.te", log);
        log.line("[gadget] SELinux policy " + (r.ok() ? "applied" : "FAILED")
                + " via " + bin + ".");
    }

    // ------------------------------------------------- save/restore state

    // Descriptor fields we overwrite in enable() and must restore.
    // Paths relative to G. os_desc/qw_sign needs printf (no newline),
    // handled specially in restore.
    private static final String[] DESC_FIELDS = {
        "idVendor", "idProduct", "bcdUSB", "bcdDevice",
        "bDeviceClass", "bDeviceSubClass", "bDeviceProtocol",
        "bMaxPacketSize0", "max_speed",
        "os_desc/use", "os_desc/qw_sign", "os_desc/b_vendor_code",
        "configs/b.1/bmAttributes", "configs/b.1/MaxPower",
    };

    private String readField(String rel) {
        return RootShell.run("cat " + G + "/" + rel + " 2>/dev/null",
                null, false).out.trim();
    }

    /** Dump every descriptor field a host can see, for the exported log. */
    private void logDescriptorReadback(String when) {
        StringBuilder sb = new StringBuilder();
        sb.append("[gadget] Descriptor readback (").append(when).append("):");
        for (String f : DESC_FIELDS) {
            String v = readField(f);
            sb.append(' ').append(f).append('=')
              .append(v.isEmpty() ? "<absent>" : v);
        }
        sb.append(" configs=").append(
                RootShell.run("ls " + G + "/configs 2>/dev/null",
                        null, false).out.trim().replace("\n", ","));
        sb.append(" b.1/functions=").append(
                RootShell.run("ls " + G + "/configs/b.1 2>/dev/null",
                        null, false).out.trim().replace("\n", ","));
        sb.append(" os_desc=").append(
                RootShell.run("ls " + G + "/os_desc 2>/dev/null",
                        null, false).out.trim().replace("\n", ","));
        log.line(sb.toString());
    }

    private void saveOriginalState() {
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (p.contains("sysUsbConfig")) {
            log.line("[gadget] Original USB state already saved from earlier session.");
            return;
        }
        String sys = RootShell.run("getprop sys.usb.config", log).out.trim();
        if (sys.isEmpty()) {
            sys = RootShell.run("getprop persist.sys.usb.config", log).out.trim();
        }
        String man = RootShell.run("cat " + G + "/strings/0x409/manufacturer 2>/dev/null", log).out.trim();
        String prod = RootShell.run("cat " + G + "/strings/0x409/product 2>/dev/null", log).out.trim();
        String serial = RootShell.run("cat " + G + "/strings/0x409/serialnumber 2>/dev/null", log).out.trim();
        if (prod.contains("Quest Voice Box")) {
            // Previous session didn't restore; fall back to props.
            man = RootShell.run("getprop ro.product.manufacturer", log).out.trim();
            prod = RootShell.run("getprop ro.product.model", log).out.trim();
            serial = RootShell.run("getprop ro.serialno", log).out.trim();
        }
        SharedPreferences.Editor ed = p.edit()
            .putString("sysUsbConfig", sys)
            .putString("manufacturer", man)
            .putString("product", prod)
            .putString("serial", serial);
        // Save every descriptor field enable() overwrites, so teardown
        // can put the gadget back exactly as the HAL left it (incl.
        // os_desc qw_sign="MSFT100", which MTP on Windows relies on).
        StringBuilder inherited = new StringBuilder();
        for (String f : DESC_FIELDS) {
            String v = readField(f);
            ed.putString("desc:" + f, v);
            inherited.append(' ').append(f).append('=')
                     .append(v.isEmpty() ? "<absent>" : v);
        }
        ed.apply();
        log.line("[gadget] Saved original USB state: config='" + sys
                + "' identity='" + man + " / " + prod + " / " + serial + "'");
        log.line("[gadget] Inherited descriptor (HAL defaults):" + inherited);
    }

    private void restoreIdentity() {
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String man = p.getString("manufacturer", "");
        String prod = p.getString("product", "");
        String serial = p.getString("serial", "");
        java.util.List<String> cmds = new java.util.ArrayList<>();
        cmds.add("echo '" + man + "' > " + G + "/strings/0x409/manufacturer 2>/dev/null || true");
        cmds.add("echo '" + prod + "' > " + G + "/strings/0x409/product 2>/dev/null || true");
        cmds.add("echo '" + serial + "' > " + G + "/strings/0x409/serialnumber 2>/dev/null || true");
        // Restore descriptor fields saved in saveOriginalState().
        // Missing/empty = wasn't saved (old prefs) or attr absent;
        // skip rather than write garbage. The HAL rewrites most of
        // these on its next bind anyway; os_desc/qw_sign and
        // max_speed are the ones it may not.
        for (String f : DESC_FIELDS) {
            String v = p.getString("desc:" + f, "");
            if (v == null || v.isEmpty()) continue;
            // Values come from configfs readback; whitelist charset
            // before interpolating into a root shell command.
            if (!v.matches("[A-Za-z0-9x._-]+")) continue;
            if (f.equals("os_desc/qw_sign")) {
                cmds.add("printf '%s' '" + v + "' > " + G + "/" + f
                        + " 2>/dev/null || true");
            } else {
                cmds.add("echo '" + v + "' > " + G + "/" + f
                        + " 2>/dev/null || true");
            }
        }
        RootShell.runBatch(cmds.toArray(new String[0]), log);
        logDescriptorReadback("post-restore");
    }

    /**
     * Hand USB back to the framework: restart adbd, force a function
     * teardown/rebuild with a placeholder function, then return to the
     * original set. (Adapted from usbaudiobridge's restore dance.)
     */
    private void restoreUsb() {
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String saved = p.getString("sysUsbConfig", "");
        String originalFn = settableFunction(saved);
        String placeholder = "mtp".equals(originalFn) ? "ptp"
                : (originalFn != null ? originalFn : "mtp");

        RootShell.run("setprop ctl.start adbd", log);
        RootShell.run("svc usb setFunctions " + placeholder, log);
        waitForBound(8000);
        RootShell.run("svc usb setFunctions "
                + (originalFn == null ? "''" : originalFn), log);
        String sync = saved.isEmpty() ? "adb" : saved;
        RootShell.run("setprop sys.usb.config " + sync, log);
        RootShell.run("setprop sys.usb.state ''", log);

        boolean bound = waitForBound(6000);
        log.line("[gadget] USB restore " + (bound
                ? "OK (UDC bound, framework owns it again)."
                : "WARNING: UDC not bound yet — check USB/ADB, toggle debugging if needed."));
        if (bound) {
            p.edit().clear().apply();
        }
    }

    private boolean waitForBound(int timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            String udc = udcContent();
            if (!udc.isEmpty() && !udc.equals("none")) return true;
            sleep(300);
        }
        return false;
    }

    private static String settableFunction(String config) {
        if (config == null || config.isEmpty()) return null;
        String[] settable = {"mtp", "ptp", "rndis", "midi", "ncm"};
        for (String part : config.split(",")) {
            String f = part.trim().toLowerCase();
            for (String s : settable) if (s.equals(f)) return f;
        }
        return null;
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }
}
