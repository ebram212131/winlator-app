package com.winlator.accessibility;

import android.content.Context;
import android.util.Log;
import android.view.View;

import com.github.ethindp.prism.AndroidScreenReaderBackend;
import com.github.ethindp.prism.AndroidTextToSpeechBackend;
import com.github.ethindp.prism.BackendError;
import com.github.ethindp.prism.PrismContext;
import com.github.ethindp.prism.TextToSpeechBackend;
import com.github.ethindp.prism.Unit;
import com.snapchat.djinni.Outcome;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * PrismSpeechSink — host-side speech output for the accessibility
 * supervisor, using the OFFICIAL Prism Android bindings.
 *
 * <p><b>Auto backend selection (mirrors PRISM's design — see
 * github.com/ethindp/prism):</b>
 * <ol>
 *   <li>Try {@link AndroidScreenReaderBackend} first — if a screen reader
 *       (TalkBack) is running, this sends TYPE_ANNOUNCEMENT accessibility
 *       events that TalkBack speaks. This is the proper PRISM way to route
 *       speech through TalkBack (NOT View.announceForAccessibility).</li>
 *   <li>If no screen reader is active, fall back to
 *       {@link AndroidTextToSpeechBackend} — Prism's own Android TTS
 *       engine wrapper.</li>
 * </ol>
 *
 * <p>Every speak() call passes {@code interrupt=true} so new utterances
 * cancel any in-progress speech.
 */
public final class PrismSpeechSink implements AccessibilitySupervisor.SpeechSink {
    public static final String TAG = "PrismSpeechSink";

    private final Context context;
    @SuppressWarnings("unused")
    private final View announcementView; // kept for API compat; PRISM handles TalkBack internally
    private TextToSpeechBackend backend;
    private volatile boolean initialized = false;
    private final Object initLock = new Object();

    public PrismSpeechSink(Context context) {
        this(context, null);
    }

    public PrismSpeechSink(Context context, View announcementView) {
        this.context = context.getApplicationContext();
        this.announcementView = announcementView;
    }

    /**
     * Initialize the best available PRISM backend. Tries
     * AndroidScreenReaderBackend first (TalkBack), then falls back to
     * AndroidTextToSpeechBackend (plain TTS). Called lazily by speak().
     */
    private void ensureInitialized() {
        if (initialized) return;
        synchronized (initLock) {
            if (initialized) return;
            A11yLogger.log(TAG, "ensureInitialized: starting PRISM auto backend selection");
            try {
                // Ensure PrismContext is set (auto-initialized by PrismInitProvider,
                // but guard anyway).
                try {
                    PrismContext.get();
                } catch (IllegalStateException ise) {
                    A11yLogger.log(TAG, "ensureInitialized: PrismContext not set, setting now");
                    PrismContext.set(context);
                }

                // 1. Try AndroidScreenReaderBackend — if TalkBack is active,
                //    this routes speech through accessibility events.
                //    This is PRISM's official screen reader backend.
                A11yLogger.log(TAG, "ensureInitialized: trying AndroidScreenReaderBackend...");
                try {
                    AndroidScreenReaderBackend srBackend = new AndroidScreenReaderBackend();
                    Outcome<Unit, BackendError> srResult = srBackend.initialize();
                    if (srResult != null && srResult.errorOrNull() == null) {
                        backend = srBackend;
                        initialized = true;
                        A11yLogger.log(TAG, "ensureInitialized: AndroidScreenReaderBackend OK (TalkBack active, name=" + srBackend.getName() + ")");
                        return;
                    }
                    BackendError srErr = srResult != null ? srResult.errorOrNull() : null;
                    A11yLogger.log(TAG, "ensureInitialized: AndroidScreenReaderBackend unavailable: " + srErr);
                } catch (Throwable t) {
                    A11yLogger.log(TAG, "ensureInitialized: AndroidScreenReaderBackend not available (exception: " + t.getMessage() + ")");
                }

                // 2. Fall back to AndroidTextToSpeechBackend — Prism's TTS engine.
                A11yLogger.log(TAG, "ensureInitialized: trying AndroidTextToSpeechBackend...");
                try {
                    AndroidTextToSpeechBackend ttsBackend = new AndroidTextToSpeechBackend();
                    Outcome<Unit, BackendError> ttsResult = ttsBackend.initialize();
                    if (ttsResult != null && ttsResult.errorOrNull() == null) {
                        backend = ttsBackend;
                        initialized = true;
                        A11yLogger.log(TAG, "ensureInitialized: AndroidTextToSpeechBackend OK");
                        return;
                    }
                    BackendError ttsErr = ttsResult != null ? ttsResult.errorOrNull() : null;
                    A11yLogger.warn(TAG, "ensureInitialized: AndroidTextToSpeechBackend unavailable: " + ttsErr);
                } catch (Throwable t) {
                    A11yLogger.warn(TAG, "ensureInitialized: AndroidTextToSpeechBackend exception: " + t.getMessage());
                }

                A11yLogger.warn(TAG, "ensureInitialized: NO PRISM backend available — speech will be skipped");
            } catch (Throwable t) {
                A11yLogger.error(TAG, "ensureInitialized failed", t);
            }
        }
    }

    @Override
    public void speak(String text) {
        if (text == null || text.isEmpty()) return;
        ensureInitialized();
        if (backend == null) {
            A11yLogger.warn(TAG, "speak: no backend, skipping: \"" + text + "\"");
            return;
        }
        try {
            ByteBuffer buf = ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
            Outcome<Unit, BackendError> r = backend.speak(buf, true);
            if (r != null && r.errorOrNull() != null) {
                A11yLogger.warn(TAG, "speak returned " + r.errorOrNull() + " for: " + text);
            }
        } catch (Throwable t) {
            A11yLogger.error(TAG, "speak failed", t);
        }
    }

    /** Stop any in-progress speech. */
    public void stop() {
        if (backend == null) return;
        try {
            Outcome<Unit, BackendError> r = backend.stop();
            if (r != null && r.errorOrNull() != null) {
                A11yLogger.warn(TAG, "stop() returned " + r.errorOrNull());
            }
        } catch (Throwable ignored) {}
    }

    public void shutdown() {
        if (backend == null) return;
        try {
            // TextToSpeechBackend subclasses may have a close() method;
            // try it via reflection, or just null out.
            java.lang.reflect.Method m = backend.getClass().getMethod("close");
            m.invoke(backend);
        } catch (Throwable ignored) {}
        backend = null;
        initialized = false;
    }
}
