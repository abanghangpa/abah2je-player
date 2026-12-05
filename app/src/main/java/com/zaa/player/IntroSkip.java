package com.zaa.player;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Skip intro / skip credits for episodes (pure Java). The viewer marks where a show's intro
 * starts and ends, and where its credits start, once; every other episode of the show then
 * offers "Skip intro" and "Skip credits" at those points.
 *
 * Marks are kept per show, worked out from the episode title ("Show S01E02", "Show 1x02",
 * "Show Episode 2", "Show Ep 2", "Show Episod 2"). Titles without an episode number get none.
 */
public final class IntroSkip {

    /** Marks for a show, in milliseconds; -1 = not set. creditsFromEndMs counts back from the end. */
    public static final class Marks {
        public long introStartMs = -1, introEndMs = -1, creditsFromEndMs = -1;

        public boolean hasIntro() {
            return introEndMs > 0 && introEndMs > Math.max(0, introStartMs);
        }

        public boolean hasCredits() {
            return creditsFromEndMs > 0;
        }

        public boolean isEmpty() {
            return introStartMs < 0 && introEndMs < 0 && creditsFromEndMs < 0;
        }

        public String encode() {
            return introStartMs + "," + introEndMs + "," + creditsFromEndMs;
        }

        public static Marks decode(String s) {
            Marks m = new Marks();
            if (s == null) return m;
            String[] p = s.split(",");
            try {
                if (p.length > 0) m.introStartMs = Long.parseLong(p[0].trim());
                if (p.length > 1) m.introEndMs = Long.parseLong(p[1].trim());
                if (p.length > 2) m.creditsFromEndMs = Long.parseLong(p[2].trim());
            } catch (NumberFormatException ignored) {
            }
            return m;
        }
    }

    /** What the button should offer right now. */
    public static final int NONE = 0, SKIP_INTRO = 1, SKIP_CREDITS = 2;

    /** Ignore anything this short: live channels and clips aren't episodes. */
    public static final long MIN_EPISODE_MS = 5 * 60_000L;

    private static final Pattern[] EPISODE = {
            Pattern.compile("(?i)[\\s._\\-\\[(]*\\bS(\\d{1,2})[\\s._]*E(\\d{1,4})\\b.*$"),
            Pattern.compile("(?i)[\\s._\\-\\[(]*\\b(\\d{1,2})x(\\d{2,4})\\b.*$"),
            Pattern.compile("(?i)[\\s._\\-\\[(]*\\b(?:episode|episod|eps?)\\.?\\s*(\\d{1,4})\\b.*$"),
    };

    private IntroSkip() {}

    /** "Show Name S01E05 - Title" -> "show name"; null when the title has no episode number. */
    public static String showKey(String title) {
        if (title == null) return null;
        for (Pattern p : EPISODE) {
            Matcher m = p.matcher(title);
            if (m.find() && m.start() > 0) {
                String show = title.substring(0, m.start())
                        .replaceAll("[._]+", " ")
                        .replaceAll("[\\s\\-:|]+$", "")
                        .replaceAll("\\s+", " ")
                        .trim()
                        .toLowerCase(Locale.ROOT);
                return show.isEmpty() ? null : show;
            }
        }
        return null;
    }

    /** Which button to show at {@code positionMs} of an episode {@code durationMs} long. */
    public static int offer(Marks m, long positionMs, long durationMs) {
        if (m == null || durationMs < MIN_EPISODE_MS) return NONE;
        if (m.hasIntro()) {
            long from = Math.max(0, m.introStartMs);
            // stop offering a couple of seconds before the end so the button doesn't flash
            if (positionMs >= from && positionMs < m.introEndMs - 2_000) return SKIP_INTRO;
        }
        if (m.hasCredits()) {
            long from = durationMs - m.creditsFromEndMs;
            if (from > durationMs / 2 && positionMs >= from && positionMs < durationMs - 1_000) return SKIP_CREDITS;
        }
        return NONE;
    }
}
