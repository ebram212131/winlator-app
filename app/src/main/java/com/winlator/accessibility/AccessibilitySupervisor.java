package com.winlator.accessibility;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * AccessibilitySupervisor — Java side of the Wine accessibility bridge
 * inside a Winlator container.
 *
 * Architecture (v11.16+, mirrored after Orca / AT-SPI, socket direction
 * FIXED — this is the "C server, Java client" split):
 *
 *   • The C supervisor (wine-a11y-sock, launched by
 *     GuestProgramLauncherComponent) IS THE SOCKET SERVER. It binds an
 *     AF_UNIX filesystem socket at {@link #socketPath(String)} — directly
 *     under the container root, so the path is identical for both sides —
 *     and spawns the Wine agents over stdio pipes IMMEDIATELY after bind
 *     (race-free by construction: agents exist before any client connects).
 *
 *   • THIS class is the socket CLIENT — the screen-reader side, like Orca
 *     connecting to the accessibility bus. Android's public LocalSocket API
 *     can connect to a FILESYSTEM-namespace socket but cannot serve one
 *     (LocalServerSocket(String) binds the ABSTRACT namespace, which was the
 *     root cause of the "connect: No such file or directory" failure loop in
 *     v11.15 and earlier — the C binary waited 30 seconds for a filesystem
 *     socket that never existed and exited before ever spawning bridge.exe).
 *
 *   • The client connect loop is EVENT-DRIVEN with NO fixed timeout: it
 *     retries every 250 ms until the C server's socket appears or the
 *     supervisor is stopped, and it reconnects automatically whenever the
 *     bridge (container) restarts.
 *
 *   • The host side speaks the events through the OFFICIAL Prism Android
 *     bindings (see {@link PrismSpeechSink}) — no custom bindings are
 *     written.
 *
 *   • Every utterance is spoken with interrupt=true so a new event cancels
 *     any in-progress speech (speech-dispatcher "important priority" style).
 *
 * Protocol (simple line-based JSON over the Unix socket):
 *   from the agents (relayed verbatim by wine-a11y-sock to this client):
 *               {"type":"event","event":"focus","node":{"name":"OK","role":43,...}}
 *               {"type":"event","event":"foreground","node":{"name":"Notepad",...}}
 *               {"type":"event","event":"valueChange","node":{"name":"Volume","value":"50",...}}
 *               {"id":7,"ok":true,"node":{...}}        (request response)
 *               {"id":8,"ok":true,"agents":[{"bitness":64,"pid":123}]}
 */
public final class AccessibilitySupervisor {
    public static final String TAG = "AccessibilitySupervisor";

    /** Environment variable exposed to the guest: 1 = enabled. */
    public static final String ENV_ACCESSIBILITY_ENABLED = "WINE_A11Y_SUPERVISOR";
    /** Env var pointing at the orca-wine-bridge extension path inside the guest. */
    public static final String ENV_ORCA_BRIDGE_PATH = "ORCA_WINE_BRIDGE_PATH";
    /** Env var giving the Unix socket path the bridge serves. */
    public static final String ENV_A11Y_SOCKET_PATH = "WINE_A11Y_SOCKET_PATH";

    /** Socket filename inside the container root (relative). */
    public static final String SOCKET_NAME = "a11y-supervisor.sock";

    /** Delay between connect attempts (event-driven retry, no fixed timeout). */
    private static final long CONNECT_RETRY_MS = 250;

    /** v11.19 keeper loop (user request: "حلقه نگهدارنده"): the client pings
     * the C supervisor over the socket every KEEPALIVE_INTERVAL_MS; if no
     * pong arrives within KEEPALIVE_LIVENESS_MS the link is considered dead
     * and is rebuilt (close → event-driven reconnect). These are LINK
     * LIVENESS budgets, not startup waits — the connect loop still retries
     * with NO fixed timeout. */
    private static final long KEEPALIVE_INTERVAL_MS = 5000;
    private static final long KEEPALIVE_LIVENESS_MS = 15000;

    private static AccessibilitySupervisor instance;
    private static final Object lock = new Object();

    private volatile LocalSocket socket;
    private Thread connectThread;
    private Thread keepaliveThread;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile boolean connected = false;
    private String currentSocketPath;

    /** v11.19 — the session (activity) that owns the client loop. start()
     * from a NEWER owner replaces the loop; stop() from an OLDER owner is
     * IGNORED, so a dying activity can never tear down the new session's
     * accessibility client (the restart-overlap bug behind the
     * "connects, then drops, over and over" report). */
    private volatile Object owner;

    /** v11.19 — last pong (or connect) time, ms; drives the keeper loop. */
    private volatile long lastPongMs;
    private long pingId = 0;

    public interface SpeechSink {
        /** Called when a11y events arrive and we want to speak them via Prism. */
        void speak(String text);
    }

    /**
     * v11.18 — listener for LOUD a11y launch failures. The host activity
     * registers an implementation that shows a clear dialog to the user
     * (the user explicitly ticked the accessibility switch, so a silent
     * session without accessibility is NOT acceptable).
     */
    public interface LaunchFailureListener {
        void onA11yLaunchFailure(String reason);
    }

    private SpeechSink speechSink;
    private volatile LaunchFailureListener launchFailureListener;
    /** Failure speech queued until the speech sink is ready (Prism init runs
     * in a background thread and can finish AFTER the failure happened). */
    private volatile String pendingFailureSpeech;

    public static AccessibilitySupervisor getInstance() {
        synchronized (lock) {
            if (instance == null) instance = new AccessibilitySupervisor();
            return instance;
        }
    }

    public void setSpeechSink(SpeechSink sink) {
        this.speechSink = sink;
        // v11.18 — if the a11y stack failed BEFORE the speech sink was ready,
        // speak the queued failure announcement now: the user must hear that
        // accessibility is not running (they enabled it explicitly).
        String pending = pendingFailureSpeech;
        if (sink != null && pending != null) {
            pendingFailureSpeech = null;
            try {
                A11yLogger.log(TAG, "speaking queued a11y launch failure announcement");
                sink.speak(pending);
            } catch (Throwable t) {
                A11yLogger.error(TAG, "queued failure speak failed", t);
            }
        }
    }

    /** Register the host-side listener that surfaces the failure to the user. */
    public void setLaunchFailureListener(LaunchFailureListener listener) {
        this.launchFailureListener = listener;
    }

    /**
     * v11.18 — report an a11y launch failure LOUDLY:
     * 1. fire the host listener (XServerDisplayActivity shows a dialog on the
     *    UI thread), and
     * 2. queue the spoken announcement — spoken immediately if the speech
     *    sink already exists, otherwise as soon as setSpeechSink() provides
     *    one (Prism init may still be running).
     */
    public void notifyLaunchFailure(String reason, String spokenText) {
        A11yLogger.warn(TAG, "a11y LAUNCH FAILURE: " + reason);
        pendingFailureSpeech = (spokenText != null ? spokenText : "Accessibility failed to start.");
        LaunchFailureListener l = launchFailureListener;
        if (l != null) {
            try {
                l.onA11yLaunchFailure(reason);
            } catch (Throwable t) {
                A11yLogger.error(TAG, "launch failure listener threw", t);
            }
        } else {
            A11yLogger.warn(TAG, "no launch failure listener registered — failure only logged/spoken");
        }
        SpeechSink s = speechSink;
        if (s != null) {
            String text = pendingFailureSpeech;
            pendingFailureSpeech = null;
            try {
                s.speak(text);
            } catch (Throwable t) {
                A11yLogger.error(TAG, "failure speak failed", t);
            }
        }
    }

    /**
     * Compute the absolute socket path for a given container root.
     * The C supervisor binds the socket directly under the container root
     * directory; the file is therefore visible to this app (the app's own
     * files dir) at exactly this path.
     */
    public static String socketPath(String containerRootPath) {
        return containerRootPath + "/" + SOCKET_NAME;
    }

    /**
     * Start the Java client side: remember the socket path the C supervisor
     * will bind and start the event-driven connect loop. It does NOT create
     * or delete the socket file — the file belongs to wine-a11y-sock
     * (server), and the client simply waits for it to appear.
     *
     * Safe to call at any point relative to container startup: the loop
     * retries until the bridge's socket exists.
     *
     * @param containerRootPath absolute path to the container's root
     *                          directory on the host filesystem.
     */
    public void start(String containerRootPath) {
        start(containerRootPath, null);
    }

    /**
     * Start (or take over) the Java client side for the given owner session.
     * v11.19 — owner-token lifecycle:
     *   • same owner + same path + already running → no-op;
     *   • a DIFFERENT owner or a different container root replaces the old
     *     loop (the old code kept the previous session's loop and socket
     *     path silently, which left sessions talking to the wrong socket);
     *   • the keeper (keepalive) thread is (re)started with the loop.
     */
    public void start(String containerRootPath, Object ownerToken) {
        synchronized (lock) {
            if (running.get()
                    && owner != null && owner == ownerToken
                    && currentSocketPath != null && containerRootPath != null
                    && currentSocketPath.equals(socketPath(containerRootPath))) {
                A11yLogger.log(TAG, "start: already running for this owner on " + currentSocketPath);
                return;
            }
            if (running.get()) {
                A11yLogger.log(TAG, "start: replacing existing client loop (owner/path changed)");
                stopInternal("start: owner/path change");
            }
            owner = ownerToken;
            currentSocketPath = socketPath(containerRootPath);
            running.set(true);
            A11yLogger.log(TAG, "start: Java client side up; will connect to the C server socket at "
                    + currentSocketPath + " (event-driven retry, no fixed timeout)");
            connectThread = new Thread(this::connectLoop, "a11y-bridge-connect");
            connectThread.setDaemon(true);
            connectThread.start();
            keepaliveThread = new Thread(this::keepaliveLoop, "a11y-bridge-keepalive");
            keepaliveThread.setDaemon(true);
            keepaliveThread.start();
        }
    }

    /** Stop the supervisor and close everything (unowned — full stop). */
    public void stop() {
        stop(null);
    }

    /**
     * v11.19 — owner-guarded stop: only the CURRENT owner may stop the
     * client. A destroyed-but-superseded activity therefore cannot kill the
     * accessibility client of the session that replaced it.
     */
    public void stop(Object ownerToken) {
        synchronized (lock) {
            if (ownerToken != null && owner != null && ownerToken != owner) {
                A11yLogger.log(TAG, "stop: IGNORED — " + ownerToken.getClass().getSimpleName()
                        + " is not the current owner; the newer session keeps its accessibility client");
                return;
            }
            owner = null;
            if (running.get()) stopInternal("stop");
        }
    }

    private void stopInternal(String why) {
        running.set(false);
        connected = false;
        Thread t = connectThread;
        connectThread = null;
        if (t != null) t.interrupt();
        Thread k = keepaliveThread;
        keepaliveThread = null;
        if (k != null) k.interrupt();
        closeSocket();
        if (speechSink instanceof PrismSpeechSink) {
            try { ((PrismSpeechSink) speechSink).stop(); } catch (Throwable ignored) {}
        }
        A11yLogger.log(TAG, "supervisor client stopped" + (why != null ? " (" + why + ")" : ""));
        Log.i(TAG, "Supervisor stopped");
    }

    public boolean isRunning() { return running.get(); }

    public boolean isConnected() { return connected; }

    public String getSocketPath() { return currentSocketPath; }

    private void closeSocket() {
        LocalSocket s = socket;
        socket = null;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) {}
        }
    }

    /** Event-driven connect loop — retries with no fixed timeout until the
     * C server's socket appears, the supervisor stops, or the thread is
     * interrupted. On success hands the connection to the reader. */
    private void connectLoop() {
        A11yLogger.log(TAG, "connectLoop: waiting for wine-a11y-sock server socket at " + currentSocketPath);
        while (running.get()) {
            LocalSocket s = new LocalSocket();
            try {
                s.connect(new LocalSocketAddress(currentSocketPath,
                        LocalSocketAddress.Namespace.FILESYSTEM));
            } catch (IOException e) {
                // Server not up yet (ENOENT / ECONNREFUSED) or transient
                // failure — close and retry. Never gives up while running:
                // the bridge may start later or restart with the container.
                try { s.close(); } catch (IOException ignored) {}
                if (!running.get()) return;
                try {
                    Thread.sleep(CONNECT_RETRY_MS);
                } catch (InterruptedException ie) {
                    return;
                }
                continue;
            }
            if (!running.get()) {
                try { s.close(); } catch (IOException ignored) {}
                return;
            }
            socket = s;
            connected = true;
            lastPongMs = System.currentTimeMillis();
            try {
                readLoop(s);
            } finally {
                connected = false;
                closeSocket();
            }
            if (!running.get()) return;
            // Bridge connection dropped (agent server exited with its
            // container) — keep the loop alive so a restarted container's
            // fresh C server is picked up immediately.
            A11yLogger.log(TAG, "connectLoop: connection dropped; retrying");
        }
        A11yLogger.log(TAG, "connectLoop: exiting (running=false)");
    }

    /**
     * v11.19 keeper loop for the client link. Pings the C supervisor every
     * KEEPALIVE_INTERVAL_MS (the supervisor answers pongs itself, without
     * fanning out to the Wine agents). When pongs stop arriving for
     * KEEPALIVE_LIVENESS_MS — or a ping write fails — the link is closed so
     * the connect loop rebuilds it: a half-dead connection can no longer sit
     * silently "connected" while nothing flows.
     */
    private void keepaliveLoop() {
        A11yLogger.log(TAG, "keepalive: keeper loop running (ping every " + KEEPALIVE_INTERVAL_MS
                + "ms, liveness budget " + KEEPALIVE_LIVENESS_MS + "ms)");
        while (running.get()) {
            try {
                Thread.sleep(KEEPALIVE_INTERVAL_MS);
            } catch (InterruptedException ie) {
                return;
            }
            if (!running.get() || !connected) {
                // Disconnected: keep the liveness clock pinned so the budget
                // is not falsely consumed while the connect loop retries.
                lastPongMs = System.currentTimeMillis();
                continue;
            }
            LocalSocket s = socket;
            if (s == null) {
                lastPongMs = System.currentTimeMillis();
                continue;
            }
            long now = System.currentTimeMillis();
            if (now - lastPongMs > KEEPALIVE_LIVENESS_MS) {
                A11yLogger.warn(TAG, "keepalive: no pong for " + (now - lastPongMs)
                        + "ms — link considered dead, rebuilding it");
                connected = false;
                closeSocket();
                lastPongMs = System.currentTimeMillis();
                continue;
            }
            long id = ++pingId;
            try {
                java.io.OutputStream os = s.getOutputStream();
                os.write(("{\"id\":" + id + ",\"cmd\":\"ping\"}\n").getBytes(StandardCharsets.UTF_8));
                os.flush();
            } catch (IOException e) {
                A11yLogger.warn(TAG, "keepalive: ping write failed (" + e.getMessage() + ") — rebuilding link");
                connected = false;
                closeSocket();
                lastPongMs = System.currentTimeMillis();
            }
        }
        A11yLogger.log(TAG, "keepalive: exiting (running=false)");
    }

    /** Read JSON lines from the C supervisor until EOF/error. */
    private void readLoop(LocalSocket s) {
        A11yLogger.log(TAG, "readLoop: CONNECTED to wine-a11y-sock server at " + currentSocketPath
                + " — bridge agents are served; speaking welcome");
        lastPongMs = System.currentTimeMillis();
        try {
            speak("Accessibility bridge connected.");
        } catch (Throwable t) {
            A11yLogger.error(TAG, "welcome speak failed", t);
        }
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while (running.get() && (line = br.readLine()) != null) {
                processMessage(line);
            }
        } catch (IOException e) {
            A11yLogger.warn(TAG, "readLoop: read failed: " + e.getMessage());
        }
        A11yLogger.log(TAG, "readLoop: bridge connection closed");
    }

    private void processMessage(String line) {
        A11yLogger.log(TAG, "processMessage: RAW LINE from agent: " + line);
        // v11.19 keeper loop — pong responses refresh the liveness clock and
        // are not spoken.
        if (line != null && line.contains("\"pong\"")) {
            lastPongMs = System.currentTimeMillis();
            return;
        }
        String type = extractJsonField(line, "type");
        String event = extractJsonField(line, "event");
        String name  = extractJsonField(line, "name");
        String value = extractJsonField(line, "value");
        String role  = extractJsonField(line, "role");
        String description = extractJsonField(line, "description");

        if (event == null) {
            // Responses ({"id":...,"ok":true,...}) and heartbeats carry no
            // "event" — nothing to speak.
            A11yLogger.log(TAG, "processMessage: no 'event' field, skipping (type=" + type + ")");
            return;
        }

        A11yLogger.log(TAG, "processMessage: event=" + event + " name=" + name + " role=" + role + " value=" + value);

        switch (event) {
            case "focus":
            case "foreground":
                // Focus change or window came to foreground — speak the
                // element name (or description if name is empty).
                if (name != null && !name.isEmpty()) {
                    speakText(name);
                } else if (description != null && !description.isEmpty()) {
                    speakText(description);
                }
                break;
            case "valueChange":
                // Value changed — speak name + new value.
                if (name != null && !name.isEmpty()) {
                    String text = (value != null && !value.isEmpty()) ? (name + " " + value) : name;
                    speakText(text);
                }
                break;
            case "menuStart":
            case "menuEnd":
                // Menu events — speak the menu item name if present.
                if (name != null && !name.isEmpty()) {
                    speakText(name);
                }
                break;
            case "locationChange":
                // Too noisy — skip.
                break;
            case "agentsFailed":
                // v11.19 — the supervisor's keeper loop exhausted the respawn
                // budget for an agent (it keeps dying). Say so out loud; the
                // launcher component ALSO restarts the supervisor while its
                // relaunch budget allows.
                A11yLogger.warn(TAG, "processMessage: agentsFailed from supervisor");
                speakText("Accessibility agents stopped. Restarting them.");
                break;
            default:
                // Unknown event — speak the name if we have one, as a
                // best-effort catch-all.
                if (name != null && !name.isEmpty()) {
                    speakText(name);
                }
                break;
        }
    }

    /** Speak text via the speech sink, handling the no-sink case. */
    private void speakText(String text) {
        A11yLogger.log(TAG, "speakText: \"" + text + "\" sink=" + (speechSink != null ? "yes" : "no"));
        if (speechSink != null) {
            speechSink.speak(text);
        } else {
            speak(text);
        }
    }

    /** Speech goes to the host speech sink only — the Wine agents handle
     * in-app speech themselves (controllerSpeak), so nothing is written
     * back into the socket. */
    public void speak(String text) {
        if (speechSink != null) speechSink.speak(text);
    }

    /**
     * Cancel any in-progress speech — mirrors NVDA's {@code speech.cancelSpeech()}
     * which fires when the user presses Ctrl (alone) or any ordinary key.
     *
     * Calls {@link PrismSpeechSink#stop()} which flushes the TTS queue
     * (QUEUE_FLUSH) and stops any current utterance.
     */
    public void cancelSpeech() {
        if (!running.get()) return;
        if (speechSink instanceof PrismSpeechSink) {
            try { ((PrismSpeechSink) speechSink).stop(); }
            catch (Throwable ignored) {}
        }
    }

    /** Very small JSON field extractor; handles quoted strings. */
    private static String extractJsonField(String json, String field) {
        if (json == null || field == null) return null;
        int idx = json.indexOf("\"" + field + "\"");
        if (idx < 0) return null;
        int colon = json.indexOf(':', idx + field.length() + 2);
        if (colon < 0) return null;
        int start = colon + 1;
        while (start < json.length() && json.charAt(start) == ' ') start++;
        if (start >= json.length()) return null;
        if (json.charAt(start) == '"') {
            int end = start + 1;
            boolean escape = false;
            while (end < json.length()) {
                char c = json.charAt(end);
                if (escape) { escape = false; end++; continue; }
                if (c == '\\') { escape = true; end++; continue; }
                if (c == '"') break;
                end++;
            }
            if (end > start && end < json.length()) return json.substring(start + 1, end);
        }
        int end = start;
        while (end < json.length() && ",}] \n\r".indexOf(json.charAt(end)) < 0) end++;
        return json.substring(start, end);
    }
}
