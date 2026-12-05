package com.zaa.player;

import android.content.Context;
import android.content.SharedPreferences;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Daily screen-time limit (for kids). Counts only time spent actually watching; the count starts
 * again at midnight. When the day's time is used up the player locks until a parent enters the PIN
 * and adds time (or lifts the limit for the rest of the day).
 */
public final class ScreenTime {
    /** Limit choices in minutes; 0 = off. */
    public static final int[] CHOICES = {0, 30, 60, 90, 120, 180, 240};

    private static final String PREFS = "screentime";
    private static final String K_LIMIT = "limitMin";
    private static final String K_DAY = "day";
    private static final String K_USED = "usedMs";
    private static final String K_EXTRA = "extraMs";
    private static final String K_FREE = "freeToday";
    private static final String K_WARNED = "warned";

    private ScreenTime() {}

    private static SharedPreferences prefs(Context c) {
        SharedPreferences p = c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String today = new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date());
        if (!today.equals(p.getString(K_DAY, ""))) {
            p.edit().putString(K_DAY, today).putLong(K_USED, 0).putLong(K_EXTRA, 0)
                    .putBoolean(K_FREE, false).putBoolean(K_WARNED, false).apply();
        }
        return p;
    }

    public static int limitMinutes(Context c) {
        return prefs(c).getInt(K_LIMIT, 0);
    }

    public static void setLimitMinutes(Context c, int min) {
        prefs(c).edit().putInt(K_LIMIT, Math.max(0, min)).putBoolean(K_WARNED, false).apply();
    }

    public static boolean enabled(Context c) {
        return limitMinutes(c) > 0;
    }

    public static long usedMs(Context c) {
        return prefs(c).getLong(K_USED, 0);
    }

    /** Adds watched time. */
    public static void addUsed(Context c, long ms) {
        if (ms <= 0 || !enabled(c)) return;
        SharedPreferences p = prefs(c);
        p.edit().putLong(K_USED, p.getLong(K_USED, 0) + ms).apply();
    }

    /** Time left today; Long.MAX_VALUE when there's no limit (or it was lifted for today). */
    public static long remainingMs(Context c) {
        SharedPreferences p = prefs(c);
        int limit = p.getInt(K_LIMIT, 0);
        if (limit <= 0 || p.getBoolean(K_FREE, false)) return Long.MAX_VALUE;
        return limit * 60_000L + p.getLong(K_EXTRA, 0) - p.getLong(K_USED, 0);
    }

    public static boolean isUp(Context c) {
        return remainingMs(c) <= 0;
    }

    /** Parent gives more time today. */
    public static void addExtra(Context c, long ms) {
        SharedPreferences p = prefs(c);
        long extra = p.getLong(K_EXTRA, 0) + ms;
        // if the time was already over, the extra counts from now, not from when it ran out
        long over = -remainingMs(c);
        if (over > 0) extra += over;
        p.edit().putLong(K_EXTRA, extra).putBoolean(K_WARNED, false).apply();
    }

    /** Parent lifts the limit until midnight. */
    public static void freeForToday(Context c) {
        prefs(c).edit().putBoolean(K_FREE, true).apply();
    }

    /** True once per stretch, when 5 minutes or less are left. */
    public static boolean shouldWarn(Context c) {
        long left = remainingMs(c);
        if (left == Long.MAX_VALUE || left > 5 * 60_000L || left <= 0) return false;
        SharedPreferences p = prefs(c);
        if (p.getBoolean(K_WARNED, false)) return false;
        p.edit().putBoolean(K_WARNED, true).apply();
        return true;
    }

    public static String label(int min) {
        if (min <= 0) return "Off";
        if (min < 60) return min + " min";
        if (min % 60 == 0) return (min / 60) + (min == 60 ? " hour" : " hours");
        return (min / 60) + "½ hours";
    }

    public static String formatMs(long ms) {
        long min = Math.max(0, ms) / 60_000L;
        if (min < 60) return min + " min";
        return (min / 60) + " h " + (min % 60) + " min";
    }
}
