package com.winlator.accessibility;

import android.content.Context;
import android.speech.tts.TextToSpeech;
import android.util.Log;
import android.view.View;
import android.view.accessibility.AccessibilityManager;
import android.accessibilityservice.AccessibilityServiceInfo;

import com.github.ethindp.prism.AndroidTextToSpeechBackend;
import com.github.ethindp.prism.BackendError;
import com.github.ethindp.prism.PrismContext;
import com.github.ethindp.prism.Unit;
import com.snapchat.djinni.Outcome;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

/**
 * PrismSpeechSink — host-side speech output for the accessibility
 * supervisor, using the OFFICIAL Prism Android bindings
 * (com.github.ethindp.prism.*) shipped in the prism-release.aar
 * from https://github.com/ethindp/prism/releases.
 *
 * <p><b>Auto backend selection (mirrors Prism's "pick the best backend
 * available on the system: the user's screen reader if one is running,
 * or a speech engine otherwise" design — see the PRISM README):</b>
 * <ul>
 *   <li>If TalkBack (or any spoken-feedback accessibility service) is
 *       running AND a View is available, the utterance is routed through
 *       {@link View#announceForAccessibility(CharSequence)}. TalkBack then
 *       speaks it, exactly as it would for any other accessibility
 *       announcement — no double-speech, no TTS-on-top-of-screen-reader.</li>
 *   <li>Otherwise, the utterance is spoken via Prism's official
 *       {@link AndroidTextToSpeechBackend} (plain Android TTS).</li>
 * </ul>
 *
 * <p>Every TTS call passes {@code interrupt=true} so that new utterances
 * interrupt any in-progress speech — mirroring how speech-dispatcher
 * handles "important" priority messages, so the user is not bombarded
 * with stale queued speech (a common complaint with speech-dispatcher
 * on GNU/Linux desktops).
 */
public final class PrismSpeechSink implements AccessibilitySupervisor.SpeechSink {
    public static final String TAG = "PrismSpeechSink";

    private final Context context;
    /**
     * Optional View used to route announcements to TalkBack via
     * {@link View#announceForAccessibility(CharSequence)}. May be null,
     * in which case only the Prism TTS backend is used.
     */
    private final View announcementView;
    private AndroidTextToSpeechBackend backend;
    private volatile boolean initialized = false;
    private final Object initLock = new Object();
    // Fallback: Android's built-in TextToSpeech (used when Prism backend is
    // unavailable — e.g. BACKEND_NOT_AVAILABLE).
    private TextToSpeech fallbackTts;
    private volatile boolean fallbackReady = false;

    /** Backward-compatible constructor (no View — TalkBack auto-routing disabled). */
    public PrismSpeechSink(Context context) {
        this(context, null);
    }

    /**
     * Construct with a View whose window will receive
     * {@code announceForAccessibility} calls when TalkBack is active.
     * Pass the activity's decor view (or any attached view) so TalkBack
     * speaks the announcement through the active accessibility layer
     * instead of through a parallel TTS engine.
     */
    public PrismSpeechSink(Context context, View announcementView) {
        this.context = context.getApplicationContext();
        this.announcementView = announcementView;
        ensureInitialized();
    }

    /**
     * Returns true if a spoken-feedback screen reader (e.g. TalkBack) is
     * currently enabled and running. We check both
     * {@link AccessibilityManager#isEnabled()} (any a11y service) and
     * either {@link AccessibilityManager#isTouchExplorationEnabled()}
     * (strong signal that TalkBack is the active explorer) or the
     * presence of at least one service with FEEDBACK_SPOKEN in the
     * enabled-services list.
     */
    private boolean isScreenReaderActive() {
        try {
            AccessibilityManager am = (AccessibilityManager) context.getSystemService(Context.ACCESSIBILITY_SERVICE);
            if (am == null || !am.isEnabled()) {
                A11yLogger.log(TAG, "isScreenReaderActive: am=null or not enabled -> false");
                return false;
            }
            if (am.isTouchExplorationEnabled()) {
                A11yLogger.log(TAG, "isScreenReaderActive: touchExploration=true -> TalkBack is ON");
                return true;
            }
            List<AccessibilityServiceInfo> services =
                am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_SPOKEN);
            boolean hasSpoken = services != null && !services.isEmpty();
            A11yLogger.log(TAG, "isScreenReaderActive: spokenServices=" + (services != null ? services.size() : 0) + " -> " + hasSpoken);
            return hasSpoken;
        } catch (Throwable t) {
            A11yLogger.error(TAG, "isScreenReaderActive check failed", t);
            return false;
        }
    }

    private void ensureInitialized() {
        if (initialized) return;
        synchronized (initLock) {
            if (initialized) return;
            A11yLogger.log(TAG, "ensureInitialized: starting Prism backend init");
            try {
                try {
                    PrismContext.get();
                } catch (IllegalStateException ise) {
                    A11yLogger.log(TAG, "ensureInitialized: PrismContext not set, setting now");
                    PrismContext.set(context);
                }
                AndroidTextToSpeechBackend b = new AndroidTextToSpeechBackend();
                Outcome<Unit, BackendError> result = b.initialize();
                if (result != null && result.errorOrNull() == null) {
                    backend = b;
                    initialized = true;
                    A11yLogger.log(TAG, "ensureInitialized: Prism AndroidTextToSpeechBackend initialized OK");
                } else {
                    BackendError err = result != null ? result.errorOrNull() : null;
                    A11yLogger.warn(TAG, "ensureInitialized: Prism initialize() failed: " + err);
                    try { b.close(); } catch (Throwable ignored) {}
                }
            } catch (Throwable t) {
                A11yLogger.error(TAG, "ensureInitialized: Prism unavailable on this device", t);
            }
        }
    }

    @Override
    public void speak(String text) {
        if (text == null || text.isEmpty()) return;
        boolean screenReader = isScreenReaderActive();
        A11yLogger.log(TAG, "speak: \"" + text + "\" screenReader=" + screenReader + " view=" + (announcementView != null ? "yes" : "no"));
        // If a screen reader (TalkBack) is running and we have an attached
        // View, route the announcement through Android's accessibility layer.
        // View.announceForAccessibility MUST be called on the UI thread.
        if (announcementView != null && screenReader) {
            try {
                announcementView.post(() -> {
                    try {
                        A11yLogger.log(TAG, "speak: calling announceForAccessibility on UI thread");
                        announcementView.announceForAccessibility(text);
                    } catch (Throwable t) {
                        A11yLogger.error(TAG, "announceForAccessibility failed, falling back to Prism TTS", t);
                        speakViaPrism(text);
                    }
                });
                return;
            } catch (Throwable t) {
                A11yLogger.error(TAG, "post announceForAccessibility failed, falling back to Prism TTS", t);
            }
        }
        // Otherwise speak via Prism's AndroidTextToSpeechBackend.
        A11yLogger.log(TAG, "speak: using Prism AndroidTextToSpeechBackend");
        speakViaPrism(text);
    }

    private void speakViaPrism(String text) {
        ensureInitialized();
        if (backend == null) {
            A11yLogger.log(TAG, "speakViaPrism: backend null, using Android TTS fallback");
            speakViaFallbackTts(text);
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
        if (backend != null) {
            try {
                Outcome<Unit, BackendError> r = backend.stop();
                if (r != null && r.errorOrNull() != null) {
                    Log.w(TAG, "stop() returned " + r.errorOrNull());
                }
            } catch (Throwable ignored) {}
        }
        if (fallbackTts != null && fallbackReady) {
            try { fallbackTts.stop(); } catch (Throwable ignored) {}
        }
    }

    public void shutdown() {
        if (backend != null) {
            try { backend.close(); } catch (Throwable ignored) {}
            backend = null;
            initialized = false;
        }
        if (fallbackTts != null) {
            try { fallbackTts.shutdown(); } catch (Throwable ignored) {}
            fallbackTts = null;
            fallbackReady = false;
        }
    }

    private void ensureFallbackTts() {
        if (fallbackReady || fallbackTts != null) return;
        try {
            A11yLogger.log(TAG, "ensureFallbackTts: initializing Android TextToSpeech");
            fallbackTts = new TextToSpeech(context, status -> {
                A11yLogger.log(TAG, "ensureFallbackTts: init status=" + status);
                if (status == TextToSpeech.SUCCESS) {
                    int r = fallbackTts.setLanguage(Locale.US);
                    A11yLogger.log(TAG, "ensureFallbackTts: setLanguage=" + r);
                    fallbackReady = true;
                }
            });
        } catch (Throwable t) {
            A11yLogger.error(TAG, "ensureFallbackTts failed", t);
        }
    }

    private void speakViaFallbackTts(String text) {
        if (!fallbackReady) ensureFallbackTts();
        if (fallbackTts == null || !fallbackReady) {
            A11yLogger.warn(TAG, "speakViaFallbackTts: TTS not ready, skipping: " + text);
            return;
        }
        try {
            fallbackTts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "a11y_" + System.currentTimeMillis());
        } catch (Throwable t) {
            A11yLogger.error(TAG, "speakViaFallbackTts failed", t);
        }
    }
}
