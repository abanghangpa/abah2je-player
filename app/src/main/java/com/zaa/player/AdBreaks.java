package com.zaa.player;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the ad breaks a live HLS channel marks in its playlist (SCTE-35 cues), so the player can
 * mute them. Pure Java, no Android deps.
 *
 * Supported markers:
 *  #EXT-X-CUE-OUT[:30 | :DURATION=30] … #EXT-X-CUE-IN
 *  #EXT-X-CUE-OUT-CONT:ElapsedTime=10,Duration=30   (or "10/30": break already running)
 *  #EXT-X-DATERANGE with SCTE35-OUT (+ DURATION / PLANNED-DURATION), ended by SCTE35-IN
 *
 * Times are in microseconds from the start of the playlist (the same clock as
 * {@code Segment.relativeStartTimeUs} and the player's position in a live window).
 */
public final class AdBreaks {

    /** A break with no end marker yet is assumed to last at most this long. */
    public static final long MAX_OPEN_BREAK_US = 300_000_000L;

    private static final Pattern NUMBER = Pattern.compile("(\\d+(?:\\.\\d+)?)");
    private static final Pattern ATTR = Pattern.compile("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)");
    private static final Pattern ISO = Pattern.compile(
            "(\\d{4})-(\\d{2})-(\\d{2})T(\\d{2}):(\\d{2}):(\\d{2})(\\.\\d+)?(Z|[+-]\\d{2}:?\\d{2})?");

    private AdBreaks() {}

    /**
     * @param tags          every tag line of the media playlist, in order (Media3 keeps them all)
     * @param segStartUs    start of each segment, relative to the playlist start
     * @param playlistEndUs end of the last segment, relative to the playlist start
     * @param startWallUs   wall-clock time of the playlist start (EXT-X-PROGRAM-DATE-TIME), in
     *                      microseconds since 1970, or a negative value if unknown
     * @return breaks as {startUs, endUs} pairs, in playlist order
     */
    public static List<long[]> find(List<String> tags, long[] segStartUs, long playlistEndUs, long startWallUs) {
        List<long[]> out = new ArrayList<>();
        if (tags == null || segStartUs == null) return out;

        int extinf = 0;
        for (String t : tags) if (t.startsWith("#EXTINF")) extinf++;
        // a delta update can hold fewer #EXTINF lines than segments: line the newest ones up
        int seg = Math.max(0, segStartUs.length - extinf);

        long openStart = -1, openEnd = -1;
        Map<String, Long> openRanges = new HashMap<>();
        for (String t : tags) {
            String u = t.toUpperCase(Locale.ROOT);
            if (u.startsWith("#EXTINF")) {
                seg++;
            } else if (u.startsWith("#EXT-X-CUE-OUT-CONT")) {
                if (openStart < 0) {
                    long[] ed = elapsedAndDuration(t);
                    long here = startOf(seg, segStartUs, playlistEndUs);
                    openStart = Math.max(0, here - ed[0]);
                    openEnd = ed[1] > 0 ? here - ed[0] + ed[1] : -1;
                }
            } else if (u.startsWith("#EXT-X-CUE-OUT")) {
                if (openStart >= 0) close(out, openStart, openEnd, startOf(seg, segStartUs, playlistEndUs));
                openStart = startOf(seg, segStartUs, playlistEndUs);
                long d = durationOf(t);
                openEnd = d > 0 ? openStart + d : -1;
            } else if (u.startsWith("#EXT-X-CUE-IN")) {
                if (openStart >= 0) close(out, openStart, openEnd, startOf(seg, segStartUs, playlistEndUs));
                openStart = openEnd = -1;
            } else if (u.startsWith("#EXT-X-DATERANGE") && startWallUs >= 0) {
                dateRange(t, startWallUs, out, openRanges);
            }
        }
        if (openStart >= 0) {
            long end = openEnd > 0 ? openEnd : openStart + MAX_OPEN_BREAK_US;
            out.add(new long[]{openStart, end});
        }
        for (Long start : openRanges.values()) out.add(new long[]{start, start + MAX_OPEN_BREAK_US});
        return out;
    }

    /** The break covering {@code positionUs}, or null. */
    public static long[] at(List<long[]> breaks, long positionUs) {
        if (breaks == null) return null;
        for (long[] b : breaks) if (positionUs >= b[0] && positionUs < b[1]) return b;
        return null;
    }

    private static void close(List<long[]> out, long start, long plannedEnd, long cueIn) {
        long end = cueIn > start ? cueIn : (plannedEnd > start ? plannedEnd : start);
        if (end > start) out.add(new long[]{start, end});
    }

    private static long startOf(int seg, long[] starts, long endUs) {
        return seg < starts.length ? starts[seg] : endUs;
    }

    /** "#EXT-X-CUE-OUT:30", "#EXT-X-CUE-OUT:DURATION=30.0" -> microseconds, or -1. */
    static long durationOf(String tag) {
        int colon = tag.indexOf(':');
        if (colon < 0) return -1;
        String rest = tag.substring(colon + 1);
        Map<String, String> a = attrs(rest);
        String d = a.containsKey("DURATION") ? a.get("DURATION") : rest;
        return seconds(d);
    }

    /** "#EXT-X-CUE-OUT-CONT:ElapsedTime=10,Duration=30" or ":10/30" -> {elapsedUs, durationUs}. */
    static long[] elapsedAndDuration(String tag) {
        int colon = tag.indexOf(':');
        if (colon < 0) return new long[]{0, -1};
        String rest = tag.substring(colon + 1);
        int slash = rest.indexOf('/');
        if (slash > 0 && !rest.contains("=")) {
            return new long[]{Math.max(0, seconds(rest.substring(0, slash))), seconds(rest.substring(slash + 1))};
        }
        Map<String, String> a = attrs(rest.toUpperCase(Locale.ROOT));
        long elapsed = a.containsKey("ELAPSEDTIME") ? seconds(a.get("ELAPSEDTIME")) : 0;
        long dur = a.containsKey("DURATION") ? seconds(a.get("DURATION")) : -1;
        return new long[]{Math.max(0, elapsed), dur};
    }

    private static void dateRange(String tag, long startWallUs, List<long[]> out, Map<String, Long> open) {
        Map<String, String> a = attrs(tag.substring(tag.indexOf(':') + 1));
        boolean isOut = a.containsKey("SCTE35-OUT");
        boolean isIn = a.containsKey("SCTE35-IN");
        if (!isOut && !isIn) return;
        long wall = isoToUs(a.get("START-DATE"));
        if (wall < 0) return;
        long start = wall - startWallUs;
        String id = a.containsKey("ID") ? a.get("ID") : "";
        if (isOut) {
            long d = a.containsKey("DURATION") ? seconds(a.get("DURATION"))
                    : a.containsKey("PLANNED-DURATION") ? seconds(a.get("PLANNED-DURATION")) : -1;
            if (d > 0) out.add(new long[]{start, start + d});
            else open.put(id, start);
        } else {
            Long s = open.remove(id);
            if (s != null && start > s) out.add(new long[]{s, start});
        }
    }

    private static Map<String, String> attrs(String s) {
        Map<String, String> m = new HashMap<>();
        Matcher x = ATTR.matcher(s);
        while (x.find()) {
            String v = x.group(2);
            if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) v = v.substring(1, v.length() - 1);
            m.put(x.group(1).toUpperCase(Locale.ROOT), v);
        }
        return m;
    }

    private static long seconds(String s) {
        if (s == null) return -1;
        Matcher m = NUMBER.matcher(s);
        if (!m.find()) return -1;
        try {
            return Math.round(Double.parseDouble(m.group(1)) * 1_000_000d);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** "2026-12-05T06:00:00.000Z" (or with +08:00) -> microseconds since 1970, or -1. */
    public static long isoToUs(String s) {
        if (s == null) return -1;
        Matcher m = ISO.matcher(s.trim());
        if (!m.matches()) return -1;
        Calendar c = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.US);
        c.clear();
        c.set(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)) - 1, Integer.parseInt(m.group(3)),
                Integer.parseInt(m.group(4)), Integer.parseInt(m.group(5)), Integer.parseInt(m.group(6)));
        long us = c.getTimeInMillis() * 1000L;
        if (m.group(7) != null) us += Math.round(Double.parseDouble("0" + m.group(7)) * 1_000_000d);
        String z = m.group(8);
        if (z != null && !z.equals("Z")) {
            String digits = z.substring(1).replace(":", "");
            long off = (Integer.parseInt(digits.substring(0, 2)) * 60L + Integer.parseInt(digits.substring(2))) * 60_000_000L;
            us += z.startsWith("+") ? -off : off;
        }
        return us;
    }
}
