package com.winlator.accessibility;

import android.content.Context;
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
 * A11yLogger — file + logcat logger for the entire accessibility flow.
 *
 * Writes to <getExternalFilesDir>/logs/a11y.log so the user can pull the
 * file from Android/data/com.winlator/files/logs/a11y.log and send it for
 * debugging. Every log line also goes to logcat with the same tag.
 *
 * Thread-safe (synchronized write). Call init(context) once, then log()/error()
 * from anywhere.
 */
public final class A11yLogger {
    public static final String TAG = "A11yLogger";
    private static File logFile;
    private static final Object lock = new Object();
    private static final SimpleDateFormat TS =
        new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);

    private A11yLogger() {}

    /** Return the log file path so wine-a11y-sock can write to the same file. */
    public static String getLogFilePath() {
        return logFile != null ? logFile.getAbsolutePath() : null;
    }

    public static void init(Context context) {
        try {
            File logDir = new File(context.getExternalFilesDir(null), "logs");
            if (!logDir.exists()) logDir.mkdirs();
            logFile = new File(logDir, "a11y.log");
            log(TAG, "A11yLogger initialized — log file: " + logFile.getAbsolutePath());
        } catch (Throwable t) {
            Log.e(TAG, "init failed", t);
        }
    }

    public static void log(String tag, String msg) {
        Log.i(tag, msg);
        writeToFile("I", tag, msg);
    }

    public static void warn(String tag, String msg) {
        Log.w(tag, msg);
        writeToFile("W", tag, msg);
    }

    public static void error(String tag, String msg, Throwable t) {
        if (t != null) Log.e(tag, msg, t); else Log.e(tag, msg);
        String full = msg;
        if (t != null) {
            full += "\n  Exception: " + t.getClass().getName() + ": " + t.getMessage();
            StringWriter sw = new StringWriter();
            t.printStackTrace(new PrintWriter(sw));
            full += "\n" + sw.toString();
        }
        writeToFile("E", tag, full);
    }

    private static void writeToFile(String level, String tag, String msg) {
        if (logFile == null) return;
        synchronized (lock) {
            try (FileWriter fw = new FileWriter(logFile, true)) {
                fw.write("[" + TS.format(new Date()) + "] " + level + "/" + tag + ": " + msg + "\n");
            } catch (IOException ignored) {}
        }
    }
}
