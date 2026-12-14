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
 * Quest Voice Box v0.4.0 (eight more effects + intensity/pitch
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
    private static final String APP_VERSION = "0.4.0";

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
    private final List<Button> effectButtons = new ArrayList<Button>();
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
        logLine("Quest Voice Box v" + APP_VERSION + " ready. Native lib loaded: "
                + GadgetPcm.isLoaded()
                + (GadgetPcm.isLoaded() ? "" : " (" + GadgetPcm.loadError() + ")"));
    }

    // ------------------------------------------------------------------ UI

    private LinearLayout column() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private TextView label(String text, float sp, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setPadding(0, 18, 0, 6);
        return t;
    }

    private Button button(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(0xFF26303A);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        p.setMargins(6, 6, 6, 6);
        b.setLayoutParams(p);
        return b;
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = column();
        root.setPadding(36, 36, 36, 48);
        root.setBackgroundColor(0xFF101418);
        scroll.addView(root);

        TextView title = label("Quest Voice Box", 28, 0xFFFF8C42);
        title.setGravity(Gravity.CENTER);
        root.addView(title);
        TextView sub = label("Voice changer + soundboard for Quest 3 · v" + APP_VERSION,
                14, 0xFFB8C4CE);
        sub.setGravity(Gravity.CENTER);
        sub.setPadding(0, 0, 0, 10);
        root.addView(sub);

        statusView = label("", 15, 0xFFE8EEF2);
        root.addView(statusView);

        // ---- Bridge section ----
        root.addView(label("Quest bridge (rooted donor phone)", 17, 0xFFFF8C42));
        bridgeStatusView = label("Bridge: off. Root required; phone becomes "
                + "a USB headset for the Quest.", 14, 0xFFB8C4CE);
        root.addView(bridgeStatusView);
        bridgeButton = button("▶  Start bridge");
        bridgeButton.setBackgroundColor(0xFF1E6B3A);
        bridgeButton.setTextSize(18);
        bridgeButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (bridgeRunning) stopBridge();
                else startBridgeWithPerms();
            }
        });
        root.addView(bridgeButton);

        root.addView(label("Gadget profile (applies next bridge start). "
                + "Quest headset = stereo game audio + mono mic like a real "
                + "USB headset. If the Quest still won't stream, try the "
                + "others one at a time and export the log each run.",
                15, 0xFFB8C4CE));
        profile = loadProfile();
        for (final GadgetManager.Profile prof : GadgetManager.Profile.values()) {
            Button b = button(prof.label);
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

        root.addView(label("Voice monitor in earbuds (bridge)", 15, 0xFFB8C4CE));
        root.addView(slider(100, new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean u) {
                monitorGain = p / 200f; // 0..1, default 0.5
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        }));

        // ---- Local section ----
        root.addView(label("Local test mode (no Quest)", 17, 0xFFFF8C42));
        startButton = button("▶  Start local voice changer");
        startButton.setBackgroundColor(0xFFB3541E);
        startButton.setTextSize(18);
        startButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (localRunning) stopLocal();
                else startLocalWithPerms();
            }
        });
        root.addView(startButton);

        root.addView(label("Effect", 17, 0xFFFF8C42));
        LinearLayout row = null;
        for (int i = 0; i < VoiceDsp.EFFECTS.length; i++) {
            if (i % 4 == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                root.addView(row);
            }
            final int idx = i;
            Button b = button(VoiceDsp.EFFECTS[i]);
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            p.setMargins(6, 6, 6, 6);
            b.setLayoutParams(p);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    effect = idx;
                    refreshEffectButtons();
                }
            });
            effectButtons.add(b);
            row.addView(b);
        }

        final TextView intensityLabel = label("Effect intensity: 100%",
                15, 0xFFB8C4CE);
        root.addView(intensityLabel);
        SeekBar intensitySlider = slider(100, new SeekBar.OnSeekBarChangeListener() {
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
                + "(pitch effects: Deep/Chipmunk/Demon/Helium/Dark Lord/Ghost)",
                15, 0xFFB8C4CE);
        root.addView(pitchLabel);
        SeekBar pitchSlider = slider(12, new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean u) {
                int semis = p - 12;
                VoiceDsp.setPitchSemis(semis);
                pitchLabel.setText("Pitch offset: "
                        + (semis > 0 ? "+" : "") + semis + " semitones "
                        + "(pitch effects: Deep/Chipmunk/Demon/Helium/Dark Lord/Ghost)");
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
        pitchSlider.setMax(24);
        pitchSlider.setProgress(12);
        root.addView(pitchSlider);

        root.addView(label("Mic gain", 15, 0xFFB8C4CE));
        root.addView(slider(100, new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean u) {
                micGain = p / 50f;
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        }));
        root.addView(label("Output volume", 15, 0xFFB8C4CE));
        root.addView(slider(90, new SeekBar.OnSeekBarChangeListener() {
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
            @Override public void onClick(View v) { micMuted = muteCheck.isChecked(); }
        });
        root.addView(muteCheck);

        root.addView(label("Soundboard", 17, 0xFFFF8C42));
        String[] pads = {"📯 Air horn", "🎺 Sad trombone", "🌀 Boing",
                "🔫 Laser", "🥁 Rimshot", "🚨 Siren"};
        LinearLayout padRow = null;
        for (int i = 0; i < pads.length; i++) {
            if (i % 2 == 0) {
                padRow = new LinearLayout(this);
                padRow.setOrientation(LinearLayout.HORIZONTAL);
                root.addView(padRow);
            }
            final int idx = i;
            Button b = button(pads[i]);
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            p.setMargins(6, 6, 6, 6);
            b.setLayoutParams(p);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { playPad(idx); }
            });
            padRow.addView(b);
        }

        customHint = label("", 14, 0xFFB8C4CE);
        root.addView(customHint);
        customContainer = column();
        root.addView(customContainer);
        Button addSoundButton = button("➕  Add sound (mp3/wav/ogg/m4a, max 30 s)");
        addSoundButton.setBackgroundColor(0xFF1E6B3A);
        addSoundButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { pickSound(); }
        });
        root.addView(addSoundButton);
        refreshCustomButtons();

        root.addView(label("Check this phone", 17, 0xFFFF8C42));
        Button checkButton = button("Check kernel / USB audio gadget support");
        checkButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { runCompatCheck(); }
        });
        root.addView(checkButton);
        checkView = label("Unrooted, Android hides the kernel config from apps, "
                + "so this may say \"unknown\" — the bridge preflight (as root) "
                + "is the definitive check.", 14, 0xFFB8C4CE);
        checkView.setTextIsSelectable(true);
        root.addView(checkView);

        root.addView(label("Bridge log (export it if it fails — screenshots "
                + "come up blank)", 17, 0xFFFF8C42));
        logScroll = new ScrollView(this);
        logScroll.setBackgroundColor(0xFF0A0D10);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 700);
        logScroll.setLayoutParams(lp);
        logView = new TextView(this);
        logView.setTextColor(0xFFB8C4CE);
        logView.setTextSize(11);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setPadding(16, 16, 16, 16);
        logView.setTextIsSelectable(true);
        logScroll.addView(logView);
        root.addView(logScroll);

        Button logButton = button("💾  Save / share log (.txt)");
        logButton.setBackgroundColor(0xFF1E6B3A);
        logButton.setTextSize(17);
        logButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { exportLog(); }
        });
        root.addView(logButton);

        root.addView(label("Notes", 17, 0xFFFF8C42));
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
                14, 0xFFB8C4CE));

        return scroll;
    }

    private SeekBar slider(int initial, SeekBar.OnSeekBarChangeListener listener) {
        SeekBar s = new SeekBar(this);
        s.setMax(200);
        s.setProgress(initial);
        s.setOnSeekBarChangeListener(listener);
        return s;
    }

    private CheckBox check(String text) {
        CheckBox c = new CheckBox(this);
        c.setText(text);
        c.setTextColor(0xFFE8EEF2);
        c.setPadding(0, 14, 0, 14);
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
            profileButtons.get(i).setBackgroundColor(
                    all[i] == profile ? 0xFF1E6B3A : 0xFF26303A);
        }
    }

    private void refreshEffectButtons() {
        for (int i = 0; i < effectButtons.size(); i++) {
            effectButtons.get(i).setBackgroundColor(i == effect ? 0xFFB3541E : 0xFF26303A);
        }
    }

    private void setStatus(final String msg) {
        runOnUiThread(new Runnable() {
            @Override public void run() { statusView.setText(msg); }
        });
    }

    private void setBridgeStatus(final String msg) {
        runOnUiThread(new Runnable() {
            @Override public void run() { bridgeStatusView.setText(msg); }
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
        bridgeButton.setText("⏳ Starting bridge…");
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
                setBridgeStatus("Bridge: configuring USB gadget…");
                int card = gadgetManager.enable(profile);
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
                        bridgeButton.setText("⏹  Stop bridge");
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
        setBridgeStatus("Bridge: FAILED — " + why);
        logLine("[bridge] FAILED: " + why);
        runOnUiThread(new Runnable() {
            @Override public void run() { bridgeButton.setText("▶  Start bridge"); }
        });
    }

    private synchronized void stopBridge() {
        if (!bridgeRunning || bridgeBusy) return;
        bridgeBusy = true;
        bridgeButton.setText("⏳ Stopping bridge…");
        new Thread(new Runnable() {
            @Override public void run() {
                if (bridgeEngine != null) bridgeEngine.stop();
                if (gadgetManager != null) gadgetManager.disable();
                bridgeRunning = false;
                bridgeBusy = false;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        bridgeButton.setText("▶  Start bridge");
                    }
                });
                setBridgeStatus("Bridge: off. USB restored to system control.");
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
        startButton.setText("⏹  Stop local");
        localThread = new Thread(new Runnable() {
            @Override public void run() { localLoop(); }
        }, "voice-engine");
        localThread.start();
    }

    private synchronized void stopLocal() {
        localRunning = false;
        startButton.setText("▶  Start local voice changer");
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
                    startButton.setText("▶  Start local voice changer");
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
                ? "Custom sounds: none yet — add your own below."
                : "Custom sounds (tap to play, long-press to rename/delete):");
        LinearLayout row = null;
        for (int i = 0; i < list.size(); i++) {
            if (i % 2 == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                customContainer.addView(row);
            }
            final CustomSounds.Sound sound = list.get(i);
            Button b = button("🔊 " + sound.name + "  ("
                    + String.format(Locale.US, "%.1fs",
                            sound.durationMs / 1000f) + ")");
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            p.setMargins(6, 6, 6, 6);
            b.setLayoutParams(p);
            b.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { playCustom(sound); }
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
