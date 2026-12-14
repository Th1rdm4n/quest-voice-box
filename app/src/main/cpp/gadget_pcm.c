/*
 * gadget_pcm.c — minimal JNI wrapper around TinyALSA for the UAC2 gadget
 * PCM device, part of Quest Voice Box.
 *
 * Approach (open PCM_IN for host->phone audio, PCM_OUT for phone->host mic
 * audio, period-size fallback list, pcm_wait timeouts) follows the
 * Flopster101/usbaudiobridge project (GPLv3); this file is original code
 * written for this app. TinyALSA itself is BSD-3-Clause (see
 * tinyalsa/LICENSE).
 */
#include <jni.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <android/log.h>
#include <tinyalsa/pcm.h>

#define LOG_TAG "QvbPcm"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

/*
 * Last open attempt report, accumulated across the period/count
 * fallback loop so the Java log (the diagnostic surface — logcat
 * isn't reachable from the phone) shows the exact config attempted
 * and TinyALSA's pcm_get_error() (which includes strerror(errno))
 * for each failure, instead of a bare "not open". v0.3.0's mono
 * open failure was undiagnosable from the exported log for exactly
 * this reason.
 */
static char last_open_report[4096];

static void report_append(const char *fmt, ...) {
    size_t used = strlen(last_open_report);
    if (used >= sizeof(last_open_report) - 1) return;
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(last_open_report + used, sizeof(last_open_report) - used,
              fmt, ap);
    va_end(ap);
}

/*
 * Open the gadget PCM. dir: 0 = PCM_IN (audio from host / game audio),
 * 1 = PCM_OUT (mic audio to host). Non-blocking so a host that is not
 * consuming/producing can never stall the Java audio threads; callers
 * handle -EAGAIN by dropping (write) or waiting (read).
 * Returns handle (pcm*) as jlong, or 0 on failure (see
 * nativeLastOpenReport for per-attempt configs + errors).
 *
 * Period fallbacks: original list first (stereo profile opened with
 * 480/4 on hardware — don't regress), smaller periods appended for
 * mono, whose period_bytes floor differs (kernel u_audio:
 * period_bytes_min = 2*max_psize/periods_min, periods_min=4,
 * period_bytes_max=PAGE_SIZE, buffer_bytes_max=16*PAGE_SIZE).
 */
JNIEXPORT jlong JNICALL
Java_com_muse_questvoice_GadgetPcm_nativeOpen(JNIEnv *env, jclass cls,
                                              jint card, jint dir,
                                              jint rate, jint channels) {
    static const unsigned int periods[] = {480, 960, 240, 1024, 512, 192, 128,
                                           96, 64, 48};
    static const unsigned int counts[] = {4, 6, 8};
    unsigned int flags = (dir == 1 ? PCM_OUT : PCM_IN) | PCM_NONBLOCK;

    last_open_report[0] = '\0';
    report_append("card=%d dev=0 dir=%s rate=%d ch=%d format=S16_LE "
                  "nonblock; attempts:",
                  card, dir == 1 ? "PCM_OUT(playback/mic)" : "PCM_IN(capture/game)",
                  rate, channels);
    for (unsigned int pi = 0; pi < sizeof(periods) / sizeof(periods[0]); pi++) {
        for (unsigned int ci = 0; ci < sizeof(counts) / sizeof(counts[0]); ci++) {
            struct pcm_config config;
            memset(&config, 0, sizeof(config));
            config.channels = (unsigned int)channels;
            config.rate = (unsigned int)rate;
            config.period_size = periods[pi];
            config.period_count = counts[ci];
            config.format = PCM_FORMAT_S16_LE;

            struct pcm *pcm = pcm_open((unsigned int)card, 0, flags, &config);
            if (pcm && pcm_is_ready(pcm)) {
                LOGI("pcm_open card=%d dir=%d rate=%d ch=%d period=%u count=%u OK",
                     card, dir, rate, channels, periods[pi], counts[ci]);
                report_append(" OK period=%u count=%u (refined period=%u "
                              "count=%u buffer=%u frames)",
                              periods[pi], counts[ci],
                              pcm_get_config(pcm)->period_size,
                              pcm_get_config(pcm)->period_count,
                              pcm_get_buffer_size(pcm));
                return (jlong)(intptr_t)pcm;
            }
            const char *err = pcm ? pcm_get_error(pcm) : "pcm_open returned NULL";
            LOGE("pcm_open card=%d dir=%d period=%u count=%u failed: %s",
                 card, dir, periods[pi], counts[ci], err);
            report_append(" [period=%u count=%u: %s]",
                          periods[pi], counts[ci], err ? err : "unknown");
            if (pcm) pcm_close(pcm);
        }
    }
    return 0;
}

JNIEXPORT jstring JNICALL
Java_com_muse_questvoice_GadgetPcm_nativeLastOpenReport(JNIEnv *env, jclass cls) {
    return (*env)->NewStringUTF(env, last_open_report);
}

/*
 * Read up to `frames` frames into buf (interleaved S16). Waits up to
 * timeoutMs for data. Returns frames read, 0 on timeout, negative errno
 * on error (-EAGAIN treated as timeout).
 */
JNIEXPORT jint JNICALL
Java_com_muse_questvoice_GadgetPcm_nativeRead(JNIEnv *env, jclass cls,
                                              jlong handle, jshortArray buf,
                                              jint frames, jint timeoutMs) {
    struct pcm *pcm = (struct pcm *)(intptr_t)handle;
    if (!pcm) return -ENODEV;
    int wait = pcm_wait(pcm, timeoutMs);
    if (wait == 0) return 0;                 /* timeout */
    if (wait < 0) return wait;

    jshort *dst = (*env)->GetShortArrayElements(env, buf, NULL);
    if (!dst) return -ENOMEM;
    unsigned int bytes = pcm_frames_to_bytes(pcm, (unsigned int)frames);
    int res = pcm_read(pcm, dst, bytes);
    (*env)->ReleaseShortArrayElements(env, buf, dst, 0);
    if (res == 0) return frames;
    if (errno == EAGAIN) return 0;
    /* XRUN and friends: try to recover in place, report the error. */
    pcm_prepare(pcm);
    return -errno;
}

/*
 * Write `frames` frames from buf. Non-blocking: returns frames written,
 * 0 if the host is not consuming (buffer full / not streaming), negative
 * errno on hard error.
 */
JNIEXPORT jint JNICALL
Java_com_muse_questvoice_GadgetPcm_nativeWrite(JNIEnv *env, jclass cls,
                                               jlong handle, jshortArray buf,
                                               jint frames) {
    struct pcm *pcm = (struct pcm *)(intptr_t)handle;
    if (!pcm) return -ENODEV;
    jshort *src = (*env)->GetShortArrayElements(env, buf, NULL);
    if (!src) return -ENOMEM;
    unsigned int bytes = pcm_frames_to_bytes(pcm, (unsigned int)frames);
    int res = pcm_write(pcm, src, bytes);
    (*env)->ReleaseShortArrayElements(env, buf, src, JNI_ABORT);
    if (res == 0) return frames;
    if (errno == EAGAIN) return 0;
    pcm_prepare(pcm);
    return -errno;
}

JNIEXPORT void JNICALL
Java_com_muse_questvoice_GadgetPcm_nativeClose(JNIEnv *env, jclass cls,
                                               jlong handle) {
    struct pcm *pcm = (struct pcm *)(intptr_t)handle;
    if (pcm) pcm_close(pcm);
}

JNIEXPORT jstring JNICALL
Java_com_muse_questvoice_GadgetPcm_nativeError(JNIEnv *env, jclass cls,
                                               jlong handle) {
    struct pcm *pcm = (struct pcm *)(intptr_t)handle;
    const char *msg = pcm ? pcm_get_error(pcm) : "no handle";
    return (*env)->NewStringUTF(env, msg ? msg : "unknown");
}
