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
import android.widget.ProgressBar;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Updates from the app's own GitHub releases (public repo, no login). Checks at most once a day
 * on start, or when asked in Settings. Android always asks the viewer to confirm the install:
 * apps can't update themselves silently.
 */
public final class Updater {

    static final String RELEASES = "https://api.github.com/repos/abanghangpa/abah2je-player/releases/latest";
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
                r = latest(currentVersion(a));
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

    /** The latest release if it's newer than {@code current} and has an APK, else null. */
    static Release latest(String current) throws Exception {
        JSONObject o = new JSONObject(getText(RELEASES));
        if (o.optBoolean("draft") || o.optBoolean("prerelease")) return null;
        String tag = o.optString("tag_name", "");
        if (compare(tag, current) <= 0) return null;
        JSONArray assets = o.optJSONArray("assets");
        if (assets == null) return null;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject as = assets.getJSONObject(i);
            String name = as.optString("name", "");
            if (!name.toLowerCase(Locale.ROOT).endsWith(".apk")) continue;
            Release r = new Release();
            r.tag = tag;
            r.name = o.optString("name", tag);
            r.notes = o.optString("body", "").trim();
            r.apkUrl = as.optString("browser_download_url");
            r.size = as.optLong("size", 0);
            String digest = as.optString("digest", "");
            if (digest.startsWith("sha256:")) r.sha256 = digest.substring(7).toLowerCase(Locale.ROOT);
            return r.apkUrl.startsWith("https://") ? r : null;
        }
        return null;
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
                .setPositiveButton("Update", (d, w) -> download(a, r))
                .setNeutralButton("Later", null);
        if (!manual) b.setNegativeButton("Skip this version", (d, w) -> Store.setSkippedUpdate(a, r.tag));
        b.show();
    }

    private static void download(final Activity a, final Release r) {
        if (Build.VERSION.SDK_INT >= 26 && !a.getPackageManager().canRequestPackageInstalls()) {
            // one-off per device: let abah2jer install updates
            new AlertDialog.Builder(a)
                    .setTitle("Allow updates")
                    .setMessage("Android needs your OK, once, for abah2jer to install its own updates.\n\n"
                            + "On the next screen turn on \"Allow from this source\", then come back and press Update again.")
                    .setPositiveButton("Open settings", (d, w) -> {
                        try {
                            a.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:" + a.getPackageName())));
                        } catch (Exception e) {
                            Toast.makeText(a, "Open Settings → Apps → abah2jer → Install unknown apps",
                                    Toast.LENGTH_LONG).show();
                        }
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }
        final ProgressBar bar = new ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        int pad = (int) (20 * a.getResources().getDisplayMetrics().density);
        bar.setPadding(pad, pad, pad, pad);
        final AlertDialog progress = new AlertDialog.Builder(a)
                .setTitle("Downloading " + r.name + "…")
                .setView(bar)
                .setCancelable(false)
                .show();
        final Handler main = new Handler(Looper.getMainLooper());
        EXEC.execute(() -> {
            File apk = null;
            String problem = null;
            try {
                File dir = new File(a.getExternalCacheDir() != null ? a.getExternalCacheDir() : a.getCacheDir(), "updates");
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                File[] old = dir.listFiles();
                if (old != null) for (File f : old) //noinspection ResultOfMethodCallIgnored
                    f.delete();
                apk = new File(dir, "abah2jer-" + r.tag + ".apk");
                fetch(r, apk, done -> main.post(() -> bar.setProgress(done)));
            } catch (Exception e) {
                problem = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                AppLog.w("update", "download failed: " + problem);
            }
            final File file = apk;
            final String why = problem;
            main.post(() -> {
                try {
                    progress.dismiss();
                } catch (Exception ignored) {
                }
                if (a.isFinishing()) return;
                if (why != null) {
                    Toast.makeText(a, "Update download failed: " + why, Toast.LENGTH_LONG).show();
                    return;
                }
                install(a, file);
            });
        });
    }

    interface Progress {
        void at(int perMille);
    }

    private static void fetch(Release r, File out, Progress p) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(r.apkUrl).openConnection();
        c.setConnectTimeout(15_000);
        c.setReadTimeout(30_000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "abah2jer-updater");
        int code = c.getResponseCode();
        if (code / 100 != 2) throw new Exception("server answered " + code);
        long total = r.size > 0 ? r.size : c.getContentLength();
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        try (InputStream in = c.getInputStream(); OutputStream os = new FileOutputStream(out)) {
            byte[] buf = new byte[64 * 1024];
            long done = 0;
            int n, last = -1;
            while ((n = in.read(buf)) != -1) {
                os.write(buf, 0, n);
                sha.update(buf, 0, n);
                done += n;
                if (total > 0) {
                    int pm = (int) Math.min(1000, done * 1000 / total);
                    if (pm != last) {
                        last = pm;
                        p.at(pm);
                    }
                }
            }
        } finally {
            c.disconnect();
        }
        if (r.sha256 != null) {
            StringBuilder hex = new StringBuilder();
            for (byte x : sha.digest()) hex.append(String.format(Locale.US, "%02x", x));
            if (!hex.toString().equals(r.sha256)) {
                //noinspection ResultOfMethodCallIgnored
                out.delete();
                throw new Exception("the file didn't match the release (damaged download)");
            }
        }
    }

    private static void install(Activity a, File apk) {
        try {
            Uri uri;
            Intent i = new Intent(Intent.ACTION_VIEW);
            if (Build.VERSION.SDK_INT >= 24) {
                uri = androidx.core.content.FileProvider.getUriForFile(a, a.getPackageName() + ".files", apk);
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } else {
                uri = Uri.fromFile(apk);
            }
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            AppLog.i("update", "opening the installer for " + apk.getName());
            a.startActivity(i);
        } catch (Exception e) {
            AppLog.w("update", "couldn't open the installer: " + e.getMessage());
            Toast.makeText(a, "Couldn't open the installer: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private static String getText(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10_000);
        c.setReadTimeout(15_000);
        c.setRequestProperty("Accept", "application/vnd.github+json");
        c.setRequestProperty("User-Agent", "abah2jer-updater");
        try {
            int code = c.getResponseCode();
            if (code / 100 != 2) throw new Exception("GitHub answered " + code);
            try (InputStream in = c.getInputStream()) {
                return new String(Http.readAll(in, 2 * 1024 * 1024), "UTF-8");
            }
        } finally {
            c.disconnect();
        }
    }
}
