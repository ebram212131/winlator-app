package com.winlator.core;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * CrashLogger — captures uncaught exceptions and writes a full crash report
 * (stack trace + timestamp + app version + device info) to a file the user
 * can send to the developer.
 *
 * The crash log is written to:
 *   <getExternalFilesDir(null)>/crash_logs/crash_<timestamp>.txt
 *
 * After writing the report, the default (system) handler is invoked so the
 * normal crash dialog/process-death still happens. Then the process is
 * killed explicitly to avoid a half-dead state.
 *
 * Usage (call once early, e.g. in MainActivity.onCreate or
 * Application.onCreate):
 *   CrashLogger.install(this);
 */
public final class CrashLogger implements Thread.UncaughtExceptionHandler {

    private static final String TAG = "CrashLogger";
    private static final String CRASH_DIR = "crash_logs";
    private static final String CRASH_FILE_PREFIX = "crash_";
    private static final String CRASH_FILE_SUFFIX = ".txt";

    private final Context context;
    private final Thread.UncaughtExceptionHandler defaultHandler;

    private CrashLogger(Context context) {
        this.context = context.getApplicationContext();
        this.defaultHandler = Thread.getDefaultUncaughtExceptionHandler();
    }

    /**
     * Install the crash logger as the default uncaught exception handler.
     * Safe to call multiple times — only the first call installs.
     */
    public static void install(Context context) {
        Thread.UncaughtExceptionHandler current = Thread.getDefaultUncaughtExceptionHandler();
        if (current instanceof CrashLogger) {
            Log.d(TAG, "Already installed, skipping");
            return;
        }
        Thread.setDefaultUncaughtExceptionHandler(new CrashLogger(context));
        Log.i(TAG, "CrashLogger installed — reports go to <external-files>/crash_logs/");
    }

    @Override
    public void uncaughtException(Thread thread, Throwable throwable) {
        try {
            writeCrashReport(thread, throwable);
        } catch (Throwable t) {
            // Never let the logger itself crash the crash handler.
            Log.e(TAG, "Failed to write crash report", t);
        }

        // Chain to the default handler so the normal process-death dialog
        // still appears. If it doesn't kill us, we do it ourselves.
        if (defaultHandler != null) {
            defaultHandler.uncaughtException(thread, throwable);
        }
        android.os.Process.killProcess(android.os.Process.myPid());
        System.exit(1);
    }

    private void writeCrashReport(Thread thread, Throwable throwable) throws IOException {
        File crashDir = new File(context.getExternalFilesDir(null), CRASH_DIR);
        if (!crashDir.exists()) crashDir.mkdirs();

        String timestamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        File crashFile = new File(crashDir, CRASH_FILE_PREFIX + timestamp + CRASH_FILE_SUFFIX);

        StringWriter sw = new StringWriter(4096);
        PrintWriter pw = new PrintWriter(sw);

        pw.println("===== Winlator Accessibility Mod Crash Report =====");
        pw.println();
        pw.println("Timestamp: " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date()));
        pw.println("Thread: " + thread.getName() + " (id=" + thread.getId() + ")");
        pw.println();

        // App version
        pw.println("--- App Info ---");
        try {
            PackageInfo pi = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            pw.println("Package: " + context.getPackageName());
            pw.println("VersionName: " + pi.versionName);
            pw.println("VersionCode: " + pi.versionCode);
        } catch (PackageManager.NameNotFoundException e) {
            pw.println("Package info unavailable: " + e.getMessage());
        }
        pw.println();

        // Device info
        pw.println("--- Device Info ---");
        pw.println("Manufacturer: " + Build.MANUFACTURER);
        pw.println("Model: " + Build.MODEL);
        pw.println("Device: " + Build.DEVICE);
        pw.println("Product: " + Build.PRODUCT);
        pw.println("Brand: " + Build.BRAND);
        pw.println("Android Version: " + Build.VERSION.RELEASE);
        pw.println("SDK Level: " + Build.VERSION.SDK_INT);
        pw.println("Build: " + Build.DISPLAY);
        pw.println("ABIs: " + String.join(", ", Build.SUPPORTED_ABIS));
        pw.println();

        // Stack trace
        pw.println("--- Stack Trace ---");
        throwable.printStackTrace(pw);
        pw.println();

        // Full thread state
        pw.println("--- Thread State ---");
        pw.println("Thread state: " + thread.getState());
        pw.println("StackTrace:");
        for (StackTraceElement ste : thread.getStackTrace()) {
            pw.println("    at " + ste);
        }
        pw.println();

        pw.println("===== End of Report =====");

        pw.flush();
        pw.close();

        FileWriter fw = new FileWriter(crashFile, false);
        fw.write(sw.toString());
        fw.flush();
        fw.close();

        Log.e(TAG, "Crash report written to " + crashFile.getAbsolutePath());
    }
}
