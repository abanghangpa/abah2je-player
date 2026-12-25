package com.zaa.player;

import android.content.Context;
import android.os.Build;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileWriter;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The app's activity log: what happened and when, so problems can be understood and shared.
 * Logins, passwords and tokens are removed from links before anything is written.
 * Kept in two files of up to ~1 MB each (oldest dropped).
 */
public final class AppLog {

    public static final String INFO = "I";
    public static final String WARN = "W";
    public static final String ERROR = "E";

    private static final long MAX_FILE = 1024 * 1024;
    private static final Pattern XTREAM = Pattern.compile("/(live|movie|series|timeshift)/[^/]+/[^/]+/");
    private static final Pattern USERINFO = Pattern.compile("://[^/@\\s]+@");
    /** Long parts of a path are ids, logins or signed tokens (add-on links, debrid links), not names. */
    private static final Pattern LONG_PART = Pattern.compile("(?<=[^/:]/)[^/?#\\s]{32,}");
    private static final Pattern GET_PHP = Pattern.compile("(?i)(username|password|token|key|auth|sig|signature)=[^&\\s]*");

    private static File dir;
    private static final SimpleDateFormat TIME = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US);

    private AppLog() {}

    public static synchronized void init(Context c) {
        if (dir != null) return;
        dir = new File(c.getFilesDir(), "logs");
        dir.mkdirs();
        String version = "?";
        try {
            version = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Exception ignored) {
        }
        write(INFO, "app", "abah2jer " + version + " started on " + Build.MANUFACTURER + " " + Build.MODEL
                + " (Android " + Build.VERSION.RELEASE + ")");
    }

    public static void i(String tag, String msg) {
        write(INFO, tag, msg);
        CrashReports.log(INFO, tag, msg);
    }

    public static void w(String tag, String msg) {
        write(WARN, tag, msg);
        CrashReports.log(WARN, tag, msg);
    }

    public static void e(String tag, String msg) {
        write(ERROR, tag, msg);
        CrashReports.log(ERROR, tag, msg);
    }

    /** Shortens a link so no login, password or token is ever logged. */
    public static String safe(String url) {
        if (url == null) return "";
        String u = USERINFO.matcher(url).replaceAll("://***@");
        u = XTREAM.matcher(u).replaceAll("/$1/***/***/");
        u = LONG_PART.matcher(u).replaceAll("***");
        u = GET_PHP.matcher(u).replaceAll("$1=***");
        int q = u.indexOf('?');
        if (q > 0) u = u.substring(0, q) + "?…";
        return u.length() > 140 ? u.substring(0, 137) + "…" : u;
    }

    private static synchronized void write(String level, String tag, String msg) {
        if (dir == null) return;
        try {
            File f = new File(dir, "zaa.log");
            if (f.length() > MAX_FILE) {
                File old = new File(dir, "zaa.1.log");
                old.delete();
                f.renameTo(old);
                f = new File(dir, "zaa.log");
            }
            try (FileWriter w = new FileWriter(f, true)) {
                w.write(TIME.format(new Date()) + " " + level + " [" + tag + "] " + msg.replace('\n', ' ') + "\n");
            }
        } catch (Exception ignored) {
            // logging must never break the app
        }
    }

    /** Newest last. {@code problemsOnly} keeps warnings and errors. */
    public static synchronized List<String> lines(boolean problemsOnly, int max) {
        List<String> out = new ArrayList<>();
        if (dir == null) return out;
        for (String name : new String[]{"zaa.1.log", "zaa.log"}) {
            File f = new File(dir, name);
            if (!f.exists()) continue;
            try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (problemsOnly && !(line.contains(" W [") || line.contains(" E ["))) continue;
                    out.add(line);
                }
            } catch (Exception ignored) {
            }
        }
        return out.size() > max ? new ArrayList<>(out.subList(out.size() - max, out.size())) : out;
    }

    public static synchronized void clear() {
        if (dir == null) return;
        new File(dir, "zaa.log").delete();
        new File(dir, "zaa.1.log").delete();
        write(INFO, "app", "log cleared");
    }
}
