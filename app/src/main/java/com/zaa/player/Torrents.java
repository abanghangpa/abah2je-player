package com.zaa.player;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.os.Build;

import java.io.File;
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

    static File dir(Context c) {
        return new File(c.getCacheDir(), "torrents");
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
                        : "Allow mobile data (now: Wi-Fi only)").toArray(new String[0]), (d, which) -> {
                    if (which == 0) setOn(a, false);
                    else setOnMobileData(a, !mobile);
                })
                .setNegativeButton("Close", null)
                .show();
    }
}
