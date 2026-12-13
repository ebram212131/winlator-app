package com.winlator.accessibility;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * PrismSpeechSink — connects to the Prism library (github.com/ethindp/prism)
 * aar for Android-side speech synthesis. Uses the official Java API and
 * does NOT install any keyboard extension — Prism handles speech only.
 */
public final class PrismSpeechSink implements AccessibilitySupervisor.SpeechSink {
    public static final String TAG = "PrismSpeechSink";

    private final Context context;
    private Object prismEngine;  // reflection: prism.speech.SpeechEngine

    public PrismSpeechSink(Context context) {
        this.context = context.getApplicationContext();
        init();
    }

    private void init() {
        try {
            // Prism is loaded via its aar (build.gradle). Reflection keeps
            // the class optional so the app still runs without the aar.
            Class<?> factory = Class.forName("prism.speech.SpeechEngineFactory");
            java.lang.reflect.Method getInstance = factory.getMethod("getInstance", Context.class);
            prismEngine = getInstance.invoke(null, context);
            Log.i(TAG, "Prism speech engine loaded");
        } catch (Throwable t) {
            Log.w(TAG, "Prism aar not present; speech disabled", t);
            prismEngine = null;
        }
    }

    @Override
    public void speak(String text) {
        if (prismEngine == null || text == null || text.isEmpty()) return;
        try {
            java.lang.reflect.Method speak = prismEngine.getClass().getMethod("speak", String.class);
            speak.invoke(prismEngine, text);
        } catch (Throwable t) {
            Log.w(TAG, "speak() failed", t);
        }
    }

    public void shutdown() {
        if (prismEngine == null) return;
        try {
            java.lang.reflect.Method stop = prismEngine.getClass().getMethod("stop");
            stop.invoke(prismEngine);
        } catch (Throwable ignored) {}
    }
}
