package com.muse.questvoice;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.DialogInterface;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.zip.GZIPInputStream;

/**
 * Quest Voice Box v0.5.2 (async-bind guardrail for the one-shot
 * Quest async test: Dec 14 hardware test proved adaptive sync
 * streams mic to Windows after reboot, but the Quest routed audio
 * to USB and opened no streams — leading hypothesis is it wants
 * async + feedback, which is valid only on the first bridge start
 * after a reboot. AsyncBindGuard tracks async binds per boot_id,
 * SYSTEM // CONTROLS shows the count + caveat and a one-tap
 * REBOOT 7A button, and START BRIDGE strong-confirms when the
 * descriptor is already corrupted this boot or the count is
 * unknown. No audio/descriptor behavior changed.
 * v0.5.1 (descriptor variants: selectable c_sync /
 * OS-descriptor / USB-identity combos in SYSTEM // CONTROLS, after
 * finding the kernel f_uac2 bNumEndpoints increment bug — async
 * feedback corrupts the configuration descriptor a little more on
 * every bind; adaptive sync avoids it. See GadgetManager.Variant.
 * v0.5.0 cyberpunk UI redesign: rotating voice dial,
 * big soundboard pads, status strip, collapsible SYSTEM // CONTROLS
 * panel — see CyberUi / VoiceDialView. GadgetManager/BridgeEngine
 * byte-identical to v0.3.2; hardware test still pending.
 * v0.4.0: eight more effects + intensity/pitch
 * sliders; custom soundboard sounds via file picker, decoded and
 * stored as 48 kHz PCM — see CustomSounds. Gadget/bridge plumbing
 * untouched from v0.3.2, whose hardware test is still pending.
 * v0.3.2: descriptor hardening for Windows hosts:
 * explicit bDeviceClass EF/02/01 for the UAC2 IAD, bMaxPacketSize0=64,
 * max_speed forced high-speed to match bcdUSB 0x0200, Microsoft OS
 * descriptor signature neutralized against the configfs
 * use_os_string rebind bug, full descriptor readback in the log.
 * v0.3.1 fixed swapped p_/c_ gadget profile masks —
 * kernel p_* is mic/USB-IN, c_* is game/USB-OUT; v0.3.0's mono-mic
 * profile therefore failed PCM open. Plus real TinyALSA open errors
 * in the exported log).
 *
 * Two modes:
 *  - Bridge mode (rooted donor phone): presents as a USB UAC2 headset to
 *    the Quest. Processed voice + soundboard go up as the Quest mic;
 *    game audio comes down and is mixed with a voice monitor into the
 *    earbuds. See GadgetManager / BridgeEngine.
 *  - Local test mode (v0.1): effects + soundboard on the phone only,
 *    for auditioning voices and the analog cable route.
 */
public class MainActivity extends Activity implements BridgeEngine.Controls {

    private static final int SR_LOCAL = 16000;
    private static final int FRAME_LOCAL = 320;   // 20 ms @16k
    private static final int REQ_PERMS = 7;
    private static final int REQ_PERMS_BRIDGE = 8;
    private static final int REQ_PICK_SOUND = 9;
    private static final int LOG_MAX_CHARS = 24000;       // on-screen window
    private static final int FULL_LOG_MAX_CHARS = 1000000; // export buffer
    private static final String APP_VERSION = "0.5.2";

    // Full log since app start, for export. Screenshots of this app come
    // up blank on the donor phone, so the log leaves as a .txt instead.
    private final StringBuilder fullLog = new StringBuilder();
    // True while the share sheet is up, so onPause doesn't kill the bridge
    // just because Matthew is sending the log.
    private volatile boolean sharingLog = false;
    // Same idea for the sound file picker: don't kill the bridge
    // because Matthew went to pick an mp3.
    private volatile boolean pickingSound = false;
    private CustomSounds customSounds;
    private LinearLayout customContainer;
    private TextView customHint;

    private AudioManager audioManager;

    // Shared controls
    private volatile int effect = 1;              // start on Robot
    private volatile float micGain = 2.0f; // matches slider initial (100/50)
    private volatile float outGain = 0.9f;
    private volatile float monitorGain = 0.5f;
    private volatile boolean micMuted = false;
    private volatile boolean useBluetoothMic = false;
    private volatile boolean usbOutRoute = false; // local mode only

    // Local engine
    private volatile boolean localRunning = false;
    private Thread localThread;

    // Bridge
    private volatile boolean bridgeRunning = false;
    private volatile boolean bridgeBusy = false;
    private volatile GadgetManager.Profile profile =
            GadgetManager.Profile.QUEST_HEADSET;
    private final List<Button> profileButtons = new ArrayList<Button>();
    private volatile GadgetManager.Variant variant =
            GadgetManager.Variant.ADAPTIVE;
    private final List<Button> variantButtons = new ArrayList<Button>();
    private TextView asyncGuardView;
    // Set when the user taps "Proceed anyway" on the boot-guard
    // dialog; consumed by the next startBridge() thread.
    private volatile boolean guardrailOverrideOnce = false;
    // REBOOT 7A tapped while the bridge was running: stop first,
    // reboot from the stop thread's completion.
    private volatile boolean pendingRebootAfterStop = false;
    private GadgetManager gadgetManager;
    private BridgeEngine bridgeEngine;

    // UI
    private TextView statusView;
    private TextView bridgeStatusView;
    private TextView checkView;
    private TextView logView;
    private ScrollView logScroll;
    private Button startButton;
    private Button bridgeButton;
    private Button muteButton;
    private TextView statusDot;
    private VoiceDialView dial;
    private Button controlsToggle;
    private LinearLayout controlsPanel;
    private boolean controlsExpanded = false;
    private volatile boolean bridgeFailedFlag = false;
    private volatile int lastNonCleanEffect = 1; // dial center-tap restore
    private CheckBox btCheck;
    private CheckBox routeCheck;
    private CheckBox muteCheck;

    // Soundboard voices. Sample rate depends on active engine; pads are
    // synthesized at that rate when tapped.
    private static class Voice {
        final float[] samples;
        int pos;
        Voice(float[] s) { samples = s; }
    }
    private final List<Voice> voices = new ArrayList<Voice>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        customSounds = new CustomSounds(this);
        setContentView(buildUi());
        refreshEffectButtons();
        setStatus("Bridge mode needs the rooted donor phone. "
                + "Local mode works anywhere for testing voices.");
        logLine("Quest Voice Box v" + APP_VERSION + " log — "
                + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                        .format(new Date()));
        logLine("Device: " + Build.MANUFACTURER + " " + Build.MODEL
                + " · Android " + Build.VERSION.RELEASE
                + " (API " + Build.VERSION.SDK_INT + ")"
                + " · kernel " + System.getProperty("os.version", "unknown"));
        // Boot-guard header (direct /proc reads, no root prompt):
        // boot_id + uptime + tracked async binds, so every exported
        // log shows whether an async start could have been valid.
        logLine("[boot-guard] " + AsyncBindGuard.snapshot(this, false, null)
                .describe());
        logLine("Quest Voice Box v" + APP_VERSION + " ready. Native lib loaded: "
                + GadgetPcm.isLoaded()
                + (GadgetPcm.isLoaded() ? "" : " (" + GadgetPcm.loadError() + ")"));
    }

    // ------------------------------------------------------------------ UI
    //
    // v0.5.0 cyberpunk redesign: the main screen belongs to the voice
    // dial and big soundboard pads (kid in a Quest headset glancing at
    // the phone — huge targets, neon on near-black). Bridge start/stop,
    // mute, and a status strip stay pinned at the top; everything else
    // (profiles, sliders, local mode, compat check, log, notes) lives in
    // a collapsible SYSTEM // CONTROLS panel below the pads. The panel
    // auto-expands if the bridge fails, so the log is one glance away.

    private int dp(float v) { return CyberUi.dp(this, v); }

    private LinearLayout column() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private LinearLayout row() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams weighted(float w, int heightPx) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                0, heightPx, w);
        p.setMargins(dp(5), dp(5), dp(5), dp(5));
        return p;
    }

    private TextView label(String text, float sp, int color) {
        TextView t = CyberUi.body(this, text, sp, color);
        t.setPadding(0, dp(6), 0, dp(4));
        return t;
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        android.graphics.drawable.GradientDrawable bg =
                new android.graphics.drawable.GradientDrawable(
                        android.graphics.drawable.GradientDrawable
                                .Orientation.TOP_BOTTOM,
                        new int[]{CyberUi.BG, 0xFF0A0618, CyberUi.BG});
        scroll.setBackground(bg);
        LinearLayout root = column();
        root.setPadding(dp(14), dp(16), dp(14), dp(28));
        scroll.addView(root);

        // ---- Header ----
        TextView title = CyberUi.body(this, "QUEST VOICE BOX", 30, CyberUi.CYAN);
        title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        title.setGravity(Gravity.CENTER);
        if (android.os.Build.VERSION.SDK_INT >= 21) title.setLetterSpacing(0.12f);
        title.setShadowLayer(dp(10), 0, 0, CyberUi.alpha(CyberUi.CYAN, 0x99));
        root.addView(title);
        TextView sub = CyberUi.body(this,
                "VOICE CHANGER // SOUNDBOARD // QUEST 3 · v" + APP_VERSION,
                12, CyberUi.MAGENTA);
        sub.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        sub.setGravity(Gravity.CENTER);
        if (android.os.Build.VERSION.SDK_INT >= 21) sub.setLetterSpacing(0.08f);
        sub.setPadding(0, dp(2), 0, dp(12));
        root.addView(sub);

        // ---- Status strip (always visible) ----
        LinearLayout strip = row();
        strip.setBackground(CyberUi.panel(this, CyberUi.CYAN, CyberUi.PANEL));
        strip.setPadding(dp(12), dp(8), dp(12), dp(8));
        statusDot = CyberUi.body(this, "●", 22, CyberUi.FAINT);
        statusDot.setPadding(0, 0, dp(10), 0);
        strip.addView(statusDot);
        LinearLayout stripText = column();
        bridgeStatusView = CyberUi.body(this,
                "Bridge: off. Root required; phone becomes a USB headset "
                        + "for the Quest.", 15, CyberUi.TEXT);
        bridgeStatusView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        stripText.addView(bridgeStatusView);
        statusView = CyberUi.body(this, "", 13, CyberUi.DIM);
        stripText.addView(statusView);
        strip.addView(stripText, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(strip);

        // ---- Bridge + mute row ----
        LinearLayout actionRow = row();
        bridgeButton = CyberUi.actionButton(this, "▶ START BRIDGE", CyberUi.GREEN);
        bridgeButton.setLayoutParams(weighted(2f, dp(66)));
        bridgeButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (bridgeRunning) stopBridge();
                else startBridgeWithPerms();
            }
        });
        actionRow.addView(bridgeButton);
        muteButton = CyberUi.actionButton(this, "🎙 MIC ON", CyberUi.CYAN);
        muteButton.setLayoutParams(weighted(1f, dp(66)));
        muteButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setMicMuted(!micMuted); }
        });
        actionRow.addView(muteButton);
        root.addView(actionRow);

        // ---- Voice dial ----
        root.addView(CyberUi.heading(this, "◢ VOICE DIAL", CyberUi.CYAN));
        LinearLayout dialRow = row();
        Button prev = CyberUi.actionButton(this, "◀", CyberUi.MAGENTA);
        prev.setTextSize(24);
        prev.setLayoutParams(weighted(0.55f, dp(76)));
        prev.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { dial.stepBy(-1); }
        });
        dialRow.addView(prev);
        dial = new VoiceDialView(this, VoiceDsp.EFFECTS,
                new VoiceDialView.Listener() {
                    @Override public void onVoiceSelected(int index) {
                        effect = index;
                        if (index != 0) lastNonCleanEffect = index;
                    }
                    @Override public void onCenterTap() {
                        if (effect != 0) {
                            lastNonCleanEffect = effect;
                            effect = 0;
                        } else {
                            effect = lastNonCleanEffect;
                        }
                        dial.setSelected(effect, true);
                    }
                });
        dial.setSelected(effect, false);
        LinearLayout.LayoutParams dialParams = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 3.4f);
        dial.setLayoutParams(dialParams);
        dialRow.addView(dial);
        Button next = CyberUi.actionButton(this, "▶", CyberUi.MAGENTA);
        next.setTextSize(24);
        next.setLayoutParams(weighted(0.55f, dp(76)));
        next.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { dial.stepBy(1); }
        });
        dialRow.addView(next);
        root.addView(dialRow);
        TextView dialHint = label(
                "Drag the dial to spin · tap center = Clean · tap a name to jump",
                12, CyberUi.FAINT);
        dialHint.setGravity(Gravity.CENTER);
        dialHint.setTypeface(Typeface.MONOSPACE);
        root.addView(dialHint);

        // ---- Soundboard ----
        root.addView(CyberUi.heading(this, "◢ SOUNDBOARD", CyberUi.MAGENTA));
        String[] pads = {"📯\nAir horn", "🎺\nSad trombone", "🌀\nBoing",
                "🔫\nLaser", "🥁\nRimshot", "🚨\nSiren"};
        LinearLayout padRow = null;
        for (int i = 0; i < pads.length; i++) {
            if (i % 2 == 0) {
                padRow = row();
                root.addView(padRow);
            }
            final int idx = i;
            final int accent = CyberUi.PAD_ACCENTS[i % CyberUi.PAD_ACCENTS.length];
            final Button b = CyberUi.pad(this, pads[i], accent);
            b.setLayoutParams(weighted(1f, dp(96)));
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    playPad(idx);
                    flashPad(b, accent, 450);
                }
            });
            padRow.addView(b);
        }

        customHint = label("", 13, CyberUi.DIM);
        customHint.setTypeface(Typeface.MONOSPACE);
        root.addView(customHint);
        customContainer = column();
        root.addView(customContainer);
        final Button addSoundButton = CyberUi.pad(this,
                "➕  ADD SOUND\nmp3 / wav / ogg / m4a · max 30 s", CyberUi.MAGENTA);
        addSoundButton.setTextSize(17);
        LinearLayout.LayoutParams addParams = matchWrap();
        addParams.height = dp(76);
        addParams.setMargins(dp(5), dp(5), dp(5), dp(5));
        addSoundButton.setLayoutParams(addParams);
        addSoundButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { pickSound(); }
        });
        root.addView(addSoundButton);
        refreshCustomButtons();

        // ---- Collapsible system controls ----
        controlsToggle = CyberUi.actionButton(this,
                "⚙ SYSTEM // CONTROLS  ▾", CyberUi.CYAN);
        LinearLayout.LayoutParams toggleParams = matchWrap();
        toggleParams.setMargins(dp(5), dp(16), dp(5), dp(5));
        controlsToggle.setLayoutParams(toggleParams);
        controlsToggle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                setControlsExpanded(!controlsExpanded);
            }
        });
        root.addView(controlsToggle);

        controlsPanel = column();
        controlsPanel.setBackground(
                CyberUi.panel(this, CyberUi.alpha(CyberUi.CYAN, 0x66),
                        CyberUi.PANEL));
        controlsPanel.setPadding(dp(14), dp(4), dp(14), dp(16));
        LinearLayout.LayoutParams panelParams = matchWrap();
        panelParams.setMargins(dp(5), dp(2), dp(5), dp(5));
        controlsPanel.setLayoutParams(panelParams);
        controlsPanel.setVisibility(View.GONE);
        root.addView(controlsPanel);
        buildControlsPanel(controlsPanel);

        TextView footer = label("QUEST VOICE BOX v" + APP_VERSION
                + " · screen stays on · leaving the app stops the engines",
                11, CyberUi.FAINT);
        footer.setGravity(Gravity.CENTER);
        footer.setTypeface(Typeface.MONOSPACE);
        footer.setPadding(0, dp(14), 0, 0);
        root.addView(footer);

        return scroll;
    }

    /** Everything that isn't dial/pads/bridge: profiles, sliders, local
     *  mode, compat check, log, notes. */
    private void buildControlsPanel(LinearLayout root) {
        root.addView(CyberUi.heading(this, "◢ GADGET PROFILE", CyberUi.CYAN));
        root.addView(label("Applies next bridge start. Quest headset = "
                + "stereo game audio + mono mic like a real USB headset. "
                + "If the Quest still won't stream, try the others one at "
                + "a time and export the log each run.", 14, CyberUi.DIM));
        profile = loadProfile();
        for (final GadgetManager.Profile prof : GadgetManager.Profile.values()) {
            Button b = CyberUi.optionButton(this, prof.label);
            LinearLayout.LayoutParams p = matchWrap();
            p.setMargins(0, dp(4), 0, dp(4));
            b.setLayoutParams(p);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    profile = prof;
                    saveProfile(prof);
                    refreshProfileButtons();
                    logLine("[bridge] Profile selected: " + prof.label
                            + (bridgeRunning
                               ? " (stop + start bridge to apply)" : ""));
                }
            });
            profileButtons.add(b);
            root.addView(b);
        }
        refreshProfileButtons();

        root.addView(CyberUi.heading(this, "◢ DESCRIPTOR VARIANT",
                CyberUi.MAGENTA));
        root.addView(label("Applies next bridge start. IMPORTANT: reboot "
                + "the phone before testing — the kernel's f_uac2 "
                + "bNumEndpoints bug corrupts the descriptor a little "
                + "more on every async bind, and only a reboot resets "
                + "it. Adaptive never triggers the bug (proved streaming "
                + "mic to Windows Dec 14, but the Quest opened no "
                + "streams on it). Async feedback is the next Quest "
                + "test and is valid ONLY on the first bridge start "
                + "after a reboot: reboot → select Async → START "
                + "BRIDGE once → plug into Quest. Don't stop/start.", 14, CyberUi.DIM));
        variant = loadVariant();
        for (final GadgetManager.Variant var
                : GadgetManager.Variant.values()) {
            Button b = CyberUi.optionButton(this, var.label);
            LinearLayout.LayoutParams p = matchWrap();
            p.setMargins(0, dp(4), 0, dp(4));
            b.setLayoutParams(p);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    variant = var;
                    saveVariant(var);
                    refreshVariantButtons();
                    refreshAsyncGuardUi();
                    logLine("[bridge] Descriptor variant selected: "
                            + var.describe()
                            + (bridgeRunning
                               ? " (stop + start bridge to apply)" : ""));
                }
            });
            variantButtons.add(b);
            root.addView(b);
        }
        refreshVariantButtons();

        // Async-bind guard status + one-tap reboot (v0.5.2): the
        // reboot is step 1 of the async test, so it lives right
        // under the variant picker.
        asyncGuardView = label("", 13, CyberUi.DIM);
        asyncGuardView.setTypeface(Typeface.MONOSPACE);
        asyncGuardView.setPadding(0, dp(8), 0, dp(4));
        root.addView(asyncGuardView);
        refreshAsyncGuardUi();
        Button rebootButton = CyberUi.actionButton(this,
                "⟳ REBOOT 7A (RESET ASYNC COUNT)", CyberUi.RED);
        rebootButton.setTextSize(15);
        LinearLayout.LayoutParams rebootParams = matchWrap();
        rebootParams.setMargins(0, dp(4), 0, dp(4));
        rebootButton.setLayoutParams(rebootParams);
        rebootButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { confirmReboot(); }
        });
        root.addView(rebootButton);

        root.addView(CyberUi.heading(this, "◢ MIXER", CyberUi.MAGENTA));
        root.addView(label("Voice monitor in earbuds (bridge)", 14, CyberUi.DIM));
        root.addView(slider(100, CyberUi.CYAN,
                new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean u) {
                monitorGain = p / 200f; // 0..1, default 0.5
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        }));

        final TextView intensityLabel = label("Effect intensity: 100%",
                14, CyberUi.DIM);
        root.addView(intensityLabel);
        SeekBar intensitySlider = slider(100, CyberUi.MAGENTA,
                new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean u) {
                VoiceDsp.setIntensity(p / 100f);
                intensityLabel.setText("Effect intensity: " + p + "%");
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
        intensitySlider.setMax(100);
        intensitySlider.setProgress(100);
        root.addView(intensitySlider);

        final TextView pitchLabel = label("Pitch offset: 0 semitones "
                + "(Deep/Chipmunk/Demon/Helium/Dark Lord/Ghost)",
                14, CyberUi.DIM);
        root.addView(pitchLabel);
        SeekBar pitchSlider = slider(12, CyberUi.YELLOW,
                new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean u) {
                int semis = p - 12;
                VoiceDsp.setPitchSemis(semis);
                pitchLabel.setText("Pitch offset: "
                        + (semis > 0 ? "+" : "") + semis + " semitones "
                        + "(Deep/Chipmunk/Demon/Helium/Dark Lord/Ghost)");
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
        pitchSlider.setMax(24);
        pitchSlider.setProgress(12);
        root.addView(pitchSlider);

        root.addView(label("Mic gain", 14, CyberUi.DIM));
        root.addView(slider(100, CyberUi.GREEN,
                new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean u) {
                micGain = p / 50f;
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        }));
        root.addView(label("Output volume", 14, CyberUi.DIM));
        root.addView(slider(90, CyberUi.CYAN,
                new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean u) {
                outGain = p / 100f;
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        }));

        btCheck = check("Bluetooth headset mic (earbuds paired to this phone). "
                + "Off = built-in mic (better game audio, lower delay)");
        btCheck.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                useBluetoothMic = btCheck.isChecked();
                if (localRunning) { stopLocal(); startLocal(); }
                if (bridgeRunning) {
                    logLine("Mic source change applies next bridge start.");
                }
            }
        });
        root.addView(btCheck);

        routeCheck = check("Local mode: send output to USB / media out "
                + "(analog cable to Quest) instead of headset");
        routeCheck.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                usbOutRoute = routeCheck.isChecked();
                if (localRunning) { stopLocal(); startLocal(); }
            }
        });
        root.addView(routeCheck);

        muteCheck = check("Mute mic (soundboard only)");
        muteCheck.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                setMicMuted(muteCheck.isChecked());
            }
        });
        root.addView(muteCheck);

        root.addView(CyberUi.heading(this, "◢ LOCAL TEST MODE", CyberUi.YELLOW));
        startButton = CyberUi.actionButton(this,
                "▶ START LOCAL VOICE CHANGER", CyberUi.YELLOW);
        LinearLayout.LayoutParams startParams = matchWrap();
        startParams.setMargins(0, dp(4), 0, dp(4));
        startButton.setLayoutParams(startParams);
        startButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (localRunning) stopLocal();
                else startLocalWithPerms();
            }
        });
        root.addView(startButton);

        root.addView(CyberUi.heading(this, "◢ CHECK THIS PHONE", CyberUi.CYAN));
        Button checkButton = CyberUi.actionButton(this,
                "CHECK KERNEL / USB GADGET SUPPORT", CyberUi.CYAN);
        checkButton.setTextSize(15);
        LinearLayout.LayoutParams checkParams = matchWrap();
        checkParams.setMargins(0, dp(4), 0, dp(4));
        checkButton.setLayoutParams(checkParams);
        checkButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { runCompatCheck(); }
        });
        root.addView(checkButton);
        checkView = label("Unrooted, Android hides the kernel config from apps, "
                + "so this may say \"unknown\" — the bridge preflight (as root) "
                + "is the definitive check.", 13, CyberUi.DIM);
        checkView.setTextIsSelectable(true);
        checkView.setTypeface(Typeface.MONOSPACE);
        root.addView(checkView);

        root.addView(CyberUi.heading(this, "◢ BRIDGE LOG", CyberUi.GREEN));
        root.addView(label("Export it if it fails — screenshots come up blank.",
                13, CyberUi.DIM));
        logScroll = new ScrollView(this);
        logScroll.setBackground(CyberUi.panel(this,
                CyberUi.alpha(CyberUi.GREEN, 0x55), 0xFF04070A));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(260));
        lp.setMargins(0, dp(4), 0, dp(6));
        logScroll.setLayoutParams(lp);
        logView = new TextView(this);
        logView.setTextColor(0xFF9FD8B4);
        logView.setTextSize(11);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setPadding(dp(10), dp(10), dp(10), dp(10));
        logView.setTextIsSelectable(true);
        logScroll.addView(logView);
        root.addView(logScroll);

        Button logButton = CyberUi.actionButton(this,
                "💾 SAVE / SHARE LOG (.TXT)", CyberUi.GREEN);
        LinearLayout.LayoutParams logParams = matchWrap();
        logParams.setMargins(0, dp(4), 0, dp(4));
        logButton.setLayoutParams(logParams);
        logButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { exportLog(); }
        });
        root.addView(logButton);

        root.addView(CyberUi.heading(this, "◢ NOTES", CyberUi.MAGENTA));
        root.addView(label(
                "• Bridge: start it BEFORE plugging into the Quest, or replug after. "
                + "Newer Horizon OS has no external-mic toggle — it auto-routes. "
                + "Then actually make the Quest use audio: play a game/video with "
                + "sound and join voice chat or a mic test — streams open on demand.\n"
                + "• Watch the log: [udc] state=configured means the Quest enumerated "
                + "the phone; 'Game audio flowing' / 'consuming mic audio' mean it "
                + "opened the streams.\n"
                + "• The Quest mutes its speakers with USB audio plugged in — game audio "
                + "comes back through this phone to the earbuds.\n"
                + "• Bluetooth earbud mic = phone-call quality game audio + ~200 ms delay. "
                + "Built-in mic + earbuds for listening is better.\n"
                + "• Battery strap and bridge share the Quest's one USB-C port — "
                + "a PD+data splitter is needed for both at once.\n"
                + "• Custom sounds: Add sound picks an audio file, decodes it, "
                + "normalizes volume, trims to 30 s, and stores it in the app. "
                + "Long-press a custom pad to rename or delete it.\n"
                + "• Keeps screen on; stops when you leave the app. Stopping the bridge "
                + "restores normal USB/ADB.",
                13, CyberUi.DIM));
    }

    private void setControlsExpanded(final boolean expanded) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                controlsExpanded = expanded;
                if (controlsPanel != null) {
                    controlsPanel.setVisibility(
                            expanded ? View.VISIBLE : View.GONE);
                }
                if (controlsToggle != null) {
                    controlsToggle.setText(expanded
                            ? "⚙ SYSTEM // CONTROLS  ▴"
                            : "⚙ SYSTEM // CONTROLS  ▾");
                }
                if (expanded) refreshAsyncGuardUi();
            }
        });
    }

    private void setMicMuted(boolean muted) {
        micMuted = muted;
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (muteButton != null) {
                    int accent = micMuted ? CyberUi.RED : CyberUi.CYAN;
                    muteButton.setText(micMuted ? "🔇 MUTED" : "🎙 MIC ON");
                    muteButton.setTextColor(accent);
                    muteButton.setBackground(
                            CyberUi.padBackground(MainActivity.this, accent));
                }
                if (muteCheck != null && muteCheck.isChecked() != micMuted) {
                    muteCheck.setChecked(micMuted);
                }
            }
        });
    }

    /** Flood a pad with its accent color while its sound plays. */
    private void flashPad(final Button b, final int accent, long ms) {
        final int restoreColor = b.getCurrentTextColor();
        android.graphics.drawable.GradientDrawable flood =
                new android.graphics.drawable.GradientDrawable();
        flood.setColor(accent);
        flood.setCornerRadius(dp(10));
        flood.setStroke(Math.max(3, dp(2.5f)), Color.WHITE);
        b.setBackground(flood);
        b.setTextColor(CyberUi.BG);
        b.animate().scaleX(0.96f).scaleY(0.96f).setDuration(70)
                .withEndAction(new Runnable() {
                    @Override public void run() {
                        b.animate().scaleX(1f).scaleY(1f)
                                .setDuration(140).start();
                    }
                }).start();
        b.postDelayed(new Runnable() {
            @Override public void run() {
                b.setBackground(CyberUi.padBackground(MainActivity.this, accent));
                b.setTextColor(restoreColor);
            }
        }, Math.max(250, ms));
    }

    private SeekBar slider(int initial, int accent,
            SeekBar.OnSeekBarChangeListener listener) {
        SeekBar s = new SeekBar(this);
        s.setMax(200);
        s.setProgress(initial);
        CyberUi.tintSlider(s, accent);
        s.setPadding(dp(8), dp(10), dp(8), dp(10));
        s.setOnSeekBarChangeListener(listener);
        return s;
    }

    private CheckBox check(String text) {
        CheckBox c = new CheckBox(this);
        c.setText(text);
        CyberUi.tintCheckBox(c, CyberUi.CYAN);
        c.setPadding(0, dp(10), 0, dp(10));
        return c;
    }

    private GadgetManager.Profile loadProfile() {
        String name = getSharedPreferences("qvb_ui", MODE_PRIVATE)
                .getString("profile", GadgetManager.Profile.QUEST_HEADSET.name());
        try {
            return GadgetManager.Profile.valueOf(name);
        } catch (Exception e) {
            return GadgetManager.Profile.QUEST_HEADSET;
        }
    }

    private void saveProfile(GadgetManager.Profile prof) {
        getSharedPreferences("qvb_ui", MODE_PRIVATE).edit()
                .putString("profile", prof.name()).apply();
    }

    private void refreshProfileButtons() {
        GadgetManager.Profile[] all = GadgetManager.Profile.values();
        for (int i = 0; i < profileButtons.size() && i < all.length; i++) {
            CyberUi.styleOption(this, profileButtons.get(i),
                    all[i] == profile, CyberUi.GREEN);
        }
    }

    private GadgetManager.Variant loadVariant() {
        String name = getSharedPreferences("qvb_ui", MODE_PRIVATE)
                .getString("variant", GadgetManager.Variant.ADAPTIVE.name());
        try {
            return GadgetManager.Variant.valueOf(name);
        } catch (Exception e) {
            return GadgetManager.Variant.ADAPTIVE;
        }
    }

    private void saveVariant(GadgetManager.Variant var) {
        getSharedPreferences("qvb_ui", MODE_PRIVATE).edit()
                .putString("variant", var.name()).apply();
    }

    private void refreshVariantButtons() {
        GadgetManager.Variant[] all = GadgetManager.Variant.values();
        for (int i = 0; i < variantButtons.size() && i < all.length; i++) {
            CyberUi.styleOption(this, variantButtons.get(i),
                    all[i] == variant, CyberUi.MAGENTA);
        }
    }

    /**
     * Async-bind guard status under the variant picker (v0.5.2).
     * Direct /proc reads only — never triggers a Magisk prompt just
     * for opening the panel; the authoritative root read happens at
     * bridge start. UI thread only.
     */
    private void refreshAsyncGuardUi() {
        if (asyncGuardView == null) return;
        AsyncBindGuard.Snapshot snap =
                AsyncBindGuard.snapshot(this, false, null);
        String status;
        int color;
        if (snap.asyncBindCount >= 1) {
            color = CyberUi.RED;
            status = "⛔ Descriptor already corrupted this boot "
                    + "(kernel bNumEndpoints incremented). REBOOT "
                    + "REQUIRED before any variant can present a valid "
                    + "descriptor — tap REBOOT 7A below, then start "
                    + "Async ONCE.";
        } else if (snap.unknownRisk()) {
            color = CyberUi.YELLOW;
            status = "⚠ Count UNKNOWN for this boot: tracking first "
                    + "saw this boot at uptime "
                    + AsyncBindGuard.formatUptime(snap.firstSeenUptimeSec)
                    + ", so an async bind by an earlier version this "
                    + "boot would not be counted. Reboot before the "
                    + "async test to be sure it's the first bind.";
        } else {
            color = CyberUi.GREEN;
            status = "✓ No tracked async bind this boot. Async is "
                    + "valid only on the FIRST bridge start after "
                    + "reboot — start it once, don't stop/start.";
        }
        asyncGuardView.setTextColor(color);
        asyncGuardView.setText("ASYNC BIND GUARD — boot "
                + snap.shortBootId() + " · uptime "
                + AsyncBindGuard.formatUptime(snap.uptimeSec) + "\n"
                + "Tracked async binds this boot: "
                + snap.asyncBindCount
                + " (counter only tracks binds made by v0.5.2+; it "
                + "cannot see async binds from earlier versions this "
                + "boot)\n" + status);
    }

    /**
     * Strong-confirm dialog when START BRIDGE would present a
     * known-corrupted (count >= 1, any variant) or possibly-corrupt
     * (async + unknown count) descriptor. Not a hard block: Matthew
     * may deliberately test a corrupted descriptor. Called on the
     * UI thread from the start thread after the root boot read.
     */
    private void showGuardrailDialog(final AsyncBindGuard.Snapshot snap,
                                     final boolean knownCorrupt) {
        String title = knownCorrupt
                ? "⛔ Descriptor already corrupted this boot"
                : "⚠ Async bind count unknown this boot";
        String msg = knownCorrupt
                ? "Tracked async binds this boot: "
                        + snap.asyncBindCount + " (boot "
                        + snap.shortBootId() + ", uptime "
                        + AsyncBindGuard.formatUptime(snap.uptimeSec)
                        + ").\n\nThe kernel's f_uac2 bNumEndpoints count "
                        + "has already incremented, so this start — "
                        + "variant " + variant.label + " included — "
                        + "will present an INVALID configuration "
                        + "descriptor. The Quest may enumerate but "
                        + "refuse to stream; Windows will reject it.\n\n"
                        + "Reboot the 7a first (REBOOT 7A in SYSTEM // "
                        + "CONTROLS), then start Async exactly once."
                : "No async binds tracked this boot, but tracking "
                        + "first saw this boot at uptime "
                        + AsyncBindGuard.formatUptime(
                                snap.firstSeenUptimeSec)
                        + " (boot " + snap.shortBootId()
                        + "). The counter only tracks binds made by "
                        + "v0.5.2+ — an async bind by an earlier "
                        + "version earlier this boot would NOT be "
                        + "counted, and would already have corrupted "
                        + "the descriptor.\n\nIf you rebooted after "
                        + "installing v0.5.2 and this is the first "
                        + "bridge start since, proceed. Otherwise "
                        + "reboot first, then start Async exactly once.";
        logLine("[boot-guard] Guardrail dialog shown: "
                + (knownCorrupt ? "known-corrupt" : "unknown-count")
                + " variant=" + variant.name() + " " + snap.describe());
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(msg)
                .setPositiveButton("Proceed anyway",
                        new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        logLine("[boot-guard] User chose PROCEED ANYWAY "
                                + "despite guardrail warning.");
                        guardrailOverrideOnce = true;
                        startBridge();
                    }
                })
                .setNegativeButton("Cancel — reboot first",
                        new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        logLine("[boot-guard] Start cancelled at "
                                + "guardrail; reboot first.");
                        setBridgeStatus("Bridge: start cancelled — "
                                + "reboot the 7a, then start Async once.");
                        setControlsExpanded(true);
                        refreshAsyncGuardUi();
                    }
                })
                .setCancelable(false)
                .show();
    }

    /** One-tap reboot (step 1 of the async test), with confirm. */
    private void confirmReboot() {
        if (bridgeBusy) {
            setStatus("Bridge is starting/stopping — wait for it to "
                    + "settle before rebooting.");
            logLine("[boot-guard] Reboot tapped while bridge busy; "
                    + "ignored.");
            return;
        }
        String msg = "Reboot the Pixel 7a now?\n\nThis clears the "
                + "kernel's corrupted f_uac2 bNumEndpoints count — "
                + "the mandatory first step before the Async test. "
                + "After it boots: unlock, open Quest Voice Box, "
                + "select Async feedback, START BRIDGE once, then "
                + "plug into the Quest."
                + (bridgeRunning
                        ? "\n\nThe bridge is RUNNING — it will be "
                          + "stopped (USB restored) before rebooting."
                        : "");
        new AlertDialog.Builder(this)
                .setTitle("⟳ Reboot 7a?")
                .setMessage(msg)
                .setPositiveButton("Reboot",
                        new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        requestReboot();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void requestReboot() {
        if (bridgeRunning) {
            // Never reboot out from under a running bridge: stop it
            // (restores USB), reboot from the stop completion.
            pendingRebootAfterStop = true;
            logLine("[boot-guard] Reboot requested with bridge "
                    + "running — stopping bridge first.");
            setBridgeStatus("Bridge: stopping before reboot…");
            stopBridge();
        } else {
            if (localRunning) stopLocal();
            doReboot();
        }
    }

    private void doReboot() {
        logLine("[boot-guard] Rebooting 7a via root "
                + "(svc power reboot)…");
        setStatus("Rebooting… after boot, select Async and START "
                + "BRIDGE once.");
        new Thread(new Runnable() {
            @Override public void run() {
                RootShell.Log log = new RootShell.Log() {
                    @Override public void line(String s) { logLine(s); }
                };
                RootShell.Result r =
                        RootShell.run("svc power reboot", log);
                // If svc returned, either the reboot is already in
                // flight (this process is about to die) or it
                // failed. Give it a few seconds, then fall back to
                // the reboot command.
                try { Thread.sleep(5000); }
                catch (InterruptedException ignored) { }
                logLine("[boot-guard] Still alive after svc power "
                        + "reboot (exit=" + r.exit + ") — trying "
                        + "`reboot` command.");
                RootShell.run("reboot", log);
            }
        }, "qvb-reboot").start();
    }

    /** Sync the dial to the current effect (name kept from button-grid era). */
    private void refreshEffectButtons() {
        if (dial != null) dial.setSelected(effect, false);
    }

    private void setStatus(final String msg) {
        runOnUiThread(new Runnable() {
            @Override public void run() { statusView.setText(msg); }
        });
    }

    private void setBridgeStatus(final String msg) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                bridgeStatusView.setText(msg);
                if (statusDot != null) {
                    statusDot.setTextColor(bridgeFailedFlag ? CyberUi.RED
                            : bridgeRunning ? CyberUi.GREEN
                            : bridgeBusy ? CyberUi.YELLOW
                            : CyberUi.FAINT);
                }
            }
        });
    }

    /** Append to the on-screen log and the full export buffer (any thread). */
    public void logLine(final String msg) {
        synchronized (fullLog) {
            fullLog.append(msg).append('\n');
            if (fullLog.length() > FULL_LOG_MAX_CHARS) {
                fullLog.delete(0, fullLog.length() - FULL_LOG_MAX_CHARS);
            }
        }
        runOnUiThread(new Runnable() {
            @Override public void run() {
                CharSequence cur = logView.getText();
                String next = cur + msg + "\n";
                if (next.length() > LOG_MAX_CHARS) {
                    next = next.substring(next.length() - LOG_MAX_CHARS);
                }
                logView.setText(next);
                logScroll.post(new Runnable() {
                    @Override public void run() {
                        logScroll.fullScroll(View.FOCUS_DOWN);
                    }
                });
            }
        });
    }

    /**
     * Write the full log to Downloads/quest-voice-box-log-<timestamp>.txt
     * via MediaStore (no storage permission needed on Android 10+; older
     * versions fall back to the app-specific external dir), then open the
     * share sheet with the file so it can go straight to chat. If the
     * file write fails, share the log as plain text instead.
     */
    private void exportLog() {
        final String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
                .format(new Date());
        final String fileName = "quest-voice-box-log-" + stamp + ".txt";
        logLine("[log] Exporting log to Downloads/" + fileName + " …");
        final String text;
        synchronized (fullLog) {
            text = fullLog.toString();
        }
        new Thread(new Runnable() {
            @Override public void run() {
                Uri uri = null;
                String where = null;
                try {
                    uri = writeLogToDownloads(fileName, text);
                    where = "Downloads/" + fileName;
                } catch (Exception e) {
                    logLine("[log] Downloads write failed: " + e
                            + " — sharing as text instead.");
                }
                final Uri shareUri = uri;
                final String savedTo = where;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (savedTo != null) {
                            setStatus("Log saved to " + savedTo);
                            logLine("[log] Saved to " + savedTo
                                    + " (" + text.length() + " chars).");
                        }
                        shareLog(fileName, text, shareUri);
                    }
                });
            }
        }, "qvb-log-export").start();
    }

    private Uri writeLogToDownloads(String fileName, String text) throws Exception {
        byte[] bytes = text.getBytes("UTF-8");
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver resolver = getContentResolver();
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
            values.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
            values.put(MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS);
            values.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri uri = resolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) throw new Exception("MediaStore insert returned null");
            OutputStream out = resolver.openOutputStream(uri);
            if (out == null) throw new Exception("could not open output stream");
            try {
                out.write(bytes);
            } finally {
                out.close();
            }
            values.clear();
            values.put(MediaStore.Downloads.IS_PENDING, 0);
            resolver.update(uri, values, null, null);
            return uri;
        }
        // Pre-Android-10 fallback: app-specific external dir (no permission
        // needed there either); share via the text fallback since there's
        // no FileProvider in this build.
        File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (dir == null) throw new Exception("no external files dir");
        File f = new File(dir, fileName);
        FileOutputStream fos = new FileOutputStream(f);
        try {
            fos.write(bytes);
        } finally {
            fos.close();
        }
        logLine("[log] Saved to " + f.getAbsolutePath());
        return null;
    }

    private void shareLog(String fileName, String text, Uri uri) {
        try {
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(Intent.EXTRA_SUBJECT, fileName);
            if (uri != null) {
                send.putExtra(Intent.EXTRA_STREAM, uri);
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } else {
                send.putExtra(Intent.EXTRA_TEXT, text);
            }
            // Don't let onPause stop the bridge just for the share sheet.
            sharingLog = true;
            startActivity(Intent.createChooser(send, "Send Quest Voice Box log"));
        } catch (Exception e) {
            sharingLog = false;
            setStatus("Log saved, but share sheet failed: " + e.getMessage());
            logLine("[log] Share sheet failed: " + e);
        }
    }

    // ------------------------------------------------- BridgeEngine.Controls

    @Override public int effect() { return effect; }
    @Override public float micGain() { return micGain; }
    @Override public float outGain() { return outGain; }
    @Override public boolean micMuted() { return micMuted; }
    @Override public float monitorGain() { return monitorGain; }
    @Override public boolean useBluetoothMic() { return useBluetoothMic; }
    @Override public float mixSoundboardSample() { return mixVoices(); }
    @Override public void status(String s) { setBridgeStatus("Bridge: " + s); }
    @Override public void log(String s) { logLine(s); }

    // ------------------------------------------------------------- bridge

    private void startBridgeWithPerms() {
        if (!ensurePerms(REQ_PERMS_BRIDGE)) return;
        startBridge();
    }

    private synchronized void startBridge() {
        if (bridgeRunning || bridgeBusy) return;
        if (localRunning) stopLocal();
        bridgeBusy = true;
        bridgeFailedFlag = false;
        bridgeButton.setText("⏳ STARTING…");
        setBridgeStatus("Bridge: preflight (grant the Magisk root prompt)…");
        new Thread(new Runnable() {
            @Override public void run() {
                RootShell.Log log = new RootShell.Log() {
                    @Override public void line(String s) { logLine(s); }
                };
                gadgetManager = new GadgetManager(MainActivity.this, log);
                GadgetManager.Preflight pf = gadgetManager.preflight();
                if (!pf.root) {
                    bridgeFailed("no root. Root the donor phone with Magisk, "
                            + "then Start bridge and grant the prompt.");
                    return;
                }
                if ("n".equals(pf.uac2)) {
                    bridgeFailed("kernel lacks CONFIG_USB_CONFIGFS_F_UAC2"
                            + ("y".equals(pf.uac1)
                               ? " (UAC1 present — not supported in this build yet)."
                               : ". This phone can't be the dongle without a custom kernel."));
                    return;
                }
                if (!pf.configfs) {
                    bridgeFailed("/config/usb_gadget/g1 not found — unexpected "
                            + "USB layout on this device.");
                    return;
                }
                // Boot guard (v0.5.2): authoritative root read of
                // boot_id + tracked async binds BEFORE anything
                // binds. Known-corrupt (count >= 1) warns for ANY
                // variant — the incremented static count poisons
                // adaptive too. Unknown count warns for async, the
                // one-shot test. Strong confirm, not a hard block.
                final AsyncBindGuard.Snapshot guard =
                        AsyncBindGuard.snapshot(MainActivity.this, true, log);
                logLine("[boot-guard] Start check: variant="
                        + variant.name() + " c_sync=" + variant.cSync
                        + " " + guard.describe());
                final boolean knownCorrupt = guard.asyncBindCount >= 1;
                final boolean unknownAsync = !knownCorrupt
                        && "async".equals(variant.cSync)
                        && guard.unknownRisk();
                if ((knownCorrupt || unknownAsync)
                        && !guardrailOverrideOnce) {
                    bridgeBusy = false;
                    setBridgeStatus("Bridge: guardrail — "
                            + (knownCorrupt
                                    ? "descriptor already corrupted this "
                                      + "boot; reboot required."
                                    : "async bind count unknown this "
                                      + "boot; reboot to be sure."));
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            bridgeButton.setText("▶ START BRIDGE");
                            refreshAsyncGuardUi();
                            showGuardrailDialog(guard, knownCorrupt);
                        }
                    });
                    return;
                }
                if (guardrailOverrideOnce) {
                    guardrailOverrideOnce = false;
                    logLine("[boot-guard] Proceeding despite guardrail "
                            + "warning (user confirmed).");
                }
                setBridgeStatus("Bridge: configuring USB gadget…");
                int card = gadgetManager.enable(profile, variant);
                if (card < 0) {
                    bridgeFailed("gadget setup failed — see log.");
                    return;
                }
                bridgeEngine = new BridgeEngine(MainActivity.this, MainActivity.this);
                if (!bridgeEngine.start(card, profile)) {
                    gadgetManager.disable();
                    bridgeFailed("audio bridge failed to start — see log.");
                    return;
                }
                bridgeRunning = true;
                bridgeBusy = false;
                startUdcWatcher(gadgetManager.boundUdc());
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        bridgeButton.setText("⏹ STOP BRIDGE");
                        refreshAsyncGuardUi();
                    }
                });
                setBridgeStatus("Bridge: gadget up — plug into the Quest "
                        + "(replug if already connected). Waiting for game audio…");
                logLine("[bridge] UP. Next: cable phone -> Quest USB-C, "
                        + "check Quest mic = external/USB, talk in a game.");
            }
        }, "qvb-bridge-start").start();
    }

    /**
     * Poll /sys/class/udc/<udc>/state while the bridge runs and log
     * changes. "configured" = host enumerated us; "not attached" =
     * no host; "suspended" = host parked the bus. This is the
     * phone-side proof of what the Quest did on plug-in.
     */
    private void startUdcWatcher(final String udc) {
        if (udc == null || udc.isEmpty()) {
            logLine("[udc] No UDC name known — state logging unavailable.");
            return;
        }
        new Thread(new Runnable() {
            @Override public void run() {
                String last = null;
                while (bridgeRunning) {
                    String state = readSysfs("/sys/class/udc/" + udc + "/state");
                    String speed = readSysfs(
                            "/sys/class/udc/" + udc + "/current_speed");
                    String now = state + " (" + speed + ")";
                    if (!now.equals(last)) {
                        last = now;
                        logLine("[udc] " + udc + " state=" + state
                                + " speed=" + speed
                                + ("configured".equals(state)
                                   ? " — host enumerated the gadget."
                                   : "not attached".equals(state)
                                     ? " — no host (cable out?)." : ""));
                    }
                    try { Thread.sleep(2000); }
                    catch (InterruptedException ignored) { }
                }
                logLine("[udc] State watcher stopped.");
            }
        }, "qvb-udc-watch").start();
    }

    private String readSysfs(String path) {
        try {
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.FileReader(path));
            try {
                String line = r.readLine();
                return line == null ? "?" : line.trim();
            } finally {
                r.close();
            }
        } catch (Exception e) {
            // sysfs may be SELinux-hidden from apps; go via root.
            RootShell.Result res = RootShell.run(
                    "cat " + path + " 2>/dev/null", null, false);
            String out = res.out.trim();
            return out.isEmpty() ? "unreadable" : out;
        }
    }

    private void bridgeFailed(String why) {
        bridgeBusy = false;
        bridgeRunning = false;
        bridgeFailedFlag = true;
        setBridgeStatus("Bridge: FAILED — " + why);
        // Surface the log: expand SYSTEM // CONTROLS on failure.
        setControlsExpanded(true);
        logLine("[bridge] FAILED: " + why);
        runOnUiThread(new Runnable() {
            @Override public void run() {
                bridgeButton.setText("▶ START BRIDGE");
                refreshAsyncGuardUi();
            }
        });
    }

    private synchronized void stopBridge() {
        if (!bridgeRunning || bridgeBusy) return;
        bridgeBusy = true;
        bridgeButton.setText("⏳ STOPPING…");
        new Thread(new Runnable() {
            @Override public void run() {
                if (bridgeEngine != null) bridgeEngine.stop();
                if (gadgetManager != null) gadgetManager.disable();
                bridgeRunning = false;
                bridgeBusy = false;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        bridgeButton.setText("▶ START BRIDGE");
                        refreshAsyncGuardUi();
                    }
                });
                setBridgeStatus("Bridge: off. USB restored to system control.");
                if (pendingRebootAfterStop) {
                    pendingRebootAfterStop = false;
                    logLine("[boot-guard] Bridge stopped — rebooting "
                            + "as requested.");
                    doReboot();
                }
            }
        }, "qvb-bridge-stop").start();
    }

    // -------------------------------------------------------- local engine

    private void startLocalWithPerms() {
        if (!ensurePerms(REQ_PERMS)) return;
        startLocal();
    }

    private boolean ensurePerms(int code) {
        List<String> need = new ArrayList<String>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= 31
                && checkSelfPermission("android.permission.BLUETOOTH_CONNECT")
                != PackageManager.PERMISSION_GRANTED) {
            need.add("android.permission.BLUETOOTH_CONNECT");
        }
        if (!need.isEmpty()) {
            requestPermissions(need.toArray(new String[0]), code);
            return false;
        }
        return true;
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            setStatus("Microphone permission denied — the voice changer needs it.");
            return;
        }
        if (code == REQ_PERMS) startLocal();
        else if (code == REQ_PERMS_BRIDGE) startBridge();
    }

    private synchronized void startLocal() {
        if (localRunning) return;
        if (bridgeRunning) {
            setStatus("Bridge is running — stop it before local mode.");
            return;
        }
        localRunning = true;
        startButton.setText("⏹ STOP LOCAL");
        localThread = new Thread(new Runnable() {
            @Override public void run() { localLoop(); }
        }, "voice-engine");
        localThread.start();
    }

    private synchronized void stopLocal() {
        localRunning = false;
        startButton.setText("▶ START LOCAL VOICE CHANGER");
        Thread t = localThread;
        localThread = null;
        if (t != null) {
            try { t.join(600); } catch (InterruptedException ignored) { }
        }
        setStatus("Local mode stopped.");
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (sharingLog || pickingSound) return; // sheet/picker up; keep engines running
        if (localRunning) stopLocal();
        if (bridgeRunning) stopBridge();
    }

    @Override
    protected void onResume() {
        super.onResume();
        sharingLog = false;
        pickingSound = false;
        refreshAsyncGuardUi();
    }

    private void applyBluetoothMicLocal(boolean on) {
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                if (on) {
                    List<AudioDeviceInfo> devices =
                            audioManager.getAvailableCommunicationDevices();
                    for (AudioDeviceInfo d : devices) {
                        if (d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                            audioManager.setCommunicationDevice(d);
                            return;
                        }
                    }
                    setStatus("No Bluetooth headset mic found — pair the earbuds first.");
                } else {
                    audioManager.clearCommunicationDevice();
                }
            } else if (on) {
                audioManager.startBluetoothSco();
                audioManager.setBluetoothScoOn(true);
            } else {
                audioManager.setBluetoothScoOn(false);
                audioManager.stopBluetoothSco();
            }
        } catch (Exception e) {
            setStatus("Bluetooth mic routing failed: " + e.getMessage());
        }
    }

    private void localLoop() {
        AudioRecord record = null;
        AudioTrack track = null;
        try {
            if (useBluetoothMic) applyBluetoothMicLocal(true);
            // v0.3 gain fix: VOICE_COMMUNICATION + MODE_IN_COMMUNICATION
            // put local mode on the call path (earpiece volume curve,
            // AEC/NS attenuation) — "super quiet". Built-in mic now
            // uses plain MIC + media output; BT SCO keeps comm path.
            audioManager.setMode(useBluetoothMic
                    ? AudioManager.MODE_IN_COMMUNICATION
                    : AudioManager.MODE_NORMAL);

            int recMin = AudioRecord.getMinBufferSize(SR_LOCAL,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            record = new AudioRecord(useBluetoothMic
                    ? MediaRecorder.AudioSource.VOICE_COMMUNICATION
                    : MediaRecorder.AudioSource.MIC,
                    SR_LOCAL, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(recMin, SR_LOCAL / 5));
            if (record.getState() != AudioRecord.STATE_INITIALIZED) {
                setStatus("Could not open the microphone. Is another app using it?");
                return;
            }

            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(useBluetoothMic
                            ? AudioAttributes.USAGE_VOICE_COMMUNICATION
                            : AudioAttributes.USAGE_MEDIA)
                    .setContentType(useBluetoothMic
                            ? AudioAttributes.CONTENT_TYPE_SPEECH
                            : AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();
            int trkMin = AudioTrack.getMinBufferSize(SR_LOCAL,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            track = new AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(new AudioFormat.Builder()
                            .setSampleRate(SR_LOCAL)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build())
                    .setBufferSizeInBytes(Math.max(trkMin, SR_LOCAL / 5))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build();
            if (track.getState() != AudioTrack.STATE_INITIALIZED) {
                setStatus("Could not open audio output.");
                return;
            }

            try {
                if (android.media.audiofx.AutomaticGainControl.isAvailable()) {
                    android.media.audiofx.AutomaticGainControl agc =
                            android.media.audiofx.AutomaticGainControl.create(
                                    record.getAudioSessionId());
                    if (agc != null) agc.setEnabled(true);
                }
            } catch (Exception ignored) { }
            VoiceDsp.Dsp dsp = new VoiceDsp.Dsp(SR_LOCAL);
            short[] in = new short[FRAME_LOCAL];
            short[] out = new short[FRAME_LOCAL];
            record.startRecording();
            track.play();
            setStatus("Local live: " + VoiceDsp.EFFECTS[effect]
                    + (useBluetoothMic ? " · Bluetooth mic" : " · phone/wired mic")
                    + (usbOutRoute ? " · USB/media out" : " · headset out"));

            while (localRunning) {
                int n = record.read(in, 0, FRAME_LOCAL);
                if (n <= 0) {
                    if (n < 0) break;
                    continue;
                }
                for (int i = 0; i < n; i++) {
                    float x = micMuted ? 0f : (in[i] / 32768f) * micGain;
                    float y = dsp.process(x, effect);
                    y += mixVoices();
                    y = BridgeEngine.limit(y * outGain);
                    out[i] = (short) (y * 32767f);
                }
                track.write(out, 0, n);
            }
        } catch (Exception e) {
            setStatus("Audio engine error: " + e.getMessage());
        } finally {
            localRunning = false;
            try { if (record != null) { record.stop(); record.release(); } }
            catch (Exception ignored) { }
            try { if (track != null) { track.stop(); track.release(); } }
            catch (Exception ignored) { }
            if (useBluetoothMic) applyBluetoothMicLocal(false);
            audioManager.setMode(AudioManager.MODE_NORMAL);
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    startButton.setText("▶ START LOCAL VOICE CHANGER");
                }
            });
        }
    }

    private float mixVoices() {
        synchronized (voices) {
            float sum = 0f;
            for (int i = voices.size() - 1; i >= 0; i--) {
                Voice v = voices.get(i);
                if (v.pos >= v.samples.length) {
                    voices.remove(i);
                } else {
                    sum += v.samples[v.pos++];
                }
            }
            return sum * 0.8f;
        }
    }

    // ---------------------------------------------------------- soundboard

    private void playPad(int idx) {
        int sr = bridgeRunning ? GadgetManager.RATE : SR_LOCAL;
        playSamples(VoiceDsp.synthPad(idx, sr));
    }

    private void playCustom(final CustomSounds.Sound sound) {
        final int sr = bridgeRunning ? GadgetManager.RATE : SR_LOCAL;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    playSamples(sound.samplesAt(sr));
                } catch (Exception e) {
                    logLine("[soundboard] Couldn't load '" + sound.name
                            + "': " + e.getMessage());
                }
            }
        }, "qvb-custom-load").start();
    }

    /** Mix samples into the running engine, or one-shot if both are off. */
    private void playSamples(final float[] samples) {
        if (bridgeRunning || localRunning) {
            synchronized (voices) {
                voices.add(new Voice(samples));
            }
            return;
        }
        // Engines off: one-shot media playback so pads still audition.
        new Thread(new Runnable() {
            @Override public void run() {
                AudioTrack t = null;
                try {
                    short[] pcm = new short[samples.length];
                    for (int i = 0; i < samples.length; i++) {
                        float y = samples[i] * outGain;
                        if (y > 1f) y = 1f;
                        if (y < -1f) y = -1f;
                        pcm[i] = (short) (y * 32767f);
                    }
                    t = new AudioTrack.Builder()
                            .setAudioAttributes(new AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                    .build())
                            .setAudioFormat(new AudioFormat.Builder()
                                    .setSampleRate(SR_LOCAL)
                                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                    .build())
                            .setBufferSizeInBytes(Math.max(4096, pcm.length * 2))
                            .setTransferMode(AudioTrack.MODE_STATIC)
                            .build();
                    t.write(pcm, 0, pcm.length);
                    t.play();
                    Thread.sleep((long) (1000.0 * samples.length / SR_LOCAL) + 150);
                } catch (Exception ignored) {
                } finally {
                    if (t != null) t.release();
                }
            }
        }, "pad").start();
    }

    // ------------------------------------------- custom soundboard sounds

    private void pickSound() {
        try {
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            pick.addCategory(Intent.CATEGORY_OPENABLE);
            pick.setType("audio/*");
            // Don't let onPause stop the bridge just for the picker.
            pickingSound = true;
            startActivityForResult(pick, REQ_PICK_SOUND);
        } catch (Exception e) {
            pickingSound = false;
            setStatus("No file picker available: " + e.getMessage());
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_SOUND) return;
        pickingSound = false;
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;   // user backed out
        }
        final Uri uri = data.getData();
        setStatus("Importing sound…");
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    CustomSounds.ImportResult r =
                            customSounds.importSound(MainActivity.this, uri);
                    String msg = "Added '" + r.sound.name + "' ("
                            + String.format(Locale.US, "%.1f",
                                    r.sound.durationMs / 1000f)
                            + " s, from " + r.sourceDesc + ")"
                            + (r.trimmed
                               ? " — trimmed to " + CustomSounds.MAX_SECONDS + " s."
                               : ".");
                    logLine("[soundboard] " + msg);
                    setStatus(msg);
                } catch (Exception e) {
                    logLine("[soundboard] Import failed: " + e.getMessage());
                    setStatus("Import failed: " + e.getMessage());
                }
                runOnUiThread(new Runnable() {
                    @Override public void run() { refreshCustomButtons(); }
                });
            }
        }, "qvb-import").start();
    }

    private void refreshCustomButtons() {
        if (customContainer == null) return;
        customContainer.removeAllViews();
        List<CustomSounds.Sound> list = customSounds.list();
        customHint.setText(list.isEmpty()
                ? "// CUSTOM SOUNDS: none yet — add your own below"
                : "// CUSTOM SOUNDS (tap to play, long-press to rename/delete)");
        LinearLayout row = null;
        for (int i = 0; i < list.size(); i++) {
            if (i % 2 == 0) {
                row = row();
                customContainer.addView(row);
            }
            final CustomSounds.Sound sound = list.get(i);
            final int accent = CyberUi.PAD_ACCENTS[
                    (i + 2) % CyberUi.PAD_ACCENTS.length];
            final Button b = CyberUi.pad(this, "🔊\n" + sound.name + "  ("
                    + String.format(Locale.US, "%.1fs",
                            sound.durationMs / 1000f) + ")", accent);
            b.setTextSize(17);
            b.setLayoutParams(weighted(1f, dp(96)));
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    playCustom(sound);
                    flashPad(b, accent,
                            Math.min(sound.durationMs, 3000));
                }
            });
            b.setOnLongClickListener(new View.OnLongClickListener() {
                @Override public boolean onLongClick(View v) {
                    showCustomSoundDialog(sound);
                    return true;
                }
            });
            row.addView(b);
        }
    }

    private void showCustomSoundDialog(final CustomSounds.Sound sound) {
        final EditText nameField = new EditText(this);
        nameField.setText(sound.name);
        nameField.setSelection(sound.name.length());
        new AlertDialog.Builder(this)
                .setTitle("Custom sound")
                .setView(nameField)
                .setPositiveButton("Rename", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        customSounds.rename(sound,
                                nameField.getText().toString());
                        refreshCustomButtons();
                    }
                })
                .setNeutralButton("Delete", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        customSounds.delete(sound);
                        logLine("[soundboard] Deleted '" + sound.name + "'.");
                        refreshCustomButtons();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ---------------------------------------------------- compatibility

    private void runCompatCheck() {
        checkView.setText("Checking…");
        new Thread(new Runnable() {
            @Override public void run() {
                final String report = compatReport();
                runOnUiThread(new Runnable() {
                    @Override public void run() { checkView.setText(report); }
                });
            }
        }, "compat").start();
    }

    private String compatReport() {
        StringBuilder sb = new StringBuilder();
        sb.append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" · Android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("Kernel: ")
                .append(System.getProperty("os.version", "unknown")).append('\n');

        String uac2 = kernelConfig("CONFIG_USB_CONFIGFS_F_UAC2");
        String uac1 = kernelConfig("CONFIG_USB_CONFIGFS_F_UAC1");
        sb.append("UAC2 gadget in kernel: ").append(uac2).append('\n');
        sb.append("UAC1 gadget in kernel: ").append(uac1).append('\n');

        boolean configfs = new File("/config/usb_gadget").exists()
                || new File("/sys/kernel/config/usb_gadget").exists();
        sb.append("USB gadget configfs present: ")
                .append(configfs ? "yes" : "no / not visible").append('\n');

        String[] udcs = new File("/sys/class/udc").list();
        sb.append("USB device controllers: ")
                .append(udcs == null || udcs.length == 0 ? "none visible" : join(udcs))
                .append('\n');

        boolean su = new File("/system/bin/su").exists()
                || new File("/system/xbin/su").exists()
                || new File("/sbin/su").exists();
        sb.append("su binary visible: ")
                .append(su ? "yes" : "no (root may still be installable)").append('\n');

        sb.append("Audio devices now: ").append(audioDeviceSummary()).append("\n\n");

        if ("y".equals(uac2)) {
            sb.append("VERDICT: Strong candidate. Kernel has UAC2 — root it and "
                    + "use Start bridge.");
        } else if ("y".equals(uac1)) {
            sb.append("VERDICT: UAC1 only. This build's bridge is UAC2-only; "
                    + "UAC1 mode would need adding.");
        } else if ("unknown".equals(uac2)) {
            if (Build.VERSION.SDK_INT >= 31) {
                sb.append("VERDICT: Promising but unconfirmed from the app "
                        + "(SELinux hides the config unrooted). Android 12+ / "
                        + "kernel 5.10+ commonly ships UAC2; the bridge "
                        + "preflight as root is definitive.");
            } else {
                sb.append("VERDICT: Unlikely but unconfirmed. Pre-Android-12 "
                        + "kernels usually lack UAC2 without a custom kernel.");
            }
        } else {
            sb.append("VERDICT: Kernel lacks USB audio gadget support — "
                    + "can't present as a USB sound card without a custom kernel.");
        }
        return sb.toString();
    }

    private String kernelConfig(String key) {
        File f = new File("/proc/config.gz");
        if (!f.canRead()) return "unknown";
        BufferedReader r = null;
        try {
            r = new BufferedReader(new InputStreamReader(
                    new GZIPInputStream(new FileInputStream(f))));
            String line;
            while ((line = r.readLine()) != null) {
                if (line.startsWith(key + "=")) {
                    return line.substring(key.length() + 1).trim().toLowerCase(Locale.US);
                }
                if (line.equals("# " + key + " is not set")) return "n";
            }
            return "n";
        } catch (Exception e) {
            return "unknown";
        } finally {
            if (r != null) {
                try { r.close(); } catch (Exception ignored) { }
            }
        }
    }

    private String audioDeviceSummary() {
        try {
            AudioDeviceInfo[] devices =
                    audioManager.getDevices(AudioManager.GET_DEVICES_ALL);
            List<String> names = new ArrayList<String>();
            for (AudioDeviceInfo d : devices) {
                names.add(deviceTypeName(d.getType()));
            }
            return names.isEmpty() ? "none" : join(names.toArray(new String[0]));
        } catch (Exception e) {
            return "unavailable";
        }
    }

    private String deviceTypeName(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BUILTIN_MIC: return "built-in mic";
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return "speaker";
            case AudioDeviceInfo.TYPE_WIRED_HEADSET: return "wired headset";
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES: return "wired headphones";
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: return "Bluetooth SCO";
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP: return "Bluetooth A2DP";
            case AudioDeviceInfo.TYPE_USB_DEVICE: return "USB device";
            case AudioDeviceInfo.TYPE_USB_HEADSET: return "USB headset";
            case AudioDeviceInfo.TYPE_USB_ACCESSORY: return "USB accessory";
            default: return "type " + type;
        }
    }

    private String join(String[] parts) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(parts[i]);
        }
        return sb.toString();
    }
}
