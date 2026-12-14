package com.muse.questvoice;

/**
 * JNI wrapper for the UAC2 gadget PCM device (native lib qvbpcm,
 * TinyALSA underneath). Direction convention, from the phone's side:
 *   DIR_IN  (0): audio FROM the host — Quest game audio (ALSA capture,
 *                pcmC<N>D0c; kernel c_chmask).
 *   DIR_OUT (1): mic audio TO the host — what other players hear
 *                (ALSA playback, pcmC<N>D0p; kernel p_chmask).
 * 48 kHz S16, non-blocking; channel count per gadget profile
 * (mono mic / stereo game by default).
 */
public final class GadgetPcm {
    public static final int DIR_IN = 0;
    public static final int DIR_OUT = 1;

    private static boolean loaded = false;
    private static String loadError = null;

    static {
        try {
            System.loadLibrary("qvbpcm");
            loaded = true;
        } catch (Throwable t) {
            loadError = String.valueOf(t);
        }
    }

    public static boolean isLoaded() { return loaded; }
    public static String loadError() { return loadError; }

    private long handle = 0;

    /** Returns true if the PCM opened. */
    public boolean open(int card, int dir, int rate, int channels) {
        if (!loaded) return false;
        handle = nativeOpen(card, dir, rate, channels);
        return handle != 0;
    }

    /** Frames read, 0 on timeout, negative errno on error. */
    public int read(short[] buf, int frames, int timeoutMs) {
        if (handle == 0) return -19; // ENODEV
        return nativeRead(handle, buf, frames, timeoutMs);
    }

    /** Frames written, 0 if host not consuming, negative errno on error. */
    public int write(short[] buf, int frames) {
        if (handle == 0) return -19;
        return nativeWrite(handle, buf, frames);
    }

    /**
     * Per-attempt report of the most recent open() (native side):
     * exact config (card/device/dir/rate/channels/format) plus each
     * period/count tried with TinyALSA's pcm_get_error() string.
     * This is what makes an open failure diagnosable from the
     * exported log; before v0.3.1 it only reached logcat.
     */
    public String lastOpenReport() {
        return loaded ? nativeLastOpenReport() : "native lib not loaded";
    }

    public String error() {
        return handle == 0 ? lastOpenReport() : nativeError(handle);
    }

    public void close() {
        if (handle != 0) {
            nativeClose(handle);
            handle = 0;
        }
    }

    private static native long nativeOpen(int card, int dir, int rate, int channels);
    private static native String nativeLastOpenReport();
    private static native int nativeRead(long handle, short[] buf, int frames, int timeoutMs);
    private static native int nativeWrite(long handle, short[] buf, int frames);
    private static native void nativeClose(long handle);
    private static native String nativeError(long handle);
}
