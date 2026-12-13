package com.winlator.accessibility;

import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * AccessibilitySupervisor — Socket layer + supervisor for the Wine
 * accessibility agent inside a Winlator container.
 *
 * The idea mirrors what is done in GNU/Linux with AT-SPI / at-spi2-registryd:
 *   • The container guest (Wine + orca-wine-bridge) connects to a
 *     TCP socket on 127.0.0.1:17771.
 *   • The supervisor keeps the agent alive, routes protocol messages
 *     between the bridge and the host-side Android Accessibility service.
 *   • The host uses the official Prism library (github.com/ethindp/prism)
 *     aar for speech output — no keyboard extensions needed on Android.
 *
 * Protocol (simple line-based JSON over TCP 127.0.0.1:17771):
 *   from guest: {"event":"a11y-connected","pid":1234}
 *               {"event":"a11y-object-changed","role":"button","name":"OK"}
 *               {"event":"a11y-focus-changed","role":"menuitem","name":"File"}
 *               {"event":"a11y-exit"}
 *   from host:  {"cmd":"speak","text":"File menu item"}
 *               {"cmd":"ping"}
 *               {"cmd":"exit"}
 *
 * No keyboard extension is installed on Android — Prism handles speech
 * only, all UI events come from the container via the bridge.
 */
public final class AccessibilitySupervisor {
    public static final String TAG = "AccessibilitySupervisor";
    /** TCP port the supervisor listens on inside the container namespace. */
    public static final int SUPERVISOR_PORT = 17771;
    /** Environment variable exposed to the guest. */
    public static final String ENV_ACCESSIBILITY_ENABLED = "WINE_A11Y_SUPERVISOR";
    /** Env var pointing at the orca-wine-bridge extension path inside the guest. */
    public static final String ENV_ORCA_BRIDGE_PATH = "ORCA_WINE_BRIDGE_PATH";

    private static AccessibilitySupervisor instance;
    private static final Object lock = new Object();

    private ServerSocket serverSocket;
    private Thread acceptThread;
    private final List<Socket> clients = new CopyOnWriteArrayList<>();
    private final AtomicBoolean running = new AtomicBoolean(false);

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

    /** Start the supervisor socket (no-op if already running). */
    public void start() {
        if (running.getAndSet(true)) return;
        acceptThread = new Thread(this::acceptLoop, "a11y-supervisor");
        acceptThread.setDaemon(true);
        acceptThread.start();
        Log.i(TAG, "Supervisor started on port " + SUPERVISOR_PORT);
    }

    /** Stop the supervisor and close all sockets. */
    public void stop() {
        if (!running.getAndSet(false)) return;
        try {
            if (serverSocket != null && !serverSocket.isClosed()) serverSocket.close();
        } catch (IOException ignored) {}
        for (Socket s : clients) {
            try { s.close(); } catch (IOException ignored) {}
        }
        clients.clear();
        if (acceptThread != null) acceptThread.interrupt();
        Log.i(TAG, "Supervisor stopped");
    }

    public boolean isRunning() { return running.get(); }

    /** Send a "speak" command to every connected bridge. */
    public void speak(String text) {
        for (Socket s : clients) {
            try {
                OutputStream os = s.getOutputStream();
                os.write(("{'cmd':'speak','text':'" + escape(text) + "'}\n").getBytes(StandardCharsets.UTF_8));
                os.flush();
            } catch (IOException ignored) {}
        }
        if (speechSink != null) speechSink.speak(text);
    }

    /** Tell the bridges to shut down gracefully. */
    public void requestExit() {
        for (Socket s : clients) {
            try {
                OutputStream os = s.getOutputStream();
                os.write("{'cmd':'exit'}\n".getBytes(StandardCharsets.UTF_8));
                os.flush();
            } catch (IOException ignored) {}
        }
    }

    private void acceptLoop() {
        try {
            serverSocket = new ServerSocket(SUPERVISOR_PORT, 50, InetAddress.getByName("127.0.0.1"));
        } catch (IOException e) {
            Log.e(TAG, "Cannot bind supervisor port", e);
            running.set(false);
            return;
        }

        while (running.get()) {
            try {
                Socket client = serverSocket.accept();
                client.setTcpNoDelay(true);
                clients.add(client);
                Log.i(TAG, "Bridge connected: " + client.getRemoteSocketAddress());
                handleClient(client);
            } catch (IOException e) {
                if (running.get()) Log.w(TAG, "accept() failed: " + e.getMessage());
            }
        }
    }

    private void handleClient(Socket client) {
        Thread reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while (running.get() && (line = br.readLine()) != null) {
                    processMessage(line);
                }
            } catch (IOException ignored) {}
            finally {
                clients.remove(client);
                Log.i(TAG, "Bridge disconnected: " + client.getRemoteSocketAddress());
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
                speak("Accessibility bridge connected.");
                break;
            case "a11y-object-changed":
            case "a11y-focus-changed":
                if (name != null && !name.isEmpty()) {
                    Log.d(TAG, event + " role=" + role + " name=" + name);
                    if (speechSink != null) speechSink.speak(role + " " + name);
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
