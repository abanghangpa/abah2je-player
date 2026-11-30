package com.zaa.player;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the upstream lists a playlist came from. Some collectors strip the key lines but publish
 * a companion file next to the list that reveals each channel's origin:
 * <pre>
 * Name: ASTRO DAEBAK
 * URL: https://…/linear/5211/default_primary.mpd
 * Source: https://raw.githubusercontent.com/…/MYTV.m3u
 * </pre>
 * The upstream often keeps the keys (see {@link Dedupe#shareKeys}), so the player can fetch them
 * itself when a stripped list can't play a channel (pure Java).
 */
public final class Upstreams {

    private static final Pattern URL_LINE =
            Pattern.compile("(?im)^\\s*URL\\s*:\\s*(\\S+)\\s*$");
    private static final Pattern SOURCE_LINE =
            Pattern.compile("(?im)^\\s*Source\\s*:\\s*(\\S+)\\s*$");

    private Upstreams() {}

    /** Where the companion file with the source hints lives, or null when there is none. */
    public static String companionUrl(String listUrl) {
        String base = listUrl;
        int cut = base.length();
        for (char c : new char[]{'?', '#'}) {
            int i = base.indexOf(c);
            if (i >= 0 && i < cut) cut = i;
        }
        base = base.substring(0, cut);
        String l = base.toLowerCase(Locale.ROOT);
        if (l.endsWith(".m3u8")) return base.substring(0, base.length() - 5) + ".txt";
        if (l.endsWith(".m3u")) return base.substring(0, base.length() - 4) + ".txt";
        return base + ".txt";
    }

    /** channel URL -> upstream list URL, from the companion file's text. */
    public static Map<String, String> parse(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        if (text == null) return out;
        // The nearest URL line above each Source line belongs to the same entry
        String[] lines = text.split("\n");
        String url = null;
        for (String line : lines) {
            Matcher u = URL_LINE.matcher(line);
            if (u.matches()) {
                url = strip(u.group(1));
                continue;
            }
            Matcher s = SOURCE_LINE.matcher(line);
            if (s.matches() && url != null) {
                String src = strip(s.group(1));
                if (!src.isEmpty() && !src.equals(url)) out.put(url, src);
            }
        }
        return out;
    }

    /** Kodi-style "|user-agent=…" suffixes are not part of the stream URL. */
    private static String strip(String url) {
        int bar = url.indexOf('|');
        return (bar >= 0 ? url.substring(0, bar) : url).trim();
    }
}
