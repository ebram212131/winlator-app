package com.winlator.accessibility;

import android.content.Context;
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
            if (am == null || !am.isEnabled()) return false;
            if (am.isTouchExplorationEnabled()) return true;
            List<AccessibilityServiceInfo> services =
                am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_SPOKEN);
            return services != null && !services.isEmpty();
        } catch (Throwable t) {
            Log.w(TAG, "isScreenReaderActive() check failed", t);
            return false;
        }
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

        // AUTO backend: if a screen reader (TalkBack) is running and we
        // have an attached View, route the announcement through Android's
        // accessibility layer so TalkBack speaks it. This is the "use
        // TalkBack if TalkBack is on" half of the auto-selection policy.
        // No parallel TTS — TalkBack owns the speech output.
        //
        // View.announceForAccessibility MUST be called on the UI thread.
        // speak() may be called from the accessibility supervisor's accept
        // thread, so we post to the View's UI thread via view.post().
        if (announcementView != null && isScreenReaderActive()) {
            try {
                announcementView.post(() -> {
                    try {
                        announcementView.announceForAccessibility(text);
                    } catch (Throwable t) {
                        Log.w(TAG, "announceForAccessibility failed, falling back to Prism TTS", t);
                        speakViaPrism(text);
                    }
                });
                return;
            } catch (Throwable t) {
                Log.w(TAG, "post announceForAccessibility failed, falling back to Prism TTS", t);
                // fall through to the TTS path
            }
        }

        // Otherwise (no screen reader, or no View, or announce failed):
        // speak via Prism's AndroidTextToSpeechBackend — the "Android TTS"
        // half of the auto-selection policy.
        speakViaPrism(text);
    }

    private void speakViaPrism(String text) {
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
