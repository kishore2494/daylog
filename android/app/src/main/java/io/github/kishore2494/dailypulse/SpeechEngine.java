package io.github.kishore2494.dailypulse;

import java.io.IOException;

/**
 * The recognizer of "Write down what I say" (build 136): tinyasr (Apache 2.0) as libdaylogspeech.so, the same source as the web
 * app's speech-engine.wasm. The C side is android/speech/speech_jni.c. Handles are plain addresses: 0 is never passed on.
 * Only SpeechWork uses it, on one thread, in the process ":speech".
 */
final class SpeechEngine {
    private SpeechEngine() {}

    /** The version of the language files it reads: API in speech.js. */
    static final int API = 10;
    private static Boolean ok;

    static synchronized boolean ok() {
        if (ok == null) {
            try {
                System.loadLibrary("daylogspeech");
                ok = version() == API;
            } catch (Throwable t) {
                ok = false;   // a kind of processor it was not built for
            }
        }
        return ok;
    }

    static native int version();
    static native int bigCores();
    static native long load(byte[] asr, byte[] vad, byte[] para, int threads) throws IOException;
    static native void unload(long models);
    static native long lidLoad(byte[] model, byte[] vad) throws IOException;
    static native byte[] lidPick(long lid, float[] pcm, int at, int n, byte[] codes);
    static native void lidUnload(long lid);
    static native long open(long models, byte[] lang, byte[] names) throws IOException;
    static native void push(long file, float[] pcm, int at, int n);
    static native byte[] next(long file);
    static native void finish(long file);
    static native void close(long file);
}
