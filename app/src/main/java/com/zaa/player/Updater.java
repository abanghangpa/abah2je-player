package com.zaa.player;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Updates from the Worker ({@link Managed#WORKER_BASE}, then its mirrors): {@code /update} says
 * what the latest version is and {@code /apk} serves its APK. The Worker reads the releases on the
 * server, so the app never talks to where they're kept. Checks at most once a day on start, or when
 * asked in Settings, and tells the viewer when there's a newer version.
 *
 * <p>"Download" fetches the APK inside the app, through the same connection as the check (which
 * gets past networks that block the Worker's address in the browser), checks its size and
 * SHA-256, and hands it to Android's installer. Only if that fails does it fall back to opening
 * the link in the browser.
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
            // "> " lines: the notice for versions that can't update in the app (see build.yml)
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith(">")
                    || trimmed.contains("Full Changelog")) continue;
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
                .setPositiveButton("Download", (d, w) -> download(a, r))
                .setNeutralButton("Later", null);
        if (!manual) b.setNegativeButton("Skip this version", (d, w) -> Store.setSkippedUpdate(a, r.tag));
        b.show();
    }

    // ---- In-app download + install ----

    private static boolean downloading;

    /** Downloads the APK in the app (with a progress box), then opens Android's installer. */
    private static void download(final Activity a, final Release r) {
        if (downloading) return;
        downloading = true;
        final Context app = a.getApplicationContext();
        final int pad = (int) (20 * a.getResources().getDisplayMetrics().density);
        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad, pad, pad / 2);
        final ProgressBar bar = new ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        bar.setIndeterminate(r.size <= 0);
        final TextView label = new TextView(a);
        label.setText("Starting…");
        label.setPadding(0, pad / 2, 0, 0);
        box.addView(bar);
        box.addView(label);
        final boolean[] cancelled = {false};
        final AlertDialog dlg = new AlertDialog.Builder(a)
                .setTitle("Downloading " + r.name)
                .setView(box)
                .setCancelable(false)
                .setNegativeButton("Cancel", (d, w) -> cancelled[0] = true)
                .show();
        final Handler main = new Handler(Looper.getMainLooper());
        EXEC.execute(() -> {
            File apk = null;
            String problem = null;
            try {
                apk = fetchApk(app, r, cancelled, (done, total) -> main.post(() -> {
                    if (total > 0) {
                        bar.setIndeterminate(false);
                        bar.setProgress((int) (done * 1000 / total));
                        label.setText(PlayerActivity.formatBytes(done) + " of " + PlayerActivity.formatBytes(total));
                    } else {
                        label.setText(PlayerActivity.formatBytes(done));
                    }
                }));
            } catch (Exception e) {
                problem = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                AppLog.w("update", "download failed: " + e);
            }
            final File got = apk;
            final String why = problem;
            main.post(() -> {
                downloading = false;
                try { dlg.dismiss(); } catch (Exception ignored) {}
                if (cancelled[0] || a.isFinishing()) return;
                if (got != null) {
                    install(a, got);
                } else {
                    new AlertDialog.Builder(a)
                            .setTitle("Download didn't finish")
                            .setMessage("The update couldn't be downloaded (" + why + ").\n\n"
                                    + "Try again, or open the download in the browser instead.")
                            .setPositiveButton("Try again", (d, w) -> download(a, r))
                            .setNeutralButton("Use browser", (d, w) -> openRelease(a, r))
                            .setNegativeButton("Cancel", null)
                            .show();
                }
            });
        });
    }

    interface Progress {
        void on(long done, long total);
    }

    /** Where the update is saved: private cache on Android 7+, else app-specific external cache (the
     *  old installers can only open file:// links they're allowed to read). */
    private static File updatesDir(Context c) {
        File base = Build.VERSION.SDK_INT >= 24 ? c.getCacheDir() : c.getExternalCacheDir();
        if (base == null) base = c.getCacheDir();
        File dir = new File(base, "updates");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return dir;
    }

    static File fetchApk(Context c, Release r, boolean[] cancelled, Progress p) throws Exception {
        File dir = updatesDir(c);
        File[] old = dir.listFiles();
        if (old != null) for (File f : old) //noinspection ResultOfMethodCallIgnored
            f.delete();
        String safe = r.tag.replaceAll("^[vV]", "").replaceAll("[^\\w.-]", "");
        File part = new File(dir, "abah2jer-" + safe + ".apk.part");
        File out = new File(dir, "abah2jer-" + safe + ".apk");
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        Exception last = null;
        String base = Managed.WORKER_BASE.trim();
        for (int n = 0; ; n++) {
            String url = r.apkUrl.startsWith(base) && !base.isEmpty() ? Managed.onMirror(r.apkUrl, n)
                    : (n == 0 ? r.apkUrl : null);
            if (url == null) break;
            md.reset();
            long done = 0;
            try (InputStream in = Http.open(c, url, UA); OutputStream os = new FileOutputStream(part)) {
                byte[] buf = new byte[64 * 1024];
                long lastTick = 0;
                int k;
                while ((k = in.read(buf)) != -1) {
                    if (cancelled[0]) throw new IOException("cancelled");
                    os.write(buf, 0, k);
                    md.update(buf, 0, k);
                    done += k;
                    long now = System.currentTimeMillis();
                    if (now - lastTick > 200) {
                        lastTick = now;
                        p.on(done, r.size);
                    }
                }
                p.on(done, r.size);
            } catch (Exception e) {
                if (cancelled[0]) throw e;
                last = e;
                continue;
            }
            if (r.size > 0 && done != r.size) {
                last = new IOException("incomplete download");
                continue;
            }
            if (r.sha256 != null && !r.sha256.equals(hex(md.digest()))) {
                last = new IOException("file check failed");
                continue;
            }
            if (!part.renameTo(out)) throw new IOException("couldn't save the file");
            if (Build.VERSION.SDK_INT < 24) {
                //noinspection ResultOfMethodCallIgnored
                out.setReadable(true, false);
            }
            return out;
        }
        //noinspection ResultOfMethodCallIgnored
        part.delete();
        throw last != null ? last : new IOException("no download address");
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format(Locale.ROOT, "%02x", x & 0xff));
        return sb.toString();
    }

    /** Opens Android's installer on the downloaded APK, asking first for "Install unknown apps" if needed. */
    private static void install(final Activity a, final File apk) {
        if (Build.VERSION.SDK_INT >= 26 && !a.getPackageManager().canRequestPackageInstalls()) {
            new AlertDialog.Builder(a)
                    .setTitle("Allow installing the update")
                    .setMessage("The update is downloaded. To install it, allow abah2jer to install apps:\n\n"
                            + "1. Tap Open settings and turn on \"Allow from this source\".\n"
                            + "2. Come back and tap Install.")
                    .setCancelable(false)
                    .setPositiveButton("Open settings", (d, w) -> {
                        try {
                            a.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:" + a.getPackageName())));
                        } catch (Exception e) {
                            Toast.makeText(a, "Open Settings > Apps > abah2jer > Install unknown apps",
                                    Toast.LENGTH_LONG).show();
                        }
                        // ask again when they come back
                        new Handler(Looper.getMainLooper()).postDelayed(() -> {
                            if (!a.isFinishing()) installPrompt(a, apk);
                        }, 600);
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }
        launchInstaller(a, apk);
    }

    /** Shown behind Settings, so it's waiting when the viewer comes back. */
    private static void installPrompt(final Activity a, final File apk) {
        new AlertDialog.Builder(a)
                .setTitle("Install the update")
                .setMessage("Tap Install once \"Allow from this source\" is on.")
                .setCancelable(false)
                .setPositiveButton("Install", (d, w) -> install(a, apk))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private static void launchInstaller(Activity a, File apk) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            if (Build.VERSION.SDK_INT >= 24) {
                Uri uri = FileProvider.getUriForFile(a, a.getPackageName() + ".files", apk);
                i.setDataAndType(uri, "application/vnd.android.package-archive");
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } else {
                i.setDataAndType(Uri.fromFile(apk), "application/vnd.android.package-archive");
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            a.startActivity(i);
        } catch (Exception e) {
            AppLog.w("update", "installer failed: " + e);
            new AlertDialog.Builder(a)
                    .setTitle("Couldn't open the installer")
                    .setMessage("The update was downloaded but this device wouldn't open it for installing ("
                            + e.getClass().getSimpleName() + ").")
                    .setPositiveButton("OK", null)
                    .show();
        }
    }

    /**
     * Opens the APK link in a browser. Many TV boxes have none, only a system stand-in that accepts
     * every link and says "no app can open this" (so startActivity doesn't fail): there, and when
     * nothing at all takes the link, show the address instead.
     */
    private static void openRelease(final Activity a, final Release r) {
        final String url = r.apkUrl;
        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        i.addCategory(Intent.CATEGORY_BROWSABLE);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (hasBrowser(a, i)) {
            try {
                a.startActivity(i);
                return;
            } catch (Exception ignored) {
                // fall through to the address
            }
        }
        new AlertDialog.Builder(a)
                .setTitle("Download " + r.name)
                .setMessage("This device has no web browser. Open this address in a downloader app, "
                        + "or on another device:\n\n" + url)
                .setPositiveButton("OK", null)
                .show();
    }

    /** True when a real app (not Android TV's "no app" stand-in) would open this link. */
    static boolean hasBrowser(Context c, Intent i) {
        try {
            for (ResolveInfo ri : c.getPackageManager().queryIntentActivities(i, 0)) {
                if (ri.activityInfo != null && isRealHandler(ri.activityInfo.packageName)) return true;
            }
        } catch (Exception ignored) {
            // can't tell: show the address
        }
        return false;
    }

    /** Handlers that only say "no app can do this": the TV framework stubs and the system chooser. */
    static boolean isRealHandler(String pkg) {
        return pkg != null && !pkg.isEmpty() && !pkg.equals("android") && !pkg.contains("frameworkpackagestubs");
    }
}
