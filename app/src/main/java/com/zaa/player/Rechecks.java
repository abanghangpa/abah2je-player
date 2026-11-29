package com.zaa.player;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Decides how often an offline channel is worth checking again (pure Java).
 * Live events (a match, a PPV) don't come back once they're over, so they get a short window;
 * normal channels are re-checked less and less often and finally left alone.
 */
public final class Rechecks {

    public static final long HOUR = 60 * 60 * 1000L;
    /** Event that played and then went offline: a few more checks, then it's over. */
    public static final int EVENT_CHECKS_AFTER_PLAYING = 3;
    /** Event never seen working (may not have started yet): keep checking this long. */
    public static final long EVENT_WAIT_TO_START = 24 * HOUR;
    /** Normal channels: stop re-checking after this long offline. */
    public static final long GIVE_UP_AFTER = 14 * 24 * HOUR;

    private static final Pattern TEAMS = Pattern.compile("(?i).+\\s(vs?\\.?|versus|-|@)\\s.+");
    private static final Pattern TIME = Pattern.compile("(^|[^0-9])([01]?[0-9]|2[0-3])[:h.][0-5][0-9]([^0-9]|$)");
    private static final Pattern DATE = Pattern.compile("(^|[^0-9])[0-3]?[0-9][/.-][01]?[0-9]([/.-][0-9]{2,4})?([^0-9]|$)");

    private Rechecks() {}

    /** Is this a one-off live event rather than a 24/7 channel? */
    public static boolean isEvent(Channel c) {
        String g = c.group == null ? "" : c.group.toLowerCase(Locale.ROOT);
        if (g.contains("event") || g.contains("ppv") || g.contains("pay per view") || g.contains("matches")
                || g.contains("fixtures") || g.contains("live sport") || g.contains("today")) {
            return true;
        }
        String n = c.name == null ? "" : c.name;
        String nl = n.toLowerCase(Locale.ROOT);
        if (nl.contains("ppv")) return true; // (not "event": e.g. "Sky Sports Main Event" is a normal channel)
        boolean vs = TEAMS.matcher(n).matches() && (nl.contains(" vs ") || nl.contains(" v ") || nl.contains(" vs. ")
                || nl.contains(" versus ") || nl.contains(" @ "));
        if (vs) return true;
        // "UFC 310 · 21:00", "Premier League 12/05": a time or date in the name
        return TIME.matcher(n).find() || (DATE.matcher(n).find() && !nl.matches(".*\\b(19|20)[0-9]{2}\\b.*"));
    }

    /**
     * Should an offline channel be checked again now?
     *
     * @param since      when it first went offline
     * @param lastCheck  last check time
     * @param fails      checks that found it offline in a row
     * @param wasOnline  it had been seen working before going offline
     */
    public static boolean isDue(boolean event, long since, long lastCheck, int fails, boolean wasOnline, long now) {
        if (isEnded(event, since, fails, wasOnline, now) || isGivenUp(event, since, now)) return false;
        return now - lastCheck >= interval(event, fails);
    }

    /** Waiting time before the next check: events hourly; others 1h, 2h, 4h, 8h, 16h, then daily. */
    public static long interval(boolean event, int fails) {
        if (event) return HOUR;
        int f = Math.max(1, fails);
        long h = 1L << Math.min(f - 1, 5); // 1, 2, 4, 8, 16, 32
        return Math.min(h, 24) * HOUR;
    }

    /** A live event that's over (or never started): hide it. */
    public static boolean isEnded(boolean event, long since, int fails, boolean wasOnline, long now) {
        if (!event) return false;
        if (wasOnline) return fails > EVENT_CHECKS_AFTER_PLAYING;
        return now - since >= EVENT_WAIT_TO_START;
    }

    /** A normal channel offline for so long that it isn't checked any more. */
    public static boolean isGivenUp(boolean event, long since, long now) {
        return !event && now - since >= GIVE_UP_AFTER;
    }
}
