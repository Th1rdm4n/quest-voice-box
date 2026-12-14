package com.muse.questvoice;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.audiofx.AutomaticGainControl;
import android.os.Build;

import java.util.List;

/**
 * Full-duplex audio bridge between the phone and the Quest over the
 * UAC2 gadget, all at 48 kHz:
 *
 *   mic (BT earbuds or built-in) -> DSP effects + soundboard
 *       -> gadget PCM_OUT -> Quest mic input (what other players hear)
 *   Quest game audio -> gadget PCM_IN
 *       -> mix with processed-voice monitor -> earbuds/speaker
 *
 * Clocking / drift: the mic thread is paced by AudioRecord and writes to
 * the gadget non-blocking (drops a 10 ms chunk rather than stall if the
 * Quest isn't consuming — e.g. cable out or mic not selected). The game
 * thread is paced by gadget reads and writes to AudioTrack; USB and
 * Bluetooth clocks drift against each other slowly, so if the AudioTrack
 * buffer grows past ~250 ms we drop a chunk to catch up, and underruns
 * just click. No resampler — for voice chat this is inaudible in
 * practice, and it keeps latency bounded. (Unverified on hardware.)
 *
 * Bluetooth tradeoff: BT earbud mic forces SCO (mono, ~16 kHz) for both
 * directions, so game audio drops to phone-call quality. Built-in mic
 * keeps earbuds on A2DP stereo for game audio and is lower latency —
 * recommended if the phone can ride in a pocket near his mouth.
 */
public final class BridgeEngine {

    public interface Controls {
        int effect();
        float micGain();
        float outGain();
        boolean micMuted();
        float monitorGain();
        boolean useBluetoothMic();
        /** Next soundboard sample at 48 kHz (0 if none playing). */
        float mixSoundboardSample();
        void status(String s);
        void log(String s);
    }

    private static final int SR = GadgetManager.RATE;   // 48000
    private static final int FRAME = 480;               // 10 ms

    private final Context ctx;
    private final Controls ctl;
    private final AudioManager audioManager;

    private GadgetManager.Profile profile = GadgetManager.Profile.QUEST_HEADSET;
    private volatile boolean running = false;
    private Thread micThread;
    private Thread gameThread;
    private GadgetPcm gadgetOut;   // mic -> Quest
    private GadgetPcm gadgetIn;    // game audio <- Quest

    // Processed-voice monitor ring (mono float), mic thread -> game thread.
    private final float[] monitorRing = new float[SR];
    private int monHead = 0, monTail = 0;
    private final Object monLock = new Object();

    // Stats for the on-screen log.
    private volatile long statMicFrames, statDroppedWrites;
    private volatile long statGameFrames, statReadTimeouts, statReadErrors;
    private volatile long statDroppedGameChunks;

    // Throttling for repetitive warnings (v0.2.1): when unplugged these
    // fired hundreds of times. Log the first occurrence, then at most one
    // summary per 10 s with the count since the last summary. The 10 s
    // stats line still carries the running totals.
    private static final long WARN_SUMMARY_MS = 10000;
    private long lastNotConsumingLogMs = 0;
    private long notConsumingSinceLog = 0;
    private long lastWriteErrorLogMs = 0;
    private long writeErrorsSinceLog = 0;
    private long lastReadErrorLogMs = 0;
    private long readErrorsSinceLog = 0;
    private volatile float micPeak = 0f;
    private volatile boolean micConsumingAnnounced = false;
    private volatile boolean readErrorsStoppedAnnounced = false;
    private AutomaticGainControl agcRef;

    public BridgeEngine(Context ctx, Controls ctl) {
        this.ctx = ctx;
        this.ctl = ctl;
        this.audioManager = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
    }

    public boolean isRunning() { return running; }

    /**
     * Open gadget PCMs and start both threads. Card from GadgetManager.
     * Directions disabled by the profile are skipped (mic-only profile
     * gets a monitor-only game thread; speaker-only sends no mic).
     */
    public synchronized boolean start(int card, GadgetManager.Profile profile) {
        this.profile = profile;
        if (running) return true;
        if (!GadgetPcm.isLoaded()) {
            ctl.log("[bridge] Native lib failed to load: " + GadgetPcm.loadError());
            return false;
        }
        if (profile.micChannels() > 0) {
            gadgetOut = new GadgetPcm();
            ctl.log("[bridge] Opening gadget PCM_OUT (mic to Quest): card "
                    + card + " device 0 (/dev/snd/pcmC" + card + "D0p) "
                    + profile.micChannels() + "ch " + SR + " Hz S16_LE nonblock");
            if (!gadgetOut.open(card, GadgetPcm.DIR_OUT, SR,
                    profile.micChannels())) {
                ctl.log("[bridge] ERROR: could not open gadget PCM_OUT (mic to Quest) "
                        + "on card " + card + ": " + gadgetOut.error());
                logOpenFailureHint(gadgetOut.error());
                dumpPcmDiagnostics(card);
                cleanupPcms();
                return false;
            }
            ctl.log("[bridge] PCM_OUT open: " + gadgetOut.lastOpenReport());
        }
        if (profile.gameChannels() > 0) {
            gadgetIn = new GadgetPcm();
            ctl.log("[bridge] Opening gadget PCM_IN (game audio): card "
                    + card + " device 0 (/dev/snd/pcmC" + card + "D0c) "
                    + profile.gameChannels() + "ch " + SR + " Hz S16_LE nonblock");
            if (!gadgetIn.open(card, GadgetPcm.DIR_IN, SR,
                    profile.gameChannels())) {
                ctl.log("[bridge] ERROR: could not open gadget PCM_IN (game audio) "
                        + "on card " + card + ": " + gadgetIn.error());
                logOpenFailureHint(gadgetIn.error());
                dumpPcmDiagnostics(card);
                cleanupPcms();
                return false;
            }
            ctl.log("[bridge] PCM_IN open: " + gadgetIn.lastOpenReport());
        }
        ctl.log("[bridge] Gadget PCMs open (card " + card + ", 48 kHz, mic "
                + profile.micChannels() + "ch, game "
                + profile.gameChannels() + "ch).");

        running = true;
        micThread = new Thread(new Runnable() {
            @Override public void run() { micLoop(); }
        }, "qvb-mic");
        gameThread = new Thread(new Runnable() {
            @Override public void run() { gameLoop(); }
        }, "qvb-game");
        micThread.start();
        gameThread.start();
        return true;
    }

    public synchronized void stop() {
        if (!running) return;
        running = false;
        joinQuiet(micThread);
        joinQuiet(gameThread);
        micThread = null;
        gameThread = null;
        cleanupPcms();
        ctl.log("[bridge] Stopped. micFrames=" + statMicFrames
                + " droppedWrites=" + statDroppedWrites
                + " gameFrames=" + statGameFrames
                + " readTimeouts=" + statReadTimeouts
                + " readErrors=" + statReadErrors
                + " droppedGameChunks=" + statDroppedGameChunks);
    }

    private void cleanupPcms() {
        if (gadgetOut != null) { gadgetOut.close(); gadgetOut = null; }
        if (gadgetIn != null) { gadgetIn.close(); gadgetIn = null; }
    }

    private void logOpenFailureHint(String err) {
        if (err != null && err.contains("Permission denied")) {
            ctl.log("[bridge] Permission error — SELinux policy didn't apply; "
                    + "see gadget log above.");
        } else if (err != null && err.contains("Invalid argument")) {
            ctl.log("[bridge] EINVAL from hw_params — config doesn't match the "
                    + "gadget's fixed constraints (channels/rate/format are "
                    + "exact-match in u_audio). Compare profile channels "
                    + "against p_chmask/c_chmask readback above.");
        }
    }

    /**
     * On PCM open failure, dump the kernel's view of the gadget card
     * into the exported log so the next round doesn't need a guess:
     * stream info + substream status/hw_params for both directions.
     */
    private void dumpPcmDiagnostics(int card) {
        String base = "/proc/asound/card" + card;
        String cmd = "for d in pcm0p pcm0c; do "
                + "echo \"== " + base + "/$d/info ==\"; "
                + "cat " + base + "/$d/info 2>&1; "
                + "echo \"== " + base + "/$d/sub0/status ==\"; "
                + "cat " + base + "/$d/sub0/status 2>&1; "
                + "echo \"== " + base + "/$d/sub0/hw_params ==\"; "
                + "cat " + base + "/$d/sub0/hw_params 2>&1; "
                + "done; echo '== /proc/asound/cards =='; cat /proc/asound/cards";
        RootShell.run(cmd, new RootShell.Log() {
            @Override public void line(String s) { ctl.log(s); }
        });
    }

    private static void joinQuiet(Thread t) {
        if (t == null) return;
        try { t.join(1500); } catch (InterruptedException ignored) { }
    }

    // ------------------------------------------------------------ mic path

    private void micLoop() {
        AudioRecord record = null;
        boolean bt = ctl.useBluetoothMic();
        try {
            if (bt) applyBluetoothMic(true);
            audioManager.setMode(bt
                    ? AudioManager.MODE_IN_COMMUNICATION
                    : AudioManager.MODE_NORMAL);

            int min = AudioRecord.getMinBufferSize(SR,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            // Built-in mic: plain MIC source. VOICE_COMMUNICATION +
            // MODE_NORMAL (v0.2.1) got call-path attenuation/AEC and
            // sounded super quiet. BT SCO keeps the comm source.
            record = new AudioRecord(bt
                    ? MediaRecorder.AudioSource.VOICE_COMMUNICATION
                    : MediaRecorder.AudioSource.MIC,
                    SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(min, SR / 5));
            if (record.getState() != AudioRecord.STATE_INITIALIZED) {
                ctl.log("[bridge] ERROR: could not open microphone.");
                ctl.status("Bridge: mic failed to open.");
                running = false;
                return;
            }
            if (!bt && Build.VERSION.SDK_INT >= 23) {
                // Pin built-in mic so BT earbuds stay A2DP for game audio.
                for (AudioDeviceInfo d : audioManager.getDevices(
                        AudioManager.GET_DEVICES_INPUTS)) {
                    if (d.getType() == AudioDeviceInfo.TYPE_BUILTIN_MIC) {
                        record.setPreferredDevice(d);
                        break;
                    }
                }
            }

            AutomaticGainControl agc = null;
            try {
                if (AutomaticGainControl.isAvailable()) {
                    agc = AutomaticGainControl.create(
                            record.getAudioSessionId());
                    if (agc != null) {
                        agcRef = agc;
                        agc.setEnabled(true);
                        ctl.log("[bridge] AutomaticGainControl on mic session.");
                    }
                }
            } catch (Exception e) {
                ctl.log("[bridge] AGC unavailable: " + e.getMessage());
            }
            VoiceDsp.Dsp dsp = new VoiceDsp.Dsp(SR);
            short[] in = new short[FRAME];
            int micCh = Math.max(1, profile.micChannels());
            short[] outBuf = new short[FRAME * micCh];
            record.startRecording();
            ctl.log("[bridge] Mic live (" + (bt ? "Bluetooth SCO" : "built-in")
                    + ") -> effects -> Quest.");
            long lastStats = System.currentTimeMillis();

            while (running) {
                int n = record.read(in, 0, FRAME);
                if (n <= 0) {
                    if (n < 0) {
                        ctl.log("[bridge] Mic read error " + n + ", stopping mic path.");
                        break;
                    }
                    continue;
                }
                float peak = 0f;
                for (int i = 0; i < n; i++) {
                    float x = ctl.micMuted() ? 0f : (in[i] / 32768f) * ctl.micGain();
                    float y = dsp.process(x, ctl.effect());
                    y += ctl.mixSoundboardSample();
                    y = limit(y * ctl.outGain());
                    if (Math.abs(y) > peak) peak = Math.abs(y);
                    short s = (short) (y * 32767f);
                    for (int c = 0; c < micCh; c++) outBuf[i * micCh + c] = s;
                    pushMonitor(y);
                }
                if (peak > micPeak) micPeak = peak;
                int w = gadgetOut == null ? n : gadgetOut.write(outBuf, n);
                if (w > 0 && statDroppedWrites > 0 && !micConsumingAnnounced) {
                    micConsumingAnnounced = true;
                    ctl.log("[bridge] Quest is consuming mic audio now "
                            + "(after " + statDroppedWrites + " dropped chunks).");
                    ctl.status("Bridge streaming — Quest is taking the mic.");
                }
                if (w == 0) {
                    statDroppedWrites++;
                    notConsumingSinceLog++;
                    long nowMs = System.currentTimeMillis();
                    if (statDroppedWrites == 1
                            || nowMs - lastNotConsumingLogMs >= WARN_SUMMARY_MS) {
                        ctl.log("[bridge] Quest not consuming mic audio "
                                + "(droppedWrites=" + statDroppedWrites
                                + ", +" + notConsumingSinceLog + " since last note"
                                + ") — cable in? External mic selected on Quest?");
                        lastNotConsumingLogMs = nowMs;
                        notConsumingSinceLog = 0;
                    }
                } else if (w < 0) {
                    writeErrorsSinceLog++;
                    long nowMs = System.currentTimeMillis();
                    if (lastWriteErrorLogMs == 0
                            || nowMs - lastWriteErrorLogMs >= WARN_SUMMARY_MS) {
                        ctl.log("[bridge] Gadget mic write error " + w
                                + " (" + gadgetOut.error() + ") x"
                                + writeErrorsSinceLog + " since last note");
                        lastWriteErrorLogMs = nowMs;
                        writeErrorsSinceLog = 0;
                    }
                }
                statMicFrames += n;

                long now = System.currentTimeMillis();
                if (now - lastStats > 10000) {
                    lastStats = now;
                    ctl.log("[bridge] stats mic=" + statMicFrames
                            + " droppedW=" + statDroppedWrites
                            + " game=" + statGameFrames
                            + " timeouts=" + statReadTimeouts
                            + " readErr=" + statReadErrors
                            + " droppedGame=" + statDroppedGameChunks
                            + " micPeak=" + String.format("%.2f", micPeak));
                    micPeak = 0f;
                }
            }
        } catch (Exception e) {
            ctl.log("[bridge] Mic path exception: " + e);
        } finally {
            try { if (agcRef != null) agcRef.release(); }
            catch (Exception ignored) { }
            try { if (record != null) { record.stop(); record.release(); } }
            catch (Exception ignored) { }
            if (bt) applyBluetoothMic(false);
            audioManager.setMode(AudioManager.MODE_NORMAL);
        }
    }

    // ----------------------------------------------------------- game path

    private void gameLoop() {
        AudioTrack track = null;
        try {
            int min = AudioTrack.getMinBufferSize(SR,
                    AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setSampleRate(SR)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build())
                    .setBufferSizeInBytes(Math.max(min, SR / 5 * 2))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build();
            if (track.getState() != AudioTrack.STATE_INITIALIZED) {
                ctl.log("[bridge] ERROR: could not open audio output for game audio.");
                return;
            }
            track.play();
            ctl.log("[bridge] Game audio path live (Quest -> earbuds/speaker + monitor).");

            short[] stereo = new short[FRAME * 2];
            long framesWritten = 0;
            boolean announcedGame = false;

            while (running) {
                if (gadgetIn == null) {
                    // Mic-only profile: no game stream exists. Pace the
                    // monitor feed at 10 ms and fall through.
                    sleep(10);
                    java.util.Arrays.fill(stereo, (short) 0);
                    float monOnly = ctl.monitorGain();
                    for (int i = 0; i < FRAME; i++) {
                        short s = clamp16(popMonitor() * monOnly);
                        stereo[i * 2] = s;
                        stereo[i * 2 + 1] = s;
                    }
                    track.write(stereo, 0, FRAME * 2);
                    continue;
                }
                int r = gadgetIn.read(stereo, FRAME, 100);
                if (r < 0) {
                    statReadErrors++;
                    readErrorsSinceLog++;
                    long nowMs = System.currentTimeMillis();
                    if (statReadErrors == 1
                            || nowMs - lastReadErrorLogMs >= WARN_SUMMARY_MS) {
                        ctl.log("[bridge] Gadget game-audio read error " + r
                                + " (" + gadgetIn.error() + ") x" + statReadErrors
                                + " total, +" + readErrorsSinceLog
                                + " since last note");
                        lastReadErrorLogMs = nowMs;
                        readErrorsSinceLog = 0;
                    }
                    sleep(50);
                    continue;
                }
                if (r == 0) {
                    // Quest not streaming (yet). Feed monitor-only silence
                    // so he still hears his changed voice.
                    statReadTimeouts++;
                    java.util.Arrays.fill(stereo, (short) 0);
                } else {
                    statGameFrames += r;
                    if (statReadErrors > 0 && !readErrorsStoppedAnnounced) {
                        readErrorsStoppedAnnounced = true;
                        ctl.log("[bridge] Game-audio read errors stopped "
                                + "(host opened the stream; "
                                + statReadErrors + " errors before).");
                    }
                    if (!announcedGame) {
                        announcedGame = true;
                        ctl.log("[bridge] Game audio flowing from Quest. "
                                + "If he hears it in the earbuds, the bridge works.");
                        ctl.status("Bridge streaming — game audio + voice live.");
                    }
                }

                float mon = ctl.monitorGain();
                for (int i = 0; i < FRAME; i++) {
                    float m = popMonitor() * mon;
                    float l = stereo[i * 2] / 32768f + m;
                    float rr = stereo[i * 2 + 1] / 32768f + m;
                    stereo[i * 2] = clamp16(l);
                    stereo[i * 2 + 1] = clamp16(rr);
                }

                // Drift control: if the output buffer is backing up
                // (USB clock faster than BT/speaker clock), drop a chunk.
                long buffered = framesWritten - track.getPlaybackHeadPosition();
                if (buffered > SR / 4) {   // >250 ms
                    statDroppedGameChunks++;
                    continue;
                }
                int w = track.write(stereo, 0, FRAME * 2);
                if (w > 0) framesWritten += w / 2;
            }
        } catch (Exception e) {
            ctl.log("[bridge] Game path exception: " + e);
        } finally {
            try { if (track != null) { track.stop(); track.release(); } }
            catch (Exception ignored) { }
        }
    }

    /** Soft limiter: linear to 0.8, tanh knee above. No hard clipping. */
    static float limit(float y) {
        float a = Math.abs(y);
        if (a <= 0.8f) return y;
        float over = (float) Math.tanh((a - 0.8f) / 0.2f);
        return Math.signum(y) * (0.8f + 0.2f * over);
    }

    private static short clamp16(float v) {
        if (v > 1f) v = 1f;
        if (v < -1f) v = -1f;
        return (short) (v * 32767f);
    }

    // -------------------------------------------------------------- monitor

    private void pushMonitor(float s) {
        synchronized (monLock) {
            monitorRing[monHead] = s;
            monHead = (monHead + 1) % monitorRing.length;
            if (monHead == monTail) {
                monTail = (monTail + 1) % monitorRing.length; // drop oldest
            }
        }
    }

    private float popMonitor() {
        synchronized (monLock) {
            if (monTail == monHead) return 0f;
            float s = monitorRing[monTail];
            monTail = (monTail + 1) % monitorRing.length;
            return s;
        }
    }

    // ------------------------------------------------------------ bluetooth

    private void applyBluetoothMic(boolean on) {
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                if (on) {
                    List<AudioDeviceInfo> devices =
                            audioManager.getAvailableCommunicationDevices();
                    for (AudioDeviceInfo d : devices) {
                        if (d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                            audioManager.setCommunicationDevice(d);
                            ctl.log("[bridge] Bluetooth SCO mic selected: "
                                    + d.getProductName());
                            return;
                        }
                    }
                    ctl.log("[bridge] WARNING: no Bluetooth headset mic found — "
                            + "pair earbuds to this phone, or switch to built-in mic.");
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
            ctl.log("[bridge] Bluetooth mic routing failed: " + e.getMessage());
        }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }
}
