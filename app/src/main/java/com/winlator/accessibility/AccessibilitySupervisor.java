package com.winlator.accessibility;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.util.Log;

import com.winlator.core.FileUtils;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * AccessibilitySupervisor — Unix-domain socket layer + supervisor for
 * the Wine accessibility agent inside a Winlator container.
 *
 * Architecture (mirrors AT-SPI / at-spi2-registryd on GNU/Linux, but
 * uses a Unix domain socket instead of a TCP port so no port is ever
 * occupied on the host):
 *
 *   • The supervisor binds an AF_UNIX socket at the path returned by
 *     {@link #socketPath(String)}. The path lives inside the
 *     container's root directory (which is bind-mounted into the
 *     guest's prootfs namespace), so the guest's orca-wine-bridge
 *     agent can connect to the same path it sees.
 *
 *   • The host side speaks the events through the OFFICIAL Prism
 *     Android bindings (see {@link PrismSpeechSink}) — no custom
 *     bindings are written.
 *
 *   • Every utterance is spoken with {@code interrupt=true} so a new
 *     event cancels any in-progress speech (speech-dispatcher
 *     "important priority" style), avoiding the stale-queue
 *     annoyance GNU/Linux users suffer from with speech-dispatcher.
 *
 * Protocol (simple line-based JSON over the Unix socket):
 *   from guest: {"event":"a11y-connected","pid":1234}
 *               {"event":"a11y-object-changed","role":"button","name":"OK"}
 *               {"event":"a11y-focus-changed","role":"menuitem","name":"File"}
 *               {"event":"a11y-exit"}
 *   from host:  {"cmd":"speak","text":"File menu item"}
 *               {"cmd":"ping"}
 *               {"cmd":"exit"}
 */
public final class AccessibilitySupervisor {
    public static final String TAG = "AccessibilitySupervisor";

    /** Environment variable exposed to the guest: 1 = enabled. */
    public static final String ENV_ACCESSIBILITY_ENABLED = "WINE_A11Y_SUPERVISOR";
    /** Env var pointing at the orca-wine-bridge extension path inside the guest. */
    public static final String ENV_ORCA_BRIDGE_PATH = "ORCA_WINE_BRIDGE_PATH";
    /** Env var giving the Unix socket path the guest should connect to. */
    public static final String ENV_A11Y_SOCKET_PATH = "WINE_A11Y_SOCKET_PATH";

    /** Socket filename inside the container root (relative). */
    public static final String SOCKET_NAME = "a11y-supervisor.sock";

    private static AccessibilitySupervisor instance;
    private static final Object lock = new Object();

    private LocalServerSocket serverSocket;
    private Thread acceptThread;
    private final List<LocalSocket> clients = new CopyOnWriteArrayList<>();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private String currentSocketPath;

    public interface SpeechSink {
        /** Called when a11y events arrive and we want to speak them via Prism. */
        void speak(String text);
    }

    private SpeechSink speechSink;

    public static AccessibilitySupervisor getInstance() {
        synchronized (lock) {
            if (instance == null) instance = new AccessibilitySupervisor();
            return instance;
        }
    }

    public void setSpeechSink(SpeechSink sink) {
        this.speechSink = sink;
    }

    /**
     * Compute the absolute socket path for a given container root.
     * The socket is placed directly under the container root directory
     * so that proot/bind-mount exposes it at the same path inside the
     * guest namespace.
     */
    public static String socketPath(String containerRootPath) {
        return containerRootPath + "/" + SOCKET_NAME;
    }

    /**
     * Start the supervisor on a Unix domain socket bound at
     * {@code socketPath}. No TCP port is used.
     *
     * @param containerRootPath absolute path to the container's root
     *                          directory on the host filesystem.
     */
    public void start(String containerRootPath) {
        if (running.getAndSet(true)) {
            Log.i(TAG, "Supervisor already running on " + currentSocketPath);
            return;
        }
        currentSocketPath = socketPath(containerRootPath);
        // Clean up any stale socket file from a previous run.
        File sockFile = new File(currentSocketPath);
        if (sockFile.exists()) FileUtils.delete(sockFile);
        File parent = sockFile.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();

        acceptThread = new Thread(() -> acceptLoop(currentSocketPath), "a11y-supervisor");
        acceptThread.setDaemon(true);
        acceptThread.start();
        Log.i(TAG, "Supervisor started on Unix socket " + currentSocketPath);

        // Give the user immediate audible feedback that accessibility is
        // enabled, even before any guest-side orca-wine-bridge agent has
        // had a chance to connect. This fixes the "I ticked the toggle but
        // nothing happened" UX: the user now hears confirmation the moment
        // the container starts. The speech goes through PrismSpeechSink,
        // which auto-routes to TalkBack if TalkBack is running, else to
        // Android TTS. Posted on the supervisor's start() thread, which is
        // the UI thread when called from XServerDisplayActivity.setupXEnvironment().
        try {
            speak("Accessibility enabled.");
        } catch (Throwable t) {
            Log.w(TAG, "Welcome speak failed", t);
        }
    }

    /** Backward-compatible start() — only call after {@link #start(String)}. */
    public void start() {
        if (currentSocketPath == null) {
            Log.w(TAG, "start() called without a container root; using cache dir fallback");
            File cache = new File("/data/data/com.winlator/cache");
            start(cache.getAbsolutePath());
        }
    }

    /** Stop the supervisor and close all sockets. */
    public void stop() {
        if (!running.getAndSet(false)) return;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {}
        for (LocalSocket s : clients) {
            try { s.close(); } catch (IOException ignored) {}
        }
        clients.clear();
        if (acceptThread != null) acceptThread.interrupt();
        if (currentSocketPath != null) {
            File f = new File(currentSocketPath);
            if (f.exists()) FileUtils.delete(f);
        }
        if (speechSink instanceof PrismSpeechSink) {
            try { ((PrismSpeechSink) speechSink).stop(); } catch (Throwable ignored) {}
        }
        Log.i(TAG, "Supervisor stopped");
    }

    public boolean isRunning() { return running.get(); }

    public String getSocketPath() { return currentSocketPath; }

    /** Send a "speak" command to every connected bridge. */
    public void speak(String text) {
        for (LocalSocket s : clients) {
            try {
                OutputStream os = s.getOutputStream();
                os.write(("{'cmd':'speak','text':'" + escape(text) + "'}\n").getBytes(StandardCharsets.UTF_8));
                os.flush();
            } catch (IOException ignored) {}
        }
        // Always also speak on the host side with interrupt=true
        // so the user hears the most recent event immediately and
        // any stale queued speech is cancelled.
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

    /** Tell the bridges to shut down gracefully. */
    public void requestExit() {
        for (LocalSocket s : clients) {
            try {
                OutputStream os = s.getOutputStream();
                os.write("{'cmd':'exit'}\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
            } catch (IOException ignored) {}
        }
    }

    private void acceptLoop(String path) {
        try {
            // Abstract namespace is avoided: we use a filesystem path so
            // the same path works inside the proot-bound guest namespace.
            serverSocket = new LocalServerSocket(path);
        } catch (IOException e) {
            Log.e(TAG, "Cannot bind Unix socket at " + path, e);
            running.set(false);
            return;
        }

        while (running.get()) {
            try {
                LocalSocket client = serverSocket.accept();
                clients.add(client);
                Log.i(TAG, "Bridge connected: " + client.getFileDescriptor());
                handleClient(client);
            } catch (IOException e) {
                if (running.get()) Log.w(TAG, "accept() failed: " + e.getMessage());
            }
        }
    }

    private void handleClient(LocalSocket client) {
        Thread reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while (running.get() && (line = br.readLine()) != null) {
                    processMessage(line);
                }
            } catch (IOException ignored) {}
            finally {
                clients.remove(client);
                try { client.close(); } catch (IOException ignored) {}
                Log.i(TAG, "Bridge disconnected");
            }
        }, "a11y-bridge-reader");
        reader.setDaemon(true);
        reader.start();
    }

    private void processMessage(String line) {
        // Minimal JSON-ish parsing (avoid pulling a JSON lib just for this).
        String event = extractJsonField(line, "event");
        String role  = extractJsonField(line, "role");
        String name  = extractJsonField(line, "name");

        if (event == null) return;
        switch (event) {
            case "a11y-connected":
                Log.i(TAG, "Accessibility agent connected");
                // Speak with interrupt=true (handled by PrismSpeechSink).
                speak("Accessibility bridge connected.");
                break;
            case "a11y-object-changed":
            case "a11y-focus-changed":
                if (name != null && !name.isEmpty()) {
                    Log.d(TAG, event + " role=" + role + " name=" + name);
                    String text = (role != null && !role.isEmpty()) ? (role + " " + name) : name;
                    // speechSink.speak() in PrismSpeechSink always uses
                    // interrupt=true so the latest focused object is
                    // announced immediately, cancelling stale speech.
                    if (speechSink != null) speechSink.speak(text);
                    else speak(text);
                }
                break;
            case "a11y-exit":
                Log.i(TAG, "Accessibility agent exiting");
                break;
            default:
                Log.d(TAG, "Unknown event: " + line);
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

    private static String escape(String text) {
        return text == null ? "" : text.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "\\n");
    }
}
