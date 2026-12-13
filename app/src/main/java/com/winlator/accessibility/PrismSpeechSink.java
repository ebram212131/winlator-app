package com.winlator.accessibility;

import android.content.Context;
import android.util.Log;

import com.github.ethindp.prism.AndroidTextToSpeechBackend;
import com.github.ethindp.prism.BackendError;
import com.github.ethindp.prism.PrismContext;
import com.github.ethindp.prism.Unit;
import com.snapchat.djinni.Outcome;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * PrismSpeechSink — host-side speech output for the accessibility
 * supervisor, using the OFFICIAL Prism Android bindings
 * (com.github.ethindp.prism.*) shipped in the prism-release.aar
 * from https://github.com/ethindp/prism/releases.
 *
 * No custom bindings are written here. We instantiate the official
 * {@link AndroidTextToSpeechBackend} (an Android TextToSpeech-backed
 * implementation of {@code TextToSpeechBackend}) and call its
 * {@code speak(ByteBuffer, boolean)} method directly.
 *
 * Every call passes {@code interrupt=true} so that new utterances
 * interrupt any in-progress speech — mirroring how speech-dispatcher
 * handles "important" priority messages, so the user is not bombarded
 * with stale queued speech (a common complaint with speech-dispatcher
 * on GNU/Linux desktops).
 */
public final class PrismSpeechSink implements AccessibilitySupervisor.SpeechSink {
    public static final String TAG = "PrismSpeechSink";

    private final Context context;
    private AndroidTextToSpeechBackend backend;
    private volatile boolean initialized = false;
    private final Object initLock = new Object();

    public PrismSpeechSink(Context context) {
        this.context = context.getApplicationContext();
        ensureInitialized();
    }

    private void ensureInitialized() {
        if (initialized) return;
        synchronized (initLock) {
            if (initialized) return;
            try {
                // PrismContext is auto-initialized by PrismInitProvider
                // (declared in the AAR manifest). Guard anyway.
                try {
                    PrismContext.get();
                } catch (IllegalStateException ise) {
                    PrismContext.set(context);
                }
                AndroidTextToSpeechBackend b = new AndroidTextToSpeechBackend();
                Outcome<Unit, BackendError> result = b.initialize();
                if (result != null && result.errorOrNull() == null) {
                    backend = b;
                    initialized = true;
                    Log.i(TAG, "Prism AndroidTextToSpeechBackend initialized");
                } else {
                    BackendError err = result != null ? result.errorOrNull() : null;
                    Log.w(TAG, "Prism initialize() failed: " + err);
                    try { b.close(); } catch (Throwable ignored) {}
                }
            } catch (Throwable t) {
                Log.w(TAG, "Prism unavailable on this device", t);
            }
        }
    }

    @Override
    public void speak(String text) {
        if (text == null || text.isEmpty()) return;
        ensureInitialized();
        if (backend == null) {
            Log.d(TAG, "speak() skipped (no backend): " + text);
            return;
        }
        try {
            // interrupt=true -> QUEUE_FLUSH on Android TTS, so a new
            // utterance immediately cancels whatever was being spoken.
            // This is the behavior users expect from a screen-reader
            // style speech layer and avoids the speech-dispatcher
            // "stale queue" annoyance on Linux.
            ByteBuffer buf = ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
            Outcome<Unit, BackendError> r = backend.speak(buf, true);
            if (r != null && r.errorOrNull() != null) {
                Log.w(TAG, "speak() returned " + r.errorOrNull() + " for: " + text);
            }
        } catch (Throwable t) {
            Log.w(TAG, "speak() threw", t);
        }
    }

    /** Stop any in-progress speech. Called by the supervisor on exit. */
    public void stop() {
        if (backend == null) return;
        try {
            Outcome<Unit, BackendError> r = backend.stop();
            if (r != null && r.errorOrNull() != null) {
                Log.w(TAG, "stop() returned " + r.errorOrNull());
            }
        } catch (Throwable ignored) {}
    }

    public void shutdown() {
        if (backend == null) return;
        try { backend.close(); } catch (Throwable ignored) {}
        backend = null;
        initialized = false;
    }
}
