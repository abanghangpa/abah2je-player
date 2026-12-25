package com.zaa.player;

import android.app.Application;
import android.os.Build;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Saves a crash report if the app ever crashes, so it can be shared next time. */
public class App extends Application {

    public static final String CRASH_FILE = "last_crash.txt";

    @Override
    public void onCreate() {
        super.onCreate();
        AppLog.init(this);
        Dedupe.matchStreams = Store.matchStreams(this);
        TorrentEngine.cleanUp(() -> {
            java.util.List<java.io.File> all = TorrentStorage.dirs(this);
            all.add(new java.io.File(getCacheDir(), "torrents")); // where older versions kept them
            return all;
        }); // left by a crash or a force stop
        Managed.seedIfNeeded(this); // add the built-in locked playlist if it isn't there (no-op when not configured)
        // the YouTube engine works with RxJava: an error nobody is waiting for is logged, never a crash
        io.reactivex.rxjava3.plugins.RxJavaPlugins.setErrorHandler(e ->
                AppLog.w("youtube", "engine background error: " + e.getClass().getSimpleName() + " " + e.getMessage()));
        final Thread.UncaughtExceptionHandler original = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try {
                StringWriter sw = new StringWriter();
                PrintWriter pw = new PrintWriter(sw);
                pw.println("abah2jer crash report");
                pw.println("Time: " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()));
                pw.println("App version: " + versionName());
                pw.println("Device: " + Build.MANUFACTURER + " " + Build.MODEL + " (Android " + Build.VERSION.RELEASE
                        + ", API " + Build.VERSION.SDK_INT + ")");
                pw.println("Thread: " + thread.getName());
                pw.println();
                error.printStackTrace(pw);
                pw.flush();
                AppLog.e("crash", error.getClass().getSimpleName() + ": " + error.getMessage());
                try (FileWriter w = new FileWriter(new File(getFilesDir(), CRASH_FILE))) {
                    w.write(sw.toString());
                }
            } catch (Throwable ignored) {
                // never let crash reporting itself crash
            }
            if (original != null) original.uncaughtException(thread, error);
        });
        // anonymous crash reports (after the handler above, so both see a crash); off without a DSN or when turned off
        CrashReports.start(this);
    }

    private String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }
}
