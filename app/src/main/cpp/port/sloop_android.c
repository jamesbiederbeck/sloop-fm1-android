/* SPDX-License-Identifier: GPL-3.0-only */
/* SLOOP on Android: the machine thread (audio out through AAudio, the firmware between blocks), the panel's
 * events from the UI thread, and the JNI entry points of dev.sloopnative.Native. */
#include <jni.h>
#include <aaudio/AAudio.h>
#include <android/log.h>
#include <pthread.h>
#include <stdatomic.h>
#include <string.h>
#include <stdio.h>
#include <time.h>
#include <unistd.h>
#include "sloop_core.h"

#define TAG "sloop"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

/* ---------------------------------------------------------------- events from the panel --- */
enum { EV_KEY, EV_BTN, EV_KNOB, EV_MASTER, EV_MIDI };
typedef struct { uint8_t kind, id, n, b[3]; int16_t val; } ev_t;
#define QN 2048u
static ev_t q[QN];
static uint32_t q_head, q_tail;                       /* under mu */
static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t cv = PTHREAD_COND_INITIALIZER;

static void push(ev_t e)
{
    pthread_mutex_lock(&mu);
    if (q_tail - q_head < QN) q[q_tail++ % QN] = e;
    pthread_mutex_unlock(&mu);
}

/* the firmware reads the panel once a UI pass (every 15 ms): a key or button let go before a pass saw it
 * down would be lost, so a release waits for the pass after its press (and the events behind it wait too) */
static uint32_t down_pass_key[27], down_pass_btn[14];
static void drain(void)
{
    pthread_mutex_lock(&mu);
    while (q_head != q_tail) {
        ev_t e = q[q_head % QN];
        uint32_t passes = sloop_ui_passes();
        if (e.kind == EV_KEY && !e.val && down_pass_key[e.id] == passes) break;
        if (e.kind == EV_BTN && !e.val && down_pass_btn[e.id] == passes) break;
        q_head++;
        switch (e.kind) {
        case EV_KEY:
            if (e.val) down_pass_key[e.id] = passes;
            sloop_key(e.id, e.val);
            break;
        case EV_BTN:
            if (e.val) down_pass_btn[e.id] = passes;
            sloop_button(e.id, e.val);
            break;
        case EV_KNOB: sloop_knob(e.id, e.val); break;
        case EV_MASTER: sloop_master((uint32_t)e.val); break;
        case EV_MIDI: sloop_midi(e.b, e.n); break;
        }
    }
    pthread_mutex_unlock(&mu);
}

/* a preset import (JNI thread -> machine thread, one at a time: the firmware is single threaded) */
static struct { int pending, done, slot, rc; uint32_t engine, np; char name[16]; int16_t p[72]; uint8_t note[16], flags[16], has_pat; } imp;
static pthread_mutex_t imp_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t imp_cv = PTHREAD_COND_INITIALIZER;
static void do_import(void)
{
    pthread_mutex_lock(&mu);
    if (imp.pending) {
        imp.pending = 0;
        imp.rc = sloop_preset_put(imp.slot, imp.engine, imp.name, imp.p, imp.np,
                                  imp.has_pat ? imp.note : NULL, imp.has_pat ? imp.flags : NULL);
        imp.done = 1;
        pthread_cond_broadcast(&imp_cv);
    }
    pthread_mutex_unlock(&mu);
}

/* ---------------------------------------------------------------- what the panel shows --- */
static uint16_t shown[240 * 240];                     /* under mu */
static uint32_t shown_rev;
static uint8_t shown_leds[41];
static uint16_t scr_tmp[240 * 240];
static uint32_t pub_rev = 0xFFFFFFFFu;
static void publish(void)
{
    uint8_t leds[41];
    uint32_t rev = sloop_screen(scr_tmp);
    sloop_leds(leds);
    pthread_mutex_lock(&mu);
    if (rev != pub_rev) {
        memcpy(shown, scr_tmp, sizeof shown);
        shown_rev++;
        pub_rev = rev;
    }
    memcpy(shown_leds, leds, sizeof leds);
    pthread_mutex_unlock(&mu);
}

/* ---------------------------------------------------------------- the machine thread --- */
static pthread_t th;
static atomic_int run_state;                          /* 0 stopped, 1 running, 2 paused */
static atomic_int quit;
static atomic_int flush_req;
static int buffer_ms = 20;
static AAudioStream *stream;
static int32_t dev_rate = SLOOP_RATE, burst = 192;
static atomic_uint xruns_total, load_pm;              /* underruns, render load (per mille) */
static uint32_t xruns_base;
static char err_msg[160];
static int inited, flash_failed;

static void close_stream(void)
{
    if (stream) {
        int32_t x = AAudioStream_getXRunCount(stream);
        if (x > 0) xruns_base += (uint32_t)x;
        AAudioStream_requestStop(stream);
        AAudioStream_close(stream);
        stream = NULL;
    }
}

static int open_stream(void)
{
    AAudioStreamBuilder *b;
    aaudio_result_t r = AAudio_createStreamBuilder(&b);
    int32_t cap, size;
    if (r != AAUDIO_OK) return r;
    AAudioStreamBuilder_setDirection(b, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setSampleRate(b, SLOOP_RATE);
    AAudioStreamBuilder_setChannelCount(b, 2);
    AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_FLOAT);
    AAudioStreamBuilder_setSharingMode(b, AAUDIO_SHARING_MODE_SHARED);
    AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    r = AAudioStreamBuilder_openStream(b, &stream);
    AAudioStreamBuilder_delete(b);
    if (r != AAUDIO_OK) { stream = NULL; return r; }
    dev_rate = AAudioStream_getSampleRate(stream);
    burst = AAudioStream_getFramesPerBurst(stream);
    if (burst <= 0) burst = 192;
    cap = AAudioStream_getBufferCapacityInFrames(stream);
    size = (int32_t)((int64_t)buffer_ms * dev_rate / 1000);
    size = (size + burst - 1) / burst * burst;
    if (size < 2 * burst) size = 2 * burst;
    if (cap > 0 && size > cap) size = cap;
    AAudioStream_setBufferSizeInFrames(stream, size);
    LOGI("stream: %d Hz, burst %d, buffer %d of %d", dev_rate, burst, AAudioStream_getBufferSizeInFrames(stream), cap);
    r = AAudioStream_requestStart(stream);
    if (r != AAUDIO_OK) { close_stream(); return r; }
    return AAUDIO_OK;
}

static double now_s(void)
{
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (double)t.tv_sec + (double)t.tv_nsec * 1e-9;
}

#define MAXF 2048
static float in_buf[2 * (MAXF + 2)], out_buf[2 * MAXF];
static double rs_pos;                                  /* the resampler (when the device does not take 44.1 kHz) */
static float rs_prev[2];

/* n device frames into out_buf (SLOOP at 44.1 kHz, linearly resampled if the device runs at another rate) */
static void produce(int32_t n)
{
    if (dev_rate == SLOOP_RATE) { sloop_render(out_buf, (uint32_t)n); return; }
    {
        double step = (double)SLOOP_RATE / dev_rate, end = rs_pos + step * n;
        int32_t need = (int32_t)end, i;                    /* source frames to consume this call */
        if (need > MAXF) need = MAXF;
        in_buf[0] = rs_prev[0], in_buf[1] = rs_prev[1];    /* frame -1 */
        sloop_render(in_buf + 2, (uint32_t)need);
        for (i = 0; i < n; i++) {
            double p = rs_pos + step * i;                  /* position from frame -1 */
            int32_t k = (int32_t)p;
            float f = (float)(p - k);
            if (k >= need) k = need - 1, f = 1.0f;
            out_buf[2 * i] = in_buf[2 * k] + (in_buf[2 * k + 2] - in_buf[2 * k]) * f;
            out_buf[2 * i + 1] = in_buf[2 * k + 1] + (in_buf[2 * k + 3] - in_buf[2 * k + 1]) * f;
        }
        rs_pos = end - need;
        rs_prev[0] = in_buf[2 * need], rs_prev[1] = in_buf[2 * need + 1];
    }
}

static void *machine(void *arg)
{
    double busy = 0, span_t0 = now_s(), last_pub = 0;
    int stalls = 0;
    (void)arg;
    while (!atomic_load(&quit)) {
        int32_t n;
        double t0;
        if (atomic_load(&run_state) == 2) {                /* paused (the app is in the background) */
            close_stream();
            sloop_flush();
            pthread_mutex_lock(&mu);
            while (atomic_load(&run_state) == 2 && !atomic_load(&quit))
                pthread_cond_wait(&cv, &mu);
            pthread_mutex_unlock(&mu);
            continue;
        }
        if (!stream) {
            aaudio_result_t r = open_stream();
            if (r != AAUDIO_OK) {
                snprintf(err_msg, sizeof err_msg, "audio: %s", AAudio_convertResultToText(r));
                LOGW("%s", err_msg);
                usleep(500000);
                continue;
            }
            err_msg[0] = 0;
        }
        if (atomic_exchange(&flush_req, 0)) sloop_flush();
        drain();
        do_import();
        n = burst > MAXF ? MAXF : burst;
        t0 = now_s();
        produce(n);
        busy += now_s() - t0;
        if (t0 - last_pub > 0.012) { publish(); last_pub = t0; }
        {
            /* A route change (Bluetooth connecting or switching, a USB device) can leave the stream stopped, paused or
             * stuck without write() reporting an error: it then returns fewer frames (a timeout) for ever, and there
             * is no sound until the app is restarted. So a short timeout, and a stream that is not running, or that
             * takes nothing twice in a row, is closed and opened again on the current route. */
            aaudio_result_t w = AAudioStream_write(stream, out_buf, n, 100000000LL);
            aaudio_stream_state_t st = AAudioStream_getState(stream);
            if (w == n) stalls = 0; else if (w >= 0) stalls++;
            if (w < 0 || stalls >= 2 ||
                (st != AAUDIO_STREAM_STATE_STARTED && st != AAUDIO_STREAM_STATE_STARTING)) {
                LOGW("stream lost (write %d of %d: %s, state %s): reopening", (int)w, (int)n,
                     w < 0 ? AAudio_convertResultToText(w) : "short", AAudio_convertStreamStateToText(st));
                close_stream();
                stalls = 0;
                rs_pos = 0; rs_prev[0] = rs_prev[1] = 0;   /* (the next route may run at another rate) */
                continue;
            }
        }
        if (t0 - span_t0 > 0.5) {
            int32_t x = AAudioStream_getXRunCount(stream);
            atomic_store(&xruns_total, xruns_base + (uint32_t)(x > 0 ? x : 0));
            atomic_store(&load_pm, (unsigned)(busy / (t0 - span_t0) * 1000.0));
            busy = 0, span_t0 = t0;
        }
    }
    close_stream();
    sloop_flush();                                     /* (the firmware stays as it is: a later start goes on from here) */
    return NULL;
}

/* ---------------------------------------------------------------- JNI: dev.sloopnative.Native --- */
#define JN(name) Java_dev_sloopnative_Native_##name

JNIEXPORT jstring JNICALL JN(start)(JNIEnv *env, jclass c, jstring flash, jint bufferMs)
{
    const char *path;
    int rc;
    (void)c;
    if (atomic_load(&run_state)) return NULL;
    if (!inited) {                                     /* once a process: the firmware's state lives on between starts */
        path = (*env)->GetStringUTFChars(env, flash, NULL);
        rc = sloop_init(path);
        (*env)->ReleaseStringUTFChars(env, flash, path);
        inited = 1;
        flash_failed = rc != 0;
    }
    rc = flash_failed;
    buffer_ms = bufferMs < 5 ? 5 : bufferMs > 200 ? 200 : bufferMs;
    atomic_store(&quit, 0);
    atomic_store(&run_state, 1);
    if (pthread_create(&th, NULL, machine, NULL)) {
        atomic_store(&run_state, 0);
        return (*env)->NewStringUTF(env, "could not start the audio thread");
    }
    return rc ? (*env)->NewStringUTF(env, "the flash file could not be opened: projects stay in memory") : NULL;
}

JNIEXPORT void JNICALL JN(stop)(JNIEnv *env, jclass c)
{
    (void)env, (void)c;
    if (!atomic_load(&run_state)) return;
    pthread_mutex_lock(&mu);
    atomic_store(&quit, 1);
    pthread_cond_broadcast(&cv);
    pthread_mutex_unlock(&mu);
    pthread_join(th, NULL);
    atomic_store(&run_state, 0);
}

JNIEXPORT void JNICALL JN(setPaused)(JNIEnv *env, jclass c, jboolean paused)
{
    (void)env, (void)c;
    if (!atomic_load(&run_state)) return;
    pthread_mutex_lock(&mu);
    atomic_store(&run_state, paused ? 2 : 1);
    pthread_cond_broadcast(&cv);
    pthread_mutex_unlock(&mu);
}

JNIEXPORT void JNICALL JN(setBufferMs)(JNIEnv *env, jclass c, jint ms)
{
    (void)env, (void)c;
    buffer_ms = ms < 5 ? 5 : ms > 200 ? 200 : ms;
    if (stream) {
        int32_t size = (int32_t)((int64_t)buffer_ms * dev_rate / 1000);
        size = (size + burst - 1) / burst * burst;
        if (size < 2 * burst) size = 2 * burst;
        AAudioStream_setBufferSizeInFrames(stream, size);
    }
}

JNIEXPORT void JNICALL JN(flush)(JNIEnv *env, jclass c) { (void)env, (void)c; atomic_store(&flush_req, 1); }

/* a library preset into a user slot (slot < 0: the first free): the slot, or a negative sloop_preset_put code,
 * -4 when the machine does not answer. Waits for the machine thread (a few ms). */
JNIEXPORT jint JNICALL JN(importPreset)(JNIEnv *env, jclass c, jint slot, jint engine, jstring name, jshortArray params,
                                        jbyteArray notes, jbyteArray flags)
{
    jint np = (*env)->GetArrayLength(env, params), rc;
    const char *nm;
    struct timespec ts;
    (void)c;
    if (np < 8 || np > 72 || engine < 0) return -2;
    pthread_mutex_lock(&imp_mu);
    pthread_mutex_lock(&mu);
    memset(imp.name, 0, sizeof imp.name);
    nm = (*env)->GetStringUTFChars(env, name, NULL);
    strncpy(imp.name, nm, 12);
    (*env)->ReleaseStringUTFChars(env, name, nm);
    (*env)->GetShortArrayRegion(env, params, 0, np, imp.p);
    imp.has_pat = notes && flags && (*env)->GetArrayLength(env, notes) >= 16 && (*env)->GetArrayLength(env, flags) >= 16;
    if (imp.has_pat) {
        (*env)->GetByteArrayRegion(env, notes, 0, 16, (jbyte *)imp.note);
        (*env)->GetByteArrayRegion(env, flags, 0, 16, (jbyte *)imp.flags);
    }
    imp.slot = slot; imp.engine = (uint32_t)engine; imp.np = (uint32_t)np; imp.done = 0; imp.pending = 1;
    clock_gettime(CLOCK_REALTIME, &ts);
    ts.tv_sec += 3;
    while (!imp.done)
        if (pthread_cond_timedwait(&imp_cv, &mu, &ts)) break;
    if (imp.done) rc = imp.rc;
    else { imp.pending = 0; rc = -4; }
    pthread_mutex_unlock(&mu);
    pthread_mutex_unlock(&imp_mu);
    return rc;
}

JNIEXPORT void JNICALL JN(key)(JNIEnv *env, jclass c, jint k, jboolean down)
{
    (void)env, (void)c;
    if (k >= 0 && k < 27) push((ev_t){EV_KEY, (uint8_t)k, 0, {0}, down ? 1 : 0});
}

JNIEXPORT void JNICALL JN(button)(JNIEnv *env, jclass c, jint label, jboolean down)
{
    (void)env, (void)c;
    if (label >= 0 && label < SLOOP_NBTN) push((ev_t){EV_BTN, (uint8_t)label, 0, {0}, down ? 1 : 0});
}

JNIEXPORT void JNICALL JN(knob)(JNIEnv *env, jclass c, jint role, jint detents)
{
    (void)env, (void)c;
    if (role >= 0 && role < SLOOP_NENC && detents)
        push((ev_t){EV_KNOB, (uint8_t)role, 0, {0}, (int16_t)(detents > 100 ? 100 : detents < -100 ? -100 : detents)});
}

JNIEXPORT void JNICALL JN(master)(JNIEnv *env, jclass c, jint level)
{
    (void)env, (void)c;
    push((ev_t){EV_MASTER, 0, 0, {0}, (int16_t)(level < 0 ? 0 : level > 1023 ? 1023 : level)});
}

JNIEXPORT void JNICALL JN(midi)(JNIEnv *env, jclass c, jbyteArray data, jint off, jint len)
{
    jbyte buf[256];
    jint i;
    (void)c;
    while (len > 0) {
        jint k = len > 256 ? 256 : len;
        (*env)->GetByteArrayRegion(env, data, off, k, buf);
        for (i = 0; i < k; i += 3) {
            ev_t e = {EV_MIDI, 0, (uint8_t)(k - i < 3 ? k - i : 3), {0}, 0};
            memcpy(e.b, buf + i, e.n);
            push(e);
        }
        off += k, len -= k;
    }
}

/* the screen into a direct buffer (240 x 240 RGB565, native order: a Bitmap.Config.RGB_565's pixels) when it
 * changed since the revision given; returns the revision shown */
JNIEXPORT jint JNICALL JN(screen)(JNIEnv *env, jclass c, jobject dst, jint have)
{
    void *p = (*env)->GetDirectBufferAddress(env, dst);
    jint rev;
    (void)c;
    pthread_mutex_lock(&mu);
    rev = (jint)shown_rev;
    if (p && (*env)->GetDirectBufferCapacity(env, dst) >= (jlong)sizeof shown && rev != have)
        memcpy(p, shown, sizeof shown);
    pthread_mutex_unlock(&mu);
    return rev;
}

JNIEXPORT void JNICALL JN(leds)(JNIEnv *env, jclass c, jbyteArray out)
{
    uint8_t l[41];
    (void)c;
    pthread_mutex_lock(&mu);
    memcpy(l, shown_leds, sizeof l);
    pthread_mutex_unlock(&mu);
    (*env)->SetByteArrayRegion(env, out, 0, 41, (const jbyte *)l);
}

JNIEXPORT jint JNICALL JN(buttonId)(JNIEnv *env, jclass c, jint label)
{
    (void)env, (void)c;
    return (jint)sloop_button_id((uint32_t)label);
}

JNIEXPORT jstring JNICALL JN(status)(JNIEnv *env, jclass c)
{
    char s[200];
    (void)c;
    if (err_msg[0])
        snprintf(s, sizeof s, "%s", err_msg);
    else
        snprintf(s, sizeof s, "CPU %u%%, %d Hz, buffer %d ms, %u underruns", atomic_load(&load_pm) / 10u, dev_rate,
                 stream ? (int)(AAudioStream_getBufferSizeInFrames(stream) * 1000 / (dev_rate ? dev_rate : 1)) : 0,
                 atomic_load(&xruns_total));
    return (*env)->NewStringUTF(env, s);
}
