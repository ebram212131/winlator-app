package com.winlator.xenvironment.components;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Process;

import androidx.preference.PreferenceManager;

import com.winlator.box64.Box64Preset;
import com.winlator.box64.Box64PresetManager;
import com.winlator.accessibility.AccessibilitySupervisor;
import com.winlator.core.Callback;
import com.winlator.core.DefaultVersion;
import com.winlator.core.EnvVars;
import com.winlator.core.FileUtils;
import com.winlator.core.GeneralComponents;
import com.winlator.core.LocaleHelper;
import com.winlator.core.ProcessHelper;
import com.winlator.widget.LogView;
import com.winlator.xconnector.UnixSocketConfig;
import com.winlator.xenvironment.EnvironmentComponent;
import com.winlator.xenvironment.RootFS;

import java.io.File;
import java.util.List;

public class GuestProgramLauncherComponent extends EnvironmentComponent {
    private String guestExecutable;
    private static int pid = -1;
    private static int a11ySockPid = -1;  // wine-a11y-sock process (accessibility supervisor)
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
     * The supervisor connects to the Java AccessibilitySupervisor's Unix
     * socket (--connect), spawns the Wine agents (--agent/--agent32) via
     * a wrapper script (--wine), and relays JSON events from agent stdout
     * to the socket. The Java supervisor reads events and speaks them via
     * Prism/TalkBack.
     */
    private void launchA11ySupervisor(File rootDir, String socketPath) {
        try {
            RootFS rootFS = environment.getRootFS();
            // Write a wrapper script that runs `box64 wine "$@"` — wine-a11y-sock
            // uses execvp(g_wine_bin, [agent_exe, "--stdio"]), and since execvp
            // doesn't do shell expansion, we need a script to prepend box64+wine.
            String box64Path = rootDir + "/usr/local/bin/box64";
            String wineBinPath = rootDir + rootFS.getWinePath() + "/bin/wine";
            File runnerScript = new File(rootDir, "/usr/local/bin/wine-a11y-runner.sh");
            String script = "#!/system/bin/sh\nexec \"" + box64Path + "\" \"" + wineBinPath + "\" \"$@\"\n";
            FileUtils.writeString(runnerScript, script);
            runnerScript.setExecutable(true);

            // Build the wine-a11y-sock command.
            String sockBin = rootDir + "/usr/local/bin/wine-a11y-sock";
            String agentExe = rootDir + "/usr/local/bin/wine-a11y-bridge.exe";
            String agent32Exe = rootDir + "/usr/local/bin/wine-a11y-bridge32.exe";
            String logPath = rootDir + "/a11y-supervisor.log";
            String command = sockBin +
                " --connect " + socketPath +
                " --wine " + runnerScript.getAbsolutePath() +
                " --agent " + agentExe +
                " --agent32 " + agent32Exe +
                " --log " + logPath;

            // Launch with the same env vars as the guest program (PATH, etc.).
            EnvVars sockEnvVars = new EnvVars();
            sockEnvVars.put("PATH", rootDir + "/usr/local/bin:" + rootDir + "/system/bin");
            sockEnvVars.put("HOME", rootDir + RootFS.HOME_PATH);
            sockEnvVars.put("TMPDIR", rootDir + "/tmp");
            a11ySockPid = ProcessHelper.exec(command, sockEnvVars, rootDir, null);
            if (a11ySockPid > 0) {
                android.util.Log.i("GuestProgramLauncher", "wine-a11y-sock launched pid=" + a11ySockPid + " connect=" + socketPath);
            } else {
                android.util.Log.w("GuestProgramLauncher", "wine-a11y-sock launch failed");
            }
        } catch (Throwable t) {
            android.util.Log.e("GuestProgramLauncher", "launchA11ySupervisor failed", t);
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

        // Accessibility (orca-wine-bridge): launch the wine-a11y-sock
        // supervisor which spawns the Wine agents and connects to the
        // Java AccessibilitySupervisor's Unix socket. The supervisor
        // relays agent events (focus changes, menu selections, etc.)
        // to the Java side, which speaks them via Prism/TalkBack.
        //
        // Architecture:
        //   Wine agents (.exe, x86_64/x86) → stdio → wine-a11y-sock →
        //   AF_UNIX socket → Java AccessibilitySupervisor → PrismSpeechSink
        //
        // wine-a11y-sock is an ARM64 Android binary (built with NDK)
        // that runs natively on the host. It spawns `wine <agent>.exe
        // --stdio` via a wrapper script (box64 wine), reads agent stdout,
        // and forwards JSON events to the connected Java supervisor.
        if (accessibilityEnabled) {
            String socketPath = rootDir + "/" + AccessibilitySupervisor.SOCKET_NAME;
            envVars.put(AccessibilitySupervisor.ENV_ACCESSIBILITY_ENABLED, "1");
            envVars.put(AccessibilitySupervisor.ENV_A11Y_SOCKET_PATH, socketPath);
            launchA11ySupervisor(rootDir, socketPath);
        }

        if (this.envVars != null) envVars.putAll(this.envVars);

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