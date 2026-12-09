package com.zaa.player;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Updates from the Worker ({@link Managed#WORKER_BASE}, then its mirrors): {@code /update} says
 * what the latest version is and {@code /apk} serves its APK. The Worker reads the releases on the
 * server, so the app never talks to where they're kept. Checks at most once a day on start, or when
 * asked in Settings, and tells the viewer when there's a newer version. The app doesn't download or
 * install anything itself: "Download" opens the APK link in the browser, and it's installed the
 * normal way.
 */
public final class Updater {

    private static final String UA = "abah2jer-updater";
    private static final long DAY_MS = 24L * 60 * 60 * 1000;
    private static final Pattern BUILD = Pattern.compile("(\\d+)\\.(\\d+)\\.(\\d+)");
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();
    private static boolean busy;

    private Updater() {}

    /** A release newer than this install. */
    static final class Release {
        String tag, name, notes, apkUrl, sha256;
        long size;
    }

    /** Daily check on start: quiet unless there's an update the viewer hasn't skipped. */
    public static void checkDaily(Activity a) {
        if (!Store.autoUpdateCheck(a)) return;
        long last = Store.lastUpdateCheck(a);
        long now = System.currentTimeMillis();
        if (now - last < DAY_MS && now >= last) return;
        Store.setLastUpdateCheck(a, now);
        check(a, false);
    }

    /** {@code manual}: from Settings — also says "you're up to date" or why the check failed. */
    public static void check(final Activity a, final boolean manual) {
        if (busy) return;
        busy = true;
        if (manual) Toast.makeText(a, "Checking for updates…", Toast.LENGTH_SHORT).show();
        final Handler main = new Handler(Looper.getMainLooper());
        EXEC.execute(() -> {
            Release r = null;
            String problem = null;
            try {
                r = latest(fetchInfo(a.getApplicationContext()), currentVersion(a));
            } catch (Exception e) {
                problem = e.getClass().getSimpleName();
                AppLog.w("update", "check failed: " + problem);
            }
            final Release found = r;
            final String why = problem;
            main.post(() -> {
                busy = false;
                if (a.isFinishing()) return;
                if (found == null) {
                    if (manual) {
                        Toast.makeText(a, why != null ? "Couldn't check for updates (no internet?)"
                                : "You have the latest version (" + currentVersion(a) + ")", Toast.LENGTH_LONG).show();
                    }
                    return;
                }
                if (!manual && found.tag.equals(Store.skippedUpdate(a))) return;
                offer(a, found, manual);
            });
        });
    }

    /** "1.0.52" for this install. */
    static String currentVersion(Context c) {
        try {
            String v = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
            return v == null ? "0" : v;
        } catch (Exception e) {
            return "0";
        }
    }

    /** Compares "1.0.52"-style versions (also "v1.0.52"); positive when a is newer than b. */
    static int compare(String a, String b) {
        Matcher x = BUILD.matcher(a == null ? "" : a), y = BUILD.matcher(b == null ? "" : b);
        if (!x.find()) return -1;
        if (!y.find()) return 1;
        for (int i = 1; i <= 3; i++) {
            int d = Long.compare(Long.parseLong(x.group(i)), Long.parseLong(y.group(i)));
            if (d != 0) return d;
        }
        return 0;
    }

    /** The Worker's {@code /update} reply, trying each of its addresses in turn. */
    private static String fetchInfo(Context c) throws Exception {
        String base = Managed.WORKER_BASE.trim();
        if (base.isEmpty()) throw new Exception("No update server");
        Exception last = null;
        for (int n = 0; ; n++) {
            String url = Managed.onMirror(base + "/update", n);
            if (url == null) break;
            try {
                return Http.getString(c, url, UA);
            } catch (Exception e) {
                last = e;
            }
        }
        throw last != null ? last : new Exception("No update server");
    }

    /**
     * The release in a {@code /update} reply if it's newer than {@code current} and has an APK,
     * else null. Reply: {"version":"v1.0.60","name":…,"notes":…,"size":…,"sha256":…,"apk":"https://…"}.
     */
    static Release latest(String json, String current) throws Exception {
        JSONObject o = new JSONObject(json);
        String tag = o.optString("version", "");
        if (tag.isEmpty() || compare(tag, current) <= 0) return null;
        String apk = o.optString("apk", "");
        if (!apk.startsWith("https://")) return null;
        Release r = new Release();
        r.tag = tag;
        r.name = o.optString("name", tag);
        if (r.name.isEmpty()) r.name = tag;
        r.notes = cleanNotes(o.optString("notes", ""));
        r.apkUrl = apk;
        r.size = o.optLong("size", 0);
        String sha = o.optString("sha256", "");
        r.sha256 = sha.isEmpty() ? null : sha.toLowerCase(Locale.ROOT);
        return r;
    }

    private static final Pattern NOTE_ITEM =
            Pattern.compile("\\s*[*-]\\s+(.*?)(?:\\s+by\\s+@\\S+)?(?:\\s+in\\s+https?://\\S+)?\\s*");

    /**
     * Release notes cut down to plain lines for the update prompt: no links, @names, PR
     * numbers, server addresses, headings or "Full Changelog" line.
     */
    static String cleanNotes(String body) {
        StringBuilder out = new StringBuilder();
        if (body == null) return "";
        for (String line : body.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.contains("Full Changelog")) continue;
            Matcher m = NOTE_ITEM.matcher(line);
            boolean item = m.matches();
            String t = item ? m.group(1) : trimmed;
            if (t.contains("made their first contribution")) continue;
            t = t.replaceAll("https?://\\S+|\\S+\\.workers\\.dev\\S*|@[\\w-]+", "")
                 .replaceAll("\\s*\\([^)]*#\\d+[^)]*\\)|\\s*#\\d+", "")
                 .replaceAll("\\s{2,}", " ")
                 .replaceAll("^[\\s,;:-]+|[\\s,;:-]+$", "");
            if (t.isEmpty()) continue;
            if (out.length() > 0) out.append('\n');
            out.append(item ? "- " : "").append(t);
        }
        return out.toString();
    }

    private static void offer(final Activity a, final Release r, boolean manual) {
        String notes = r.notes;
        if (notes.length() > 900) notes = notes.substring(0, 900) + "…";
        StringBuilder msg = new StringBuilder("You have ").append(currentVersion(a)).append('.');
        if (r.size > 0) msg.append(" Download: ").append(PlayerActivity.formatBytes(r.size)).append('.');
        if (!notes.isEmpty()) msg.append("\n\nWhat's new:\n").append(notes);
        AlertDialog.Builder b = new AlertDialog.Builder(a)
                .setTitle("Update available: " + r.name)
                .setMessage(msg.toString())
                .setPositiveButton("Download", (d, w) -> openRelease(a, r))
                .setNeutralButton("Later", null);
        if (!manual) b.setNegativeButton("Skip this version", (d, w) -> Store.setSkippedUpdate(a, r.tag));
        b.show();
    }

    /** Opens the APK link in the browser; on devices without one (many TV boxes), shows the address. */
    private static void openRelease(final Activity a, final Release r) {
        final String url = r.apkUrl;
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            a.startActivity(i);
        } catch (Exception e) {
            new AlertDialog.Builder(a)
                    .setTitle("Download " + r.name)
                    .setMessage("This device has no web browser. Open this address in a downloader app, "
                            + "or on another device:\n\n" + url)
                    .setPositiveButton("OK", null)
                    .show();
        }
    }
}
