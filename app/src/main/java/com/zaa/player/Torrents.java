package com.zaa.player;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.os.Build;

import java.util.Arrays;

/** Home Theatre's torrent switch: off until the viewer turns it on, and Wi-Fi only unless they say so. */
final class Torrents {

    private Torrents() {}

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("theatre", Context.MODE_PRIVATE);
    }

    /** The engine needs Android 7 and an ARM processor (nearly every phone and TV box). */
    static boolean supported() {
        if (Build.VERSION.SDK_INT < 24) return false;
        for (String abi : Build.SUPPORTED_ABIS) if (abi.equals("arm64-v8a") || abi.equals("armeabi-v7a")) return true;
        return false;
    }

    static boolean on(Context c) {
        return supported() && prefs(c).getBoolean("torrents", false);
    }

    static void setOn(Context c, boolean on) {
        prefs(c).edit().putBoolean("torrents", on).apply();
    }

    static boolean onMobileData(Context c) {
        return prefs(c).getBoolean("torrentsMobile", false);
    }

    static void setOnMobileData(Context c, boolean on) {
        prefs(c).edit().putBoolean("torrentsMobile", on).apply();
    }

    /** Why a torrent mustn't run right now, or null. */
    @SuppressWarnings("deprecation")
    static String refusal(Context c) {
        if (!on(c)) return "Torrents are off. Turn them on in Home Theatre → ⚙ → Torrents.";
        if (onMobileData(c)) return null;
        ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
        return cm != null && cm.isActiveNetworkMetered()
                ? "Torrents only play on Wi-Fi. To allow mobile data: Home Theatre → ⚙ → Torrents." : null;
    }

    /** What this device can play, for choosing the first torrent. {@code cap} is the viewer's own limit. */
    static TorrentPick.Fit fit(Context c, int cap) {
        TorrentPick.Fit f = new TorrentPick.Fit();
        f.maxHeight = Math.min(1080, cap); // 4K needs more than most connections give; it's still in the list
        f.hevc = decodes("video/hevc", 0);
        f.hevc10 = decodes("video/hevc", android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10);
        f.av1 = decodes("video/av01", 0);
        for (TorrentStorage.Place p : TorrentStorage.places(c)) f.freeBytes = f.freeBytes == Long.MAX_VALUE ? p.free : Math.max(f.freeBytes, p.free);
        java.io.File sections = TorrentStorage.bestForSections(c);
        f.sections = sections != null
                && TorrentStorage.free(c, sections) - TorrentEngine.SPARE_BYTES >= TorrentRoll.leastRoom();
        return f;
    }

    /** @param profile one it must have, or 0 */
    private static boolean decodes(String type, int profile) {
        try {
            for (android.media.MediaCodecInfo i : new android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (i.isEncoder()) continue;
                String name = i.getName().toLowerCase(java.util.Locale.ROOT); // software ones are too slow for films
                if (name.startsWith("omx.google.") || name.startsWith("c2.android.") || name.startsWith("c2.google.")) continue;
                for (String t : i.getSupportedTypes()) {
                    if (t.equalsIgnoreCase(type) && i.getCapabilitiesForType(t).getVideoCapabilities().isSizeSupported(1920, 1080)) {
                        if (profile == 0) return true;
                        for (android.media.MediaCodecInfo.CodecProfileLevel l : i.getCapabilitiesForType(t).profileLevels) {
                            if (l.profile == profile) return true;
                        }
                    }
                }
            }
            return false;
        } catch (RuntimeException e) { // some boxes' lists are broken: don't rule anything out
            return true;
        }
    }

    /** Says what torrents involve, and turns them on if the viewer agrees. */
    static void askTurnOn(Activity a, final Runnable then) {
        if (!supported()) {
            new TvDialog(a).setTitle("Torrents")
                    .setMessage("The torrent player needs Android 7 or later and an ARM processor, "
                            + "which this device doesn't have.")
                    .setPositiveButton("OK", null).show();
            return;
        }
        new TvDialog(a)
                .setTitle("Turn on torrents?")
                .setMessage("Torrents come straight from other people's devices, so no debrid account is needed. But:\n\n"
                        + "• Others can see your internet (IP) address.\n"
                        + "• While you watch, this device also sends parts of the film to others.\n"
                        + "• Sharing films without the right to is illegal in many countries. Only play what you're "
                        + "allowed to.\n"
                        + "• The film is kept on this device while you watch, then deleted, so it needs that much "
                        + "free space.\n\n"
                        + "Wi-Fi only, unless you allow mobile data.")
                .setPositiveButton("Turn on", (d, w) -> {
                    setOn(a, true);
                    AppLog.i("torrent", "turned on");
                    then.run();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** The settings, from Home Theatre's add-on menu. */
    static void showMenu(final Activity a) {
        if (!on(a)) {
            askTurnOn(a, () -> showMenu(a));
            return;
        }
        final boolean mobile = onMobileData(a);
        new TvDialog(a)
                .setTitle("Torrents")
                .setItems(Arrays.asList("Turn off torrents", mobile ? "Use Wi-Fi only (now: mobile data too)"
                        : "Allow mobile data (now: Wi-Fi only)", "Storage…").toArray(new String[0]), (d, which) -> {
                    if (which == 0) setOn(a, false);
                    else if (which == 1) setOnMobileData(a, !mobile);
                    else showStorage(a);
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private static void showStorage(final Activity a) {
        new Thread(() -> {
            final String now = TorrentStorage.describe(a.getApplicationContext());
            final boolean canMove = TorrentStorage.canMove(a.getApplicationContext());
            a.runOnUiThread(() -> {
                if (a.isFinishing()) return;
                android.app.AlertDialog.Builder box = new TvDialog(a)
                        .setTitle("Storage")
                        .setMessage(now + "\n\nA film is kept on the one with the most room while you watch, then deleted. "
                                + "If it doesn't fit, it's kept in sections, and each is deleted once you've seen it."
                                + (canMove ? "\n\nTo move the app: Move app → Storage used → Change. The names differ a little "
                                + "between devices." : ""))
                        .setPositiveButton("OK", null);
                box.setNegativeButton("Test the space", (d, w) -> testSpace(a));
                if (canMove) box.setNeutralButton("Move app", (d, w) -> openAppSettings(a));
                box.show();
            });
        }, "torrent-storage").start();
    }

    private static void testSpace(final Activity a) {
        android.widget.Toast.makeText(a, "Testing…", android.widget.Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            final String found = TorrentStorage.test(a.getApplicationContext());
            a.runOnUiThread(() -> {
                if (!a.isFinishing()) new TvDialog(a).setTitle("Space test").setMessage(found).setPositiveButton("OK", null).show();
            });
        }, "space-test").start();
    }

    private static void openAppSettings(Activity a) {
        try {
            a.startActivity(new android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.fromParts("package", a.getPackageName(), null)));
        } catch (RuntimeException e) { // some boxes have no such screen
            android.widget.Toast.makeText(a, "Open the device's Settings → Apps → abah2jer", android.widget.Toast.LENGTH_LONG).show();
        }
    }
}
