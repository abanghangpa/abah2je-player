package com.zaa.player;

import android.app.Application;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.sentry.Breadcrumb;
import io.sentry.Sentry;
import io.sentry.SentryEvent;
import io.sentry.SentryLevel;
import io.sentry.android.core.SentryAndroid;
import io.sentry.protocol.Message;
import io.sentry.protocol.SentryException;

/**
 * Anonymous crash reports (Sentry), so crashes on other people's phones and TV boxes reach the
 * developer with the line that failed, the app version and the device.
 *
 * Only crashes, freezes (ANRs) and a few kinds of app errors are sent: no screenshots, no screen
 * recording, no performance tracing, no user or install ID. Every text is cleaned by
 * {@link CrashScrub} first, so links never carry logins, passwords or tokens.
 *
 * Off when the build has no SENTRY_DSN secret, or when the user turns "Send crash reports" off.
 */
public final class CrashReports {

    /** App-log errors in these areas point at a bug or a changed source, so they're sent too. */
    private static final Set<String> REPORTED = new HashSet<>(Arrays.asList("playlist", "kodi", "repo", "youtube", "remote"));
    /** At most this many of those per area each time the app runs, so one bad list can't flood the reports. */
    private static final int MAX_PER_AREA = 3;

    private static volatile boolean running;
    private static final Map<String, Integer> sent = new HashMap<>();

    private CrashReports() {}

    /** True when this build can send crash reports at all (the SENTRY_DSN secret was set). */
    public static boolean available() {
        return !BuildConfig.SENTRY_DSN.isEmpty();
    }

    /** Starts reporting when the build has a DSN and the user hasn't turned it off. */
    public static void start(Application app) {
        if (available() && Store.crashReports(app)) init(app);
    }

    /** The settings switch: on starts reporting right away, off stops it right away. */
    public static void apply(Application app, boolean on) {
        if (on) {
            if (available()) init(app);
        } else if (running) {
            running = false;
            try {
                Sentry.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static synchronized void init(Application app) {
        if (running) return;
        try {
            SentryAndroid.init(app, o -> {
                o.setDsn(BuildConfig.SENTRY_DSN);
                o.setSendDefaultPii(false);
                o.setTracesSampleRate(null);
                o.setEnableAutoSessionTracking(false);
                o.setAttachScreenshot(false);
                o.setAttachViewHierarchy(false);
                o.setEnableNdk(false);
                o.setMaxBreadcrumbs(60);
                o.setBeforeSend((event, hint) -> clean(event));
                o.setBeforeBreadcrumb((crumb, hint) -> clean(crumb));
            });
            running = true;
        } catch (Throwable e) {
            AppLog.w("app", "crash reports couldn't start: " + e.getClass().getSimpleName());
        }
    }

    /**
     * Called for every app-log line: it becomes a breadcrumb (the trail shown above a crash), and an
     * error in one of the {@link #REPORTED} areas is also sent on its own, grouped by area.
     */
    static void log(String level, String tag, String msg) {
        if (!running) return;
        try {
            SentryLevel lvl = AppLog.ERROR.equals(level) ? SentryLevel.ERROR
                    : AppLog.WARN.equals(level) ? SentryLevel.WARNING : SentryLevel.INFO;
            Breadcrumb b = new Breadcrumb();
            b.setCategory(tag);
            b.setLevel(lvl);
            b.setMessage(msg);
            Sentry.addBreadcrumb(b);

            if (lvl != SentryLevel.ERROR || !REPORTED.contains(tag)) return;
            synchronized (sent) {
                int n = sent.containsKey(tag) ? sent.get(tag) : 0;
                if (n >= MAX_PER_AREA) return;
                sent.put(tag, n + 1);
            }
            SentryEvent e = new SentryEvent();
            Message m = new Message();
            m.setMessage(tag + ": " + msg);
            e.setMessage(m);
            e.setLevel(SentryLevel.ERROR);
            e.setTag("area", tag);
            e.setFingerprints(Arrays.asList("app-log", tag));
            Sentry.captureEvent(e);
        } catch (Throwable ignored) {
            // reporting must never break the app
        }
    }

    private static SentryEvent clean(SentryEvent event) {
        event.setUser(null);
        event.setRequest(null);
        event.setServerName(null);
        Message m = event.getMessage();
        if (m != null) {
            m.setMessage(CrashScrub.clean(m.getMessage()));
            m.setFormatted(CrashScrub.clean(m.getFormatted()));
        }
        List<SentryException> ex = event.getExceptions();
        if (ex != null) {
            for (SentryException x : ex) x.setValue(CrashScrub.clean(x.getValue()));
        }
        List<Breadcrumb> crumbs = event.getBreadcrumbs();
        if (crumbs != null) {
            for (Breadcrumb b : crumbs) clean(b);
        }
        Map<String, Object> extras = event.getExtras();
        if (extras != null) {
            for (Map.Entry<String, Object> x : new HashMap<>(extras).entrySet()) {
                if (x.getValue() instanceof String) event.setExtra(x.getKey(), CrashScrub.clean((String) x.getValue()));
            }
        }
        return event;
    }

    private static Breadcrumb clean(Breadcrumb b) {
        b.setMessage(CrashScrub.clean(b.getMessage()));
        Map<String, Object> data = b.getData();
        if (data != null) {
            for (Map.Entry<String, Object> x : new HashMap<>(data).entrySet()) {
                if (x.getValue() instanceof String) b.setData(x.getKey(), CrashScrub.clean((String) x.getValue()));
            }
        }
        return b;
    }
}
