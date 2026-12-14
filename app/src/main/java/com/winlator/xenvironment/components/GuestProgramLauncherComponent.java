package com.winlator.xenvironment.components;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Process;

import androidx.preference.PreferenceManager;

import com.winlator.box64.Box64Preset;
import com.winlator.box64.Box64PresetManager;
import com.winlator.accessibility.AccessibilitySupervisor;
import com.winlator.accessibility.A11yLogger;
import com.winlator.core.Callback;
import com.winlator.core.DefaultVersion;
import com.winlator.core.EnvVars;
import com.winlator.core.FileUtils;
import com.winlator.core.GeneralComponents;
import com.winlator.core.LocaleHelper;
import com.winlator.core.ProcessHelper;
import com.winlator.core.TarCompressorUtils;
import com.winlator.widget.LogView;
import com.winlator.xconnector.UnixSocketConfig;
import com.winlator.xenvironment.EnvironmentComponent;
import com.winlator.xenvironment.RootFS;

import java.io.File;
import java.util.List;
import java.util.Map;

public class GuestProgramLauncherComponent extends EnvironmentComponent {
    private String guestExecutable;
    private static int pid = -1;
    private static int a11ySockPid = -1;  // wine-a11y-sock process (accessibility supervisor)
    // v11.17 launch gate — released when wine-a11y-sock writes its READY line
    // (socket bound + Wine agents spawned) or when the supervisor exits.
    private static java.util.concurrent.CountDownLatch a11yReadyLatch;
    private static volatile boolean a11yReadyOk;
    private EnvVars envVars;
    private String box64Preset = Box64Preset.CONSERVATIVE;
    private boolean accessibilityEnabled = false;
    private Callback<Integer> terminationCallback;
    private static final Object lock = new Object();

    public void setAccessibilityEnabled(boolean enabled) {
        this.accessibilityEnabled = enabled;
    }

    @Override
    public void start() {
        synchronized (lock) {
            stop();
            extractBox64File();
            copyDefaultBox64RCFile();
            pid = execGuestProgram();
        }
    }

    @Override
    public void stop() {
        synchronized (lock) {
            if (a11ySockPid != -1) {
                try { Process.killProcess(a11ySockPid); } catch (Throwable ignored) {}
                a11ySockPid = -1;
            }
            if (pid != -1) {
                Process.killProcess(pid);
                pid = -1;
            }
        }
    }

    public Callback<Integer> getTerminationCallback() {
        return terminationCallback;
    }

    public void setTerminationCallback(Callback<Integer> terminationCallback) {
        this.terminationCallback = terminationCallback;
    }

    public String getGuestExecutable() {
        return guestExecutable;
    }

    public void setGuestExecutable(String guestExecutable) {
        this.guestExecutable = guestExecutable;
    }

    public EnvVars getEnvVars() {
        return envVars;
    }

    public void setEnvVars(EnvVars envVars) {
        this.envVars = envVars;
    }

    public String getBox64Preset() {
        return box64Preset;
    }

    public void setBox64Preset(String box64Preset) {
        this.box64Preset = box64Preset;
    }

    /**
     * Launch the wine-a11y-sock supervisor as a background process.
     *
     * v11.16+ — C server, Java client (mirrors Orca / AT-SPI): the C
     * supervisor (--sock) BINDS the AF_UNIX filesystem socket at
     * <rootDir>/a11y-supervisor.sock itself and spawns the Wine agents
     * (--agent/--agent32) over stdio pipes IMMEDIATELY after bind — race-free
     * by construction, bridge.exe always starts, even before any Java client
     * exists. The Java AccessibilitySupervisor is the CLIENT: it connects to
     * that same socket (event-driven retry, no fixed timeout), reads the JSON
     * events and speaks them via Prism/TalkBack.
     */
    private void launchA11ySupervisor(File rootDir, String socketPath, EnvVars envVars) {
        try {
            RootFS rootFS = environment.getRootFS();
            A11yLogger.log("A11yLaunch", "launchA11ySupervisor START. rootDir=" + rootDir + " socket=" + socketPath);
            String box64Path = rootDir + "/usr/local/bin/box64";
            String wineBinPath = rootDir + rootFS.getWinePath() + "/bin/wine";
            File runnerScript = new File(rootDir, "/usr/local/bin/wine-a11y-runner.sh");
            // The runner script sets LD_LIBRARY_PATH and BOX64_LD_LIBRARY_PATH BEFORE
            // execing box64+wine, because wine-a11y-sock itself must NOT have
            // LD_LIBRARY_PATH set (it points at the container rootfs whose libc.so
            // is a GNU linker script, not an ELF — the dynamic linker would fail
            // with "bad ELF magic"). wine-a11y-sock uses Android system libs;
            // the runner script restores the Wine-specific paths for box64+wine.
            String libPath = rootDir + "/usr/lib";
            String box64LibPath = rootDir + "/lib/x86_64-linux-gnu";
            String script = "#!/system/bin/sh\n" +
                "export LD_LIBRARY_PATH=\"" + libPath + "\"\n" +
                "export BOX64_LD_LIBRARY_PATH=\"" + box64LibPath + "\"\n" +
                "exec \"" + box64Path + "\" \"" + wineBinPath + "\" \"$@\"\n";
            FileUtils.writeString(runnerScript, script);
            runnerScript.setExecutable(true);
            A11yLogger.log("A11yLaunch", "runner script:\n" + script);
            A11yLogger.log("A11yLaunch", "box64 exists=" + new File(box64Path).exists() + " wine exists=" + new File(wineBinPath).exists());
            String sockBin = rootDir + "/usr/local/bin/wine-a11y-sock";
            String agentExe = rootDir + "/usr/local/bin/wine-a11y-bridge.exe";
            String agent32Exe = rootDir + "/usr/local/bin/wine-a11y-bridge32.exe";
            // v11.18: SELF-HEAL. The a11y binaries ship inside
            // assets/rootfs_patches.tzst, which applyGeneralPatches() only
            // re-extracts when the app or rootfs version changes — and which
            // a container restore/import or a failed extraction can leave
            // MISSING. A missing wine-a11y-sock used to mean a silent
            // "Cannot run program ... wine-a11y-sock" and a whole session
            // without accessibility, even though the user explicitly ticked
            // the accessibility switch. Repair it right here: extract just
            // the wine-a11y-* entries from the tzst into the rootfs, then
            // verify. If they are still missing, fail LOUDLY — the user gets
            // a dialog and a spoken announcement (see
            // AccessibilitySupervisor.notifyLaunchFailure) — instead of a
            // silent session without accessibility.
            boolean sockOk = new File(sockBin).exists();
            boolean agentOk = new File(agentExe).exists();
            boolean agent32Ok = new File(agent32Exe).exists();
            if (!sockOk || !agentOk || !agent32Ok) {
                A11yLogger.warn("A11yLaunch", "self-heal: a11y binaries missing (sock=" + sockOk
                    + " agent64=" + agentOk + " agent32=" + agent32Ok
                    + ") — extracting wine-a11y-* from assets/rootfs_patches.tzst");
                boolean extractOk = TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD,
                        environment.getContext(), "rootfs_patches.tzst", rootDir,
                        (file, size) -> (file != null && file.getPath().contains("wine-a11y-")) ? file : null);
                FileUtils.chmod(new File(sockBin), 0755);
                FileUtils.chmod(new File(agentExe), 0755);
                FileUtils.chmod(new File(agent32Exe), 0755);
                sockOk = new File(sockBin).exists();
                agentOk = new File(agentExe).exists();
                agent32Ok = new File(agent32Exe).exists();
                A11yLogger.log("A11yLaunch", "self-heal extract=" + extractOk
                    + " sock=" + sockOk + " agent64=" + agentOk + " agent32=" + agent32Ok);
            }
            if (!sockOk || !agentOk || !agent32Ok) {
                // Do NOT try to exec a binary that is not there. Tell the
                // user clearly (dialog + TTS) that accessibility cannot
                // start — they explicitly enabled it — and return WITHOUT
                // creating the gate latch, so the guest program still
                // launches (waitForA11ySupervisorReady() returns at once).
                String reason = "Required accessibility files are missing from this container "
                    + "(wine-a11y-sock=" + sockOk + ", wine-a11y-bridge.exe=" + agentOk
                    + ", wine-a11y-bridge32.exe=" + agent32Ok
                    + ") and automatic repair from the app assets failed. "
                    + "Update/reinstall the app, then open the container again.";
                String spoken = "Accessibility failed to start. The program will run without accessibility.";
                A11yLogger.warn("A11yLaunch", "self-heal FAILED: a11y binaries still missing after extraction "
                    + "— reporting to the user and starting the guest program without a11y");
                AccessibilitySupervisor.getInstance().notifyLaunchFailure(reason, spoken);
                A11yLogger.log("A11yLaunch", "GATE: a11y binaries missing — guest program starts without waiting (no a11y this session)");
                return;
            }
            String logPath = A11yLogger.getLogFilePath();
            if (logPath == null) logPath = rootDir + "/a11y-supervisor.log";
            final String flogPath = logPath;
            A11yLogger.log("A11yLaunch", "sockBin exists=" + new File(sockBin).exists());
            A11yLogger.log("A11yLaunch", "agent64 exists=" + new File(agentExe).exists());
            A11yLogger.log("A11yLaunch", "agent32 exists=" + new File(agent32Exe).exists());
            java.util.List<String> cmd = new java.util.ArrayList<>();
            cmd.add(sockBin);
            // SERVER mode: wine-a11y-sock binds the socket file itself, so the
            // "connect: No such file or directory" failure of the old Java-bind
            // design (LocalServerSocket(String) binds the ABSTRACT namespace —
            // no filesystem socket file is ever created) cannot happen. Agents
            // spawn right after bind, before any client connects.
            cmd.add("--sock"); cmd.add(socketPath);
            cmd.add("--wine"); cmd.add(runnerScript.getAbsolutePath());
            cmd.add("--agent"); cmd.add(agentExe);
            cmd.add("--agent32"); cmd.add(agent32Exe);
            cmd.add("--log"); cmd.add(flogPath);
            A11yLogger.log("A11yLaunch", "command: " + String.join(" ", cmd));
            ProcessBuilder pb = new ProcessBuilder(cmd).directory(rootDir);
            // v11.17: keep the supervisor's stdout as a PIPE so the gate can
            // watch for the READY line (socket bound + agents spawned). The
            // watcher thread below tees every line into the a11y log, so the
            // on-disk log keeps exactly what it used to contain (plus
            // "[sock] "-prefixed supervisor stdout).
            pb.redirectErrorStream(true);
            Map<String, String> pbEnv = pb.environment();
            // Copy env vars BUT remove LD_LIBRARY_PATH and BOX64_LD_LIBRARY_PATH
            // — wine-a11y-sock is an ARM64 Android binary that needs Android's
            // system libc, NOT the container rootfs's libc.so (which is a linker
            // script and causes "bad ELF magic"). The runner script restores
            // these paths for the wine subprocess.
            for (String name : envVars) {
                if (name.equals("LD_LIBRARY_PATH") || name.equals("BOX64_LD_LIBRARY_PATH")) {
                    A11yLogger.log("A11yLaunch", "  skipping " + name + " (would break wine-a11y-sock)");
                    continue;
                }
                pbEnv.put(name, envVars.get(name));
            }
            A11yLogger.log("A11yLaunch", "wine-a11y-sock env: LD_LIBRARY_PATH and BOX64_LD_LIBRARY_PATH removed (runner script sets them for wine)");
            // Fresh gate for this launch; the watcher thread releases it.
            a11yReadyLatch = new java.util.concurrent.CountDownLatch(1);
            a11yReadyOk = false;
            java.lang.Process process = pb.start();
            java.lang.reflect.Field pidField = process.getClass().getDeclaredField("pid");
            pidField.setAccessible(true);
            a11ySockPid = pidField.getInt(process);
            pidField.setAccessible(false);
            if (a11ySockPid > 0) {
                A11yLogger.log("A11yLaunch", "wine-a11y-sock launched OK pid=" + a11ySockPid + " log=" + logPath);
            } else {
                A11yLogger.warn("A11yLaunch", "wine-a11y-sock launch FAILED pid=" + a11ySockPid);
            }
            // v11.17: watch the supervisor's stdout — the C server writes a
            // single "READY" line ONLY after it has bound the filesystem
            // socket and fork+execvp'd the Wine agents. Every line is teed
            // into the a11y log so diagnostics stay in one place.
            final java.io.InputStream sockOut = process.getInputStream();
            new Thread(() -> {
                try (java.io.BufferedReader br = new java.io.BufferedReader(
                         new java.io.InputStreamReader(sockOut, java.nio.charset.StandardCharsets.UTF_8));
                     java.io.FileOutputStream fos = new java.io.FileOutputStream(flogPath, true)) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        fos.write(("[sock] " + line + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        fos.flush();
                        if (line.contains("READY") && !a11yReadyOk) {
                            a11yReadyOk = true;
                            A11yLogger.log("A11yLaunch", "watcher: READY from wine-a11y-sock (socket bound + agents spawned)");
                            java.util.concurrent.CountDownLatch l = a11yReadyLatch;
                            if (l != null) l.countDown();
                        }
                    }
                } catch (Throwable t) {
                    A11yLogger.error("A11yLaunch", "watcher: supervisor stdout watch failed", t);
                } finally {
                    A11yLogger.log("A11yLaunch", "watcher: wine-a11y-sock stdout closed (supervisor gone)");
                    java.util.concurrent.CountDownLatch l = a11yReadyLatch;
                    if (l != null) l.countDown();
                }
            }, "a11y-sock-stdout").start();
            final int fpid = a11ySockPid;
            new Thread(() -> {
                try {
                    int exitCode = process.waitFor();
                    A11yLogger.log("A11yLaunch", "wine-a11y-sock EXITED pid=" + fpid + " exitCode=" + exitCode);
                    File lf = new File(flogPath);
                    if (lf.exists()) {
                        byte[] buf = new byte[(int) Math.min(lf.length(), 2000)];
                        try (java.io.FileInputStream fis = new java.io.FileInputStream(lf)) {
                            fis.read(buf);
                            A11yLogger.log("A11yLaunch", "supervisor log tail:\n" + new String(buf));
                        }
                    }
                } catch (Throwable t) {
                    A11yLogger.error("A11yLaunch", "waitFor failed", t);
                }
            }, "a11y-sock-wait").start();
        } catch (Throwable t) {
            A11yLogger.error("A11yLaunch", "launchA11ySupervisor FAILED", t);
            // Never leave the v11.17 launch gate stuck: if anything failed
            // after the latch was created but before the stdout watcher took
            // over, release it here so the guest program still starts.
            java.util.concurrent.CountDownLatch l = a11yReadyLatch;
            if (l != null) l.countDown();
        }
    }

    /**
     * v11.17 launch gate — "socket first, then the program".
     *
     * Blocks the caller (the environment-start background thread, NOT the
     * UI thread) until the C supervisor reports READY — written on stdout
     * only AFTER it has bound {@code <containerRoot>/a11y-supervisor.sock}
     * and fork+execvp'd the Wine agents — or until the supervisor process
     * exits (in which case accessibility is simply not available this
     * session and the guest program still starts).
     *
     * Event-driven with NO fixed timeout: the wait ends on exactly one of
     * the two real events (READY line / process exit), never on an
     * arbitrary timer.
     */
    private void waitForA11ySupervisorReady() {
        java.util.concurrent.CountDownLatch latch = a11yReadyLatch;
        if (latch == null) return;  // supervisor never launched this session
        A11yLogger.log("A11yLaunch", "GATE: waiting for wine-a11y-sock (socket OK + agents started) before starting the guest program");
        try {
            latch.await();
        } catch (InterruptedException e) {
            A11yLogger.warn("A11yLaunch", "GATE: interrupted while waiting for the supervisor");
            return;
        }
        if (a11yReadyOk) {
            A11yLogger.log("A11yLaunch", "GATE: a11y supervisor READY (socket bound, agents spawned) — starting the guest program now");
        } else {
            A11yLogger.warn("A11yLaunch", "GATE: wine-a11y-sock exited before READY — reporting to the user; starting the guest program (no a11y this session)");
            // v11.18 — the user explicitly enabled accessibility: never fail
            // silently. Loud, understandable report (dialog + TTS).
            String reason = "The accessibility server (wine-a11y-sock) exited before it became ready — "
                + "the socket was not bound or the Wine accessibility agents failed to start. "
                + "Check the a11y log (logs/a11y.log) for the exact error.";
            String spoken = "Accessibility failed to start. The program will run without accessibility.";
            AccessibilitySupervisor.getInstance().notifyLaunchFailure(reason, spoken);
        }
    }

    private int execGuestProgram() {
        RootFS rootFS = environment.getRootFS();
        File rootDir = rootFS.getRootDir();

        EnvVars envVars = new EnvVars();
        addBox64EnvVars(envVars);
        LocaleHelper.setEnvVars(envVars);

        envVars.put("HOME", rootDir+RootFS.HOME_PATH);
        envVars.put("USER", RootFS.USER);
        envVars.put("TMPDIR", rootDir+"/tmp");
        envVars.put("DISPLAY", ":0");
        envVars.put("PATH", rootDir+rootFS.getWinePath()+"/bin:"+rootDir+"/usr/local/bin:"+rootDir+"/usr/bin");
        envVars.put("LD_LIBRARY_PATH", rootFS.getLibDir().getPath());
        envVars.put("BOX64_LD_LIBRARY_PATH", rootDir+"/lib/x86_64-linux-gnu");
        envVars.put("ANDROID_SYSVSHM_SERVER", rootDir+UnixSocketConfig.SYSVSHM_SERVER_PATH);

        // Accessibility env vars (needed by the Wine agents).
        if (accessibilityEnabled) {
            String socketPath = rootDir + "/" + AccessibilitySupervisor.SOCKET_NAME;
            envVars.put(AccessibilitySupervisor.ENV_ACCESSIBILITY_ENABLED, "1");
            envVars.put(AccessibilitySupervisor.ENV_A11Y_SOCKET_PATH, socketPath);
        }

        if (this.envVars != null) envVars.putAll(this.envVars);

        // Launch the wine-a11y-sock supervisor AFTER all env vars (including
        // WINEPREFIX from the activity) have been merged into envVars. The
        // supervisor binds the socket, then spawns `box64 wine agent.exe
        // --stdio` — the Wine process needs WINEPREFIX, DISPLAY,
        // LD_LIBRARY_PATH, BOX64_LD_LIBRARY_PATH, etc. to find the prefix and
        // connect to the X server. Without these, Wine fails silently and the
        // agent never starts.
        if (accessibilityEnabled) {
            String socketPath = rootDir + "/" + AccessibilitySupervisor.SOCKET_NAME;
            // Reset the gate first: if the supervisor launch fails below, the
            // gate stays closed-null and the guest program starts without
            // waiting (launch failure is logged by launchA11ySupervisor).
            a11yReadyLatch = null;
            a11yReadyOk = false;
            launchA11ySupervisor(rootDir, socketPath, envVars);
            // v11.17 — "socket first, then the program": the guest program
            // (desktop or the selected file) starts only after wine-a11y-sock
            // reports READY, i.e. only after the socket is bound and the
            // agents have been started.
            waitForA11ySupervisorReady();
        }

        File shmDir = new File(rootDir, "/tmp/shm");
        if (!shmDir.isDirectory()) shmDir.mkdirs();

        String command = rootDir+"/usr/local/bin/box64 "+guestExecutable;

        return ProcessHelper.exec(command, envVars, rootDir, (status) -> {
            synchronized (lock) {
                pid = -1;
            }
            if (terminationCallback != null) terminationCallback.call(status);
        });
    }

    private void extractBox64File() {
        Context context = environment.getContext();
        SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(context);
        String box64Version = preferences.getString("box64_version", DefaultVersion.BOX64);
        String currentBox64Version = preferences.getString("current_box64_version", "");

        if (!box64Version.equals(currentBox64Version)) {
            GeneralComponents.extractFile(GeneralComponents.Type.BOX64, context, box64Version, DefaultVersion.BOX64);
            preferences.edit().putString("current_box64_version", box64Version).apply();
        }
    }

    private void copyDefaultBox64RCFile() {
        Context context = environment.getContext();
        RootFS rootFS = environment.getRootFS();
        FileUtils.copy(context, "box64/default.box64rc", new File(rootFS.getRootDir(), "/etc/config.box64rc"));
    }

    private void addBox64EnvVars(EnvVars envVars) {
        Context context = environment.getContext();
        RootFS rootFS = environment.getRootFS();
        SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(context);
        int box64Logs = preferences.getInt("box64_logs", 0);
        boolean saveToFile = preferences.getBoolean("save_logs_to_file", false);

        envVars.put("BOX64_NOBANNER", box64Logs >= 1 ? "0" : "1");
        envVars.put("BOX64_DYNAREC", "1");
        envVars.put("BOX64_DYNACACHE", "0");
        envVars.put("BOX64_DYNAREC_NOHOSTEXT", "lrcpc2");

        if (box64Logs >= 1) {
            envVars.put("BOX64_LOG", "1");
            envVars.put("BOX64_DYNAREC_MISSING", "1");

            if (box64Logs == 2) {
                envVars.put("BOX64_SHOWSEGV", "1");
                envVars.put("BOX64_DLSYM_ERROR", "1");
                envVars.put("BOX64_TRACE_FILE", "stderr");

                if (saveToFile) {
                    File parent = (new File(preferences.getString("log_file", LogView.getLogFile().getPath()))).getParentFile();
                    if (parent != null && parent.isDirectory()) {
                        File traceDir = new File(parent, "trace");
                        if (!traceDir.isDirectory()) traceDir.mkdirs();
                        FileUtils.clear(traceDir);

                        envVars.put("BOX64_TRACE_FILE", traceDir+"/box64-%pid.txt");
                    }
                }
            }
        }

        envVars.putAll(Box64PresetManager.getEnvVars(context, box64Preset));

        File box64RCFile = new File(rootFS.getRootDir(), "/etc/config.box64rc");
        envVars.put("BOX64_RCFILE", box64RCFile.getPath());
    }

    @Override
    public void onPause() {
        synchronized (lock) {
            if (pid != -1) {
                List<ProcessHelper.PStat> processes = ProcessHelper.getChildProcesses();
                for (int i = processes.size()-1; i >= 0; i--) {
                    ProcessHelper.PStat process = processes.get(i);
                    if (process.guestProcess && process.state != ProcessHelper.PState.STOPPED) {
                        ProcessHelper.suspendProcess(process.pid);
                    }
                }
            }
        }
    }

    @Override
    public void onResume() {
        synchronized (lock) {
            if (pid != -1) {
                List<ProcessHelper.PStat> processes = ProcessHelper.getChildProcesses();
                for (int i = 0; i < processes.size(); i++) {
                    ProcessHelper.PStat process = processes.get(i);
                    if (process.guestProcess && process.state == ProcessHelper.PState.STOPPED) {
                        ProcessHelper.resumeProcess(process.pid);
                    }
                }
            }
        }
    }
}