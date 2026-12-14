package com.muse.questvoice;

import java.util.Random;

/**
 * Voice effects + synthesized soundboard, parameterized by sample rate
 * (16 kHz for local/BT-mic mode, 48 kHz for the USB gadget bridge).
 * Effects are classic DSP — no AI voices. Pitch shift is a delay-line
 * harmonizer, so Deep/Chipmunk sound gloriously cheap. That's the point.
 *
 * v0.4.0: eight more effects (Demon, Helium, Radio, Telephone,
 * Underwater, Dark Lord, Ghost, 8-bit) plus global intensity (wet/dry)
 * and pitch-offset controls. The controls are static volatiles set from
 * the UI so both engines pick them up with no plumbing changes in
 * BridgeEngine; Dsp reads them per sample (cheap volatile reads).
 */
public final class VoiceDsp {

    // Indices 0-7 unchanged from v0.1-v0.3 so nothing that remembered
    // an effect number breaks.
    public static final String[] EFFECTS = {
            "Clean", "Robot", "Alien", "Deep", "Chipmunk", "Echo", "Cave",
            "Megaphone", "Demon", "Helium", "Radio", "Telephone",
            "Underwater", "Dark Lord", "Ghost", "8-bit"
    };

    /** Wet/dry mix for effects, 0..1. 1 = full effect (pre-v0.4 behavior). */
    private static volatile float intensity = 1f;
    /** Extra pitch offset in semitones for pitch-based effects, -12..+12. */
    private static volatile float pitchSemis = 0f;

    public static void setIntensity(float v) {
        intensity = Math.max(0f, Math.min(1f, v));
    }

    public static void setPitchSemis(float semis) {
        pitchSemis = Math.max(-12f, Math.min(12f, semis));
    }

    /** Stateful per-sample effects. One instance per engine run. */
    public static final class Dsp {
        private final int sr;
        private double phase;                    // ring-mod carrier
        private final float[][] echoBufs;
        private final int[] echoPos = new int[3];
        private float lpState;                   // megaphone low-pass
        private float hpPrevIn, hpPrevOut;       // megaphone high-pass
        // v0.4 filter states (radio/telephone/underwater band-limiting).
        private float bpHpIn, bpHpOut, bpLp;
        private double lfoPhase;                 // underwater / ghost tremolo
        private float env;                       // radio squelch envelope
        private final Random noise = new Random(1234);
        // 8-bit sample-and-hold.
        private float holdVal;
        private int holdCount;
        // Delay-line pitch shifter (two crossfaded taps).
        private final int pitchW;
        private final float[] pitchBuf;
        private int pitchWrite;
        private double pitchPhase;
        private int lastEffect = -1;

        public Dsp(int sampleRate) {
            sr = sampleRate;
            echoBufs = new float[3][sr];
            pitchW = Math.max(256, sr / 16);     // 1024 @16k, 3000 @48k
            pitchBuf = new float[pitchW * 4];
        }

        public float process(float x, int fx) {
            if (fx == 0) return x;               // Clean: no wet/dry games
            float wet = processWet(x, fx);
            float k = intensity;
            if (k >= 0.999f) return wet;
            return x * (1f - k) + wet * k;
        }

        private float processWet(float x, int fx) {
            if (fx != lastEffect) {
                lastEffect = fx;
                java.util.Arrays.fill(pitchBuf, 0f);
                pitchPhase = 0;
            }
            switch (fx) {
                case 1: { // Robot
                    phase += 2 * Math.PI * 55.0 / sr;
                    float ring = (float) (x * Math.sin(phase));
                    return softClip(ring * 1.6f + x * 0.15f);
                }
                case 2: { // Alien: ring mod + echo
                    phase += 2 * Math.PI * 28.0 / sr;
                    float ring = (float) (x * Math.sin(phase));
                    return echo(ring * 1.4f, 0.18f, 0.35f, 0.45f, 0);
                }
                case 3: return pitchShift(x, pitchFactor(0.72f));   // Deep
                case 4: return pitchShift(x, pitchFactor(1.45f));   // Chipmunk
                case 5: return echo(x, 0.22f, 0.38f, 0.45f, 0);
                case 6: { // Cave: stacked echoes
                    float y = echo(x, 0.09f, 0.30f, 0.35f, 0);
                    y = echo(y, 0.17f, 0.30f, 0.30f, 1);
                    return echo(y, 0.29f, 0.25f, 0.25f, 2);
                }
                case 7: { // Megaphone: band-limit + drive
                    float hp = 0.92f * (hpPrevOut + x - hpPrevIn);
                    hpPrevIn = x;
                    hpPrevOut = hp;
                    lpState += 0.35f * (hp - lpState);
                    return softClip(lpState * 3.2f);
                }
                case 8: { // Demon: deep pitch + distortion + sub ring
                    float p = pitchShift(x, pitchFactor(0.55f));
                    phase += 2 * Math.PI * 40.0 / sr;
                    float sub = (float) (p * Math.sin(phase));
                    return softClip(p * 2.4f + sub * 0.7f) * 0.95f;
                }
                case 9: // Helium: strong pitch-up
                    return pitchShift(x, pitchFactor(1.9f));
                case 10: { // Radio: narrow band + drive + gated hiss
                    float y = bandLimit(x, 400f, 2800f);
                    float a = Math.abs(y);
                    env += (a > env ? 0.02f : 0.0005f) * (a - env);
                    float gate = env < 0.012f ? 0.15f : 1f;   // squelch
                    float hiss = (noise.nextFloat() * 2f - 1f) * 0.025f;
                    return softClip((y * 2.6f + hiss) * gate);
                }
                case 11: { // Telephone: clean band-limit, mild drive
                    float y = bandLimit(x, 300f, 3400f);
                    return softClip(y * 1.8f);
                }
                case 12: { // Underwater: wandering low-pass + slow swell
                    lfoPhase += 2 * Math.PI * 0.35 / sr;
                    double fc = 480 + 260 * Math.sin(lfoPhase);
                    bpLp += lpCoeff((float) fc) * (x - bpLp);
                    double swell = 0.75 + 0.25 * Math.sin(lfoPhase * 0.7 + 1.3);
                    return (float) (bpLp * 1.7 * swell);
                }
                case 13: { // Dark Lord: deep pitch + short hall
                    float p = pitchShift(x, pitchFactor(0.62f));
                    return echo(softClip(p * 1.5f), 0.14f, 0.28f, 0.32f, 0);
                }
                case 14: { // Ghost: raised pitch, long echo, slow tremolo
                    float p = pitchShift(x, pitchFactor(1.25f));
                    float y = echo(p, 0.28f, 0.45f, 0.5f, 0);
                    lfoPhase += 2 * Math.PI * 0.6 / sr;
                    double trem = 0.8 + 0.2 * Math.sin(lfoPhase);
                    return (float) (y * trem);
                }
                case 15: { // 8-bit: sample-hold + coarse quantization
                    int hold = Math.max(2, sr / 8000);
                    if (--holdCount <= 0) {
                        holdCount = hold;
                        holdVal = Math.round(x * 8f) / 8f;
                    }
                    return softClip(holdVal * 1.3f);
                }
                default:
                    return x;
            }
        }

        /** Apply the UI pitch-offset slider (semitones) to a base factor. */
        private float pitchFactor(float base) {
            float semis = pitchSemis;
            if (semis == 0f) return base;
            return base * (float) Math.pow(2.0, semis / 12.0);
        }

        private float lpCoeff(float fc) {
            return (float) (1.0 - Math.exp(-2.0 * Math.PI * fc / sr));
        }

        /** One-pole high-pass then low-pass; shared bp* state. */
        private float bandLimit(float x, float hpFc, float lpFc) {
            float hpA = (float) Math.exp(-2.0 * Math.PI * hpFc / sr);
            bpHpOut = hpA * (bpHpOut + x - bpHpIn);
            bpHpIn = x;
            bpLp += lpCoeff(lpFc) * (bpHpOut - bpLp);
            return bpLp;
        }

        private float echo(float x, float delaySec, float feedback, float mix, int ch) {
            float[] buf = echoBufs[ch];
            int delay = Math.min(buf.length - 1, (int) (delaySec * sr));
            int read = echoPos[ch] - delay;
            if (read < 0) read += buf.length;
            float delayed = buf[read];
            buf[echoPos[ch]] = x + delayed * feedback;
            echoPos[ch] = (echoPos[ch] + 1) % buf.length;
            return x * (1f - mix) + delayed * mix;
        }

        private float pitchShift(float x, float factor) {
            pitchBuf[pitchWrite] = x;
            pitchPhase += (1.0 - factor) / pitchW;
            if (pitchPhase >= 1.0) pitchPhase -= 1.0;
            if (pitchPhase < 0.0) pitchPhase += 1.0;
            double p2 = pitchPhase + 0.5;
            if (p2 >= 1.0) p2 -= 1.0;
            float g1 = (float) (1.0 - Math.abs(2.0 * pitchPhase - 1.0));
            float g2 = (float) (1.0 - Math.abs(2.0 * p2 - 1.0));
            float y = g1 * readTap(pitchPhase * pitchW)
                    + g2 * readTap(p2 * pitchW);
            pitchWrite = (pitchWrite + 1) % pitchBuf.length;
            return y;
        }

        private float readTap(double delay) {
            double pos = pitchWrite - delay;
            int i0 = (int) Math.floor(pos);
            double frac = pos - i0;
            int len = pitchBuf.length;
            float a = pitchBuf[((i0 % len) + len) % len];
            float b = pitchBuf[(((i0 + 1) % len) + len) % len];
            return (float) (a + (b - a) * frac);
        }

        private float softClip(float x) {
            return (float) Math.tanh(x);
        }
    }

    /** All pads are synthesized — no audio assets, no licensing questions. */
    public static float[] synthPad(int idx, int sr) {
        switch (idx) {
            case 0: { // Air horn: stacked saws
                float[] s = new float[(int) (0.9 * sr)];
                double[] freqs = {370, 466.16, 554.37};
                for (int i = 0; i < s.length; i++) {
                    double t = (double) i / sr;
                    double env = Math.min(1.0, t * 40) * Math.min(1.0, (0.9 - t) * 12);
                    double v = 0;
                    for (double f : freqs) {
                        double ph = (t * f) % 1.0;
                        v += (2 * ph - 1) * 0.22;
                    }
                    s[i] = (float) (v * env);
                }
                return s;
            }
            case 1: { // Sad trombone: Bb A Ab G, last note slides down
                double[] notes = {233.08, 220.0, 207.65, 196.0};
                float[] s = new float[(int) (2.0 * sr)];
                for (int i = 0; i < s.length; i++) {
                    double t = (double) i / sr;
                    int n = Math.min(3, (int) (t / 0.38));
                    double f = notes[n];
                    double local = t - n * 0.38;
                    if (n == 3) f *= Math.pow(0.82, Math.max(0, local - 0.25));
                    double env = Math.min(1.0, local * 30)
                            * Math.min(1.0, (2.0 - t) * 4);
                    double ph = 2 * Math.PI * f * t;
                    s[i] = (float) ((Math.sin(ph) * 0.55
                            + Math.sin(2 * ph) * 0.22
                            + Math.sin(3 * ph) * 0.10) * env);
                }
                return s;
            }
            case 2: { // Boing
                float[] s = new float[sr];
                double ph = 0;
                for (int i = 0; i < s.length; i++) {
                    double t = (double) i / sr;
                    double f = 140 + 420 * Math.exp(-3.5 * t)
                            * Math.abs(Math.sin(Math.PI * 2.2 * t));
                    ph += 2 * Math.PI * f / sr;
                    s[i] = (float) (Math.sin(ph) * 0.7 * Math.exp(-2.2 * t));
                }
                return s;
            }
            case 3: { // Laser
                float[] s = new float[(int) (0.4 * sr)];
                double ph = 0;
                for (int i = 0; i < s.length; i++) {
                    double t = (double) i / sr;
                    double f = 1400 * Math.exp(-6 * t) + 180;
                    ph += 2 * Math.PI * f / sr;
                    s[i] = (float) (Math.sin(ph) * 0.65 * Math.exp(-4 * t));
                }
                return s;
            }
            case 4: { // Rimshot: two thumps + noise crash
                float[] s = new float[(int) (1.1 * sr)];
                Random rnd = new Random(42);
                double[] hits = {0.0, 0.22, 0.44};
                for (int i = 0; i < s.length; i++) {
                    double t = (double) i / sr;
                    double v = 0;
                    for (double h : hits) {
                        double lt = t - h;
                        if (lt >= 0 && lt < 0.18) {
                            v += Math.sin(2 * Math.PI * 175 * lt)
                                    * Math.exp(-28 * lt) * 0.8;
                            v += (rnd.nextDouble() * 2 - 1)
                                    * Math.exp(-45 * lt) * 0.35;
                        }
                    }
                    double ct = t - 0.44;
                    if (ct >= 0) {
                        v += (rnd.nextDouble() * 2 - 1)
                                * Math.exp(-7 * ct) * 0.30;
                    }
                    s[i] = (float) Math.max(-1, Math.min(1, v));
                }
                return s;
            }
            default: { // Siren
                float[] s = new float[(int) (1.4 * sr)];
                double ph = 0;
                for (int i = 0; i < s.length; i++) {
                    double t = (double) i / sr;
                    double f = 900 + 320 * Math.sin(2 * Math.PI * 0.9 * t);
                    ph += 2 * Math.PI * f / sr;
                    double env = Math.min(1.0, t * 20)
                            * Math.min(1.0, (1.4 - t) * 8);
                    s[i] = (float) (Math.sin(ph) * 0.55 * env);
                }
                return s;
            }
        }
    }
}
