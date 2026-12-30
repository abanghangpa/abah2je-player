package com.zaa.player;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * A TV stick has no battery for its clock: after it was unplugged it starts at some old date until it hears the
 * time from the internet. Until then every secure (https) connection is refused, because the server's certificate
 * looks like it comes from the future. Nothing is wrong with the playlists, the channels or the internet.
 */
final class WrongClock {

    private static final long DAY = 24 * 3600_000L;
    /** When this version was built (its version code counts the minutes since 2024-01-01). */
    static final long BUILT_AT = (BuildConfig.VERSION_CODE + 28_401_120L) * 60_000L;

    private WrongClock() {}

    /** The clock is certainly wrong: it says a date before this version of the app existed. */
    static boolean behind() {
        return behind(System.currentTimeMillis());
    }

    static boolean behind(long now) {
        return now < BUILT_AT - DAY;
    }

    /** The server's certificate was refused for its dates: usually the clock here is wrong. */
    static boolean blamedFor(Throwable e) {
        for (int i = 0; e != null && i < 10; i++, e = e.getCause()) {
            if (e instanceof java.security.cert.CertificateNotYetValidException
                    || e instanceof java.security.cert.CertificateExpiredException) return true;
        }
        return false;
    }

    /** "1 Jan 2023": the date this device thinks it is. */
    static String today() {
        return new SimpleDateFormat("d MMM yyyy", Locale.US).format(new Date());
    }

    /** Milliseconds that keep counting evenly when the clock is set: for measuring how long something took. */
    static long ticks() {
        return System.nanoTime() / 1_000_000L;
    }

    /** Runs {@code then} (on the main thread) each time the device's clock is set. Undo with unregisterReceiver. */
    static BroadcastReceiver whenSet(Context c, final Runnable then) {
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                then.run();
            }
        };
        c.registerReceiver(r, new IntentFilter(Intent.ACTION_TIME_CHANGED));
        return r;
    }
}
