/* The bridge between SpeechEngine.java and tinyasr / tinylid (Apache 2.0, github.com/dkaraush/tinyasr), build 136.
 * Built together with the recognizer by build.sh into libdaylogspeech.so.
 * It opens no connection and no file but the ones Java names. Text crosses as UTF-8 bytes, because JNI strings cannot hold every character. */
#define _GNU_SOURCE
#include <jni.h>
#include <sched.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "tinyasr.h"
#include "tinylid.h"

#define F(ret, name) JNIEXPORT ret JNICALL Java_io_github_kishore2494_dailypulse_SpeechEngine_##name
#define P(t, h) ((t *)(intptr_t)(h))

static void fail(JNIEnv *e, const char *why) {
    jclass c = (*e)->FindClass(e, "java/io/IOException");
    if (c) (*e)->ThrowNew(e, c, why && *why ? why : "did not start");
}
/* bytes from Java as a C string; NULL for null. free() it. */
static char *text(JNIEnv *e, jbyteArray a) {
    if (!a) return NULL;
    jsize n = (*e)->GetArrayLength(e, a);
    char *s = malloc((size_t)n + 1);
    if (!s) return NULL;
    (*e)->GetByteArrayRegion(e, a, 0, n, (jbyte *)s);
    s[n] = 0;
    return s;
}
static jbyteArray bytes(JNIEnv *e, const char *s) {
    if (!s) return NULL;
    jsize n = (jsize)strlen(s);
    jbyteArray a = (*e)->NewByteArray(e, n);
    if (a) (*e)->SetByteArrayRegion(e, a, 0, n, (const jbyte *)s);
    return a;
}
static float *sound(JNIEnv *e, jfloatArray a, jint at, jint n) {
    if (!a || at < 0 || n <= 0 || at > (*e)->GetArrayLength(e, a) - n) return NULL;
    float *x = malloc((size_t)n * sizeof(float));
    if (x) (*e)->GetFloatArrayRegion(e, a, at, n, x);
    return x;
}

F(jint, version)(JNIEnv *e, jclass c) { (void)e; (void)c; return (jint)tinyasr_version(); }

/* Puts the calling thread on the phone's big cores and says how many there are; 0 = unknown, nothing changed. In the background
 * Android may allow only the small cores: then the call fails, and one thread per allowed core up to two is the answer. */
F(jint, bigCores)(JNIEnv *e, jclass c) {
    (void)e; (void)c;
    int cap[64], n = 0, max = 0, big = 0;
    for (; n < 64; n++) {
        char path[64];
        snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE *f = fopen(path, "r");
        if (!f) break;
        if (fscanf(f, "%d", &cap[n]) != 1) cap[n] = 0;
        fclose(f);
        if (cap[n] > max) max = cap[n];
    }
    cpu_set_t may, set;
    CPU_ZERO(&may); CPU_ZERO(&set);
    if (sched_getaffinity(0, sizeof may, &may) != 0) return 0;
    for (int i = 0; i < n; i++) if (max > 0 && cap[i] * 10 >= max * 9 && CPU_ISSET(i, &may)) { CPU_SET(i, &set); big++; }
    if (big > 0 && sched_setaffinity(0, sizeof set, &set) == 0) return big;
    int all = CPU_COUNT(&may);
    return all > 1 ? 2 : 1;
}

F(jlong, load)(JNIEnv *e, jclass c, jbyteArray asr, jbyteArray vad, jbyteArray para, jint threads) {
    (void)c;
    char err[512] = "", *a = text(e, asr), *v = text(e, vad), *p = text(e, para);
    tinyasr_models *m = a && v ? tinyasr_load_file(a, v, err, sizeof err) : NULL;
    if (m) {
        char no[256];
        if (p) tinyasr_set_para_file(m, p, no, sizeof no);   /* without paragraphs it still works */
        if (threads > 1) tinyasr_set_threads(m, (uint32_t)threads);
    }
    free(a); free(v); free(p);
    if (!m) fail(e, err);
    return (jlong)(intptr_t)m;
}
F(void, unload)(JNIEnv *e, jclass c, jlong m) { (void)e; (void)c; tinyasr_free(P(tinyasr_models, m)); }

/* which language is spoken: model and Silero VAD as bytes */
F(jlong, lidLoad)(JNIEnv *e, jclass c, jbyteArray model, jbyteArray vad) {
    (void)c;
    jsize n = (*e)->GetArrayLength(e, model), k = (*e)->GetArrayLength(e, vad);
    uint8_t *b = malloc((size_t)n + 1), *v = malloc((size_t)k + 1);
    TinylidModel *l = NULL;
    if (b && v) {
        (*e)->GetByteArrayRegion(e, model, 0, n, (jbyte *)b);
        (*e)->GetByteArrayRegion(e, vad, 0, k, (jbyte *)v);
        l = tinylid_load(b, (size_t)n);
        if (l) tinylid_set_vad(l, v, (size_t)k);
    }
    free(b); free(v);
    if (!l) fail(e, "language file");
    return (jlong)(intptr_t)l;
}
F(jbyteArray, lidPick)(JNIEnv *e, jclass c, jlong l, jfloatArray pcm, jint at, jint n, jbyteArray codes) {
    (void)c;
    char *k = text(e, codes), out[32] = "";
    float *x = sound(e, pcm, at, n), p = 0;
    int ok = k && x && tinylid_detect(P(TinylidModel, l), x, (size_t)n, k, out, sizeof out, &p) == 1;
    free(k); free(x);
    return ok ? bytes(e, out) : NULL;
}
F(void, lidUnload)(JNIEnv *e, jclass c, jlong l) { (void)e; (void)c; tinylid_free(P(TinylidModel, l)); }

/* one piece of a recording */
F(jlong, open)(JNIEnv *e, jclass c, jlong m, jbyteArray lang, jbyteArray names) {
    (void)c;
    char err[512] = "", *l = text(e, lang), *t = text(e, names);
    tinyasr_file *f = tinyasr_file_new(P(tinyasr_models, m), l, 0, err, sizeof err);
    if (f && t && *t) tinyasr_file_set_context(f, NULL, t, NULL, 0);
    free(l); free(t);
    if (!f) fail(e, err);
    return (jlong)(intptr_t)f;
}
F(void, push)(JNIEnv *e, jclass c, jlong f, jfloatArray pcm, jint at, jint n) {
    (void)c;
    float *x = sound(e, pcm, at, n);
    if (x) tinyasr_file_push(P(tinyasr_file, f), x, (size_t)n);
    free(x);
}
F(jbyteArray, next)(JNIEnv *e, jclass c, jlong f) { (void)c; return bytes(e, tinyasr_file_next(P(tinyasr_file, f))); }
F(void, finish)(JNIEnv *e, jclass c, jlong f) { (void)e; (void)c; tinyasr_file_finish(P(tinyasr_file, f)); }
F(void, close)(JNIEnv *e, jclass c, jlong f) { (void)e; (void)c; tinyasr_file_free(P(tinyasr_file, f)); }
