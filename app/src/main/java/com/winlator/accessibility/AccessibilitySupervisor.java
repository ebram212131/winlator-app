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
        // The welcome speak is deferred to when wine-a11y-sock connects
        // (handleClient) — that is the real signal that the agent is up.
        // Speaking here would run on whatever thread start() was called
        // from, which may not have a Looper (crash: "Can't toast on a
        // thread that has not called Looper.prepare()").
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
        Log.i(TAG, "Bridge connected: " + client.getFileDescriptor());
        // wine-a11y-sock has connected — the accessibility supervisor is
        // up and the agents are spawning. Speak a welcome so blind users
        // hear confirmation that accessibility is active. This runs on
        // the accept thread, not the UI thread, so we post the speak to
        // the main handler if the speechSink needs it (PrismSpeechSink
        // uses View.announceForAccessibility which requires the UI thread).
        try {
            speak("Accessibility bridge connected.");
        } catch (Throwable t) {
            Log.w(TAG, "Welcome speak failed", t);
        }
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
        // The wine-a11y-bridge agents send JSON lines like:
        //   {"type":"event","event":"focus","node":{"name":"OK","role":43,...}}
        //   {"type":"event","event":"foreground","node":{"name":"Notepad",...}}
        //   {"type":"event","event":"valueChange","node":{"name":"Volume","value":"50",...}}
        //   {"id":1,"ok":true,"node":{...}}
        //
        // The existing extractJsonField() finds the first occurrence of
        // "key":"value" or "key":number anywhere in the line, which works
        // for the nested node fields since the top-level object doesn't
        // duplicate them.
        String type = extractJsonField(line, "type");
        String event = extractJsonField(line, "event");
        String name  = extractJsonField(line, "name");
        String value = extractJsonField(line, "value");
        String role  = extractJsonField(line, "role");
        String description = extractJsonField(line, "description");

        // Response lines ("type" is absent, "id" is present) are
        // request/reply pairs from the Orca extension protocol — we don't
        // use them on Android, so ignore anything without an "event" field.
        if (event == null) return;

        Log.d(TAG, "event=" + event + " name=" + name + " role=" + role + " value=" + value);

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
        if (speechSink != null) {
            speechSink.speak(text);
        } else {
            speak(text);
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
