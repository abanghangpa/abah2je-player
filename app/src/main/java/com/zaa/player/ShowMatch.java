package com.zaa.player;

import java.text.Normalizer;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Do two rows that play the same link show the same thing? Some lists reuse one placeholder link
 * for several upcoming events ("FURY vs JOSHUA", "PFL MENA 12"), or one sports feed for each
 * match it carries. Only the names can tell those apart; tvg-id is not trusted either way.
 * (Pure Java.)
 */
public final class ShowMatch {

    private ShowMatch() {}

    private static final Pattern BRACKETS = Pattern.compile("\\[[^\\]]*\\]|\\([^)]*\\)|\\{[^}]*\\}");
    private static final Pattern TIME = Pattern.compile("\\b(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)\\b|\\b(\\d{1,2}):(\\d{2})\\b");
    private static final Pattern DATE = Pattern.compile(
            "\\b(jan|feb|mar|apr|may|jun|jul|aug|sep|sept|oct|nov|dec)[a-z]*\\.?\\s+(\\d{1,2})\\b");
    private static final Pattern VS = Pattern.compile("\\s(?:vs\\.?|v\\.?|x)\\s");
    private static final Pattern NOISE = Pattern.compile(
            "\\b(hd|fhd|uhd|sd|4k|\\d{3,4}p|hevc|h265|backup|live|in progress|ch|channel|stream|source|op|"
                    + "et|est|edt|pt|pst|cet|gmt|utc|wib|myt|today|tonight)\\b");
    private static final Set<String> TEAM_FILLER = new HashSet<>(java.util.Arrays.asList(
            "fc", "cf", "sc", "ac", "afc", "club", "the", "w", "women", "u21", "u23", "de", "cd"));

    /** Two names for one link: true when they look like the same channel or event. */
    public static boolean sameShow(String a, String b) {
        if (a == null || b == null) return true;
        if (a.equals(b)) return true;
        if (looksLikeLink(a) || looksLikeLink(b)) return true; // a row with no real name says nothing
        String la = fold(a), lb = fold(b);

        // 1. different day or kick-off more than 3 hours apart: different events
        int da = date(la), db = date(lb);
        if (da >= 0 && db >= 0 && da != db) return false;
        int ta = minutes(la), tb = minutes(lb);
        if (ta >= 0 && tb >= 0) {
            int diff = Math.abs(ta - tb);
            diff = Math.min(diff, 24 * 60 - diff);
            if (diff > 180) return false;
        }

        String ca = clean(la), cb = clean(lb);
        // 2. "A vs B": the same two teams, in either order
        String[] va = teams(ca), vb = teams(cb);
        if (va != null || vb != null) {
            if (va == null || vb == null) return false;
            Set<String> a1 = teamWords(va[0]), a2 = teamWords(va[1]);
            Set<String> b1 = teamWords(vb[0]), b2 = teamWords(vb[1]);
            return (fits(a1, b1) && fits(a2, b2)) || (fits(a1, b2) && fits(a2, b1));
        }
        // 3. anything else: one name fits inside the other ("TV2" in "TV2 Malaysia")
        Set<String> wa = words(ca), wb = words(cb);
        if (wa.isEmpty() || wb.isEmpty()) return true;
        return fits(wa, wb);
    }

    private static boolean looksLikeLink(String s) {
        String t = s.trim().toLowerCase(Locale.ROOT);
        return t.startsWith("http://") || t.startsWith("https://") || t.startsWith("rtmp");
    }

    /** Lower case, accents off ("Atlético" -> "atletico"). */
    static String fold(String s) {
        String n = Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        return n.toLowerCase(Locale.ROOT);
    }

    /** Day of year from "Dec 09", or -1. */
    static int date(String s) {
        Matcher m = DATE.matcher(s);
        if (!m.find()) return -1;
        String[] months = {"jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec"};
        String mon = m.group(1).substring(0, 3);
        for (int i = 0; i < 12; i++) {
            if (months[i].equals(mon)) return i * 31 + Integer.parseInt(m.group(2));
        }
        return -1;
    }

    /** Minutes after midnight from "3:45 PM" / "12:30 pm" / "20:00", or -1. */
    static int minutes(String s) {
        Matcher m = TIME.matcher(s);
        if (!m.find()) return -1;
        if (m.group(3) != null) {
            int h = Integer.parseInt(m.group(1)) % 12;
            if ("pm".equals(m.group(3))) h += 12;
            int min = m.group(2) != null ? Integer.parseInt(m.group(2)) : 0;
            return h * 60 + min;
        }
        int h = Integer.parseInt(m.group(4));
        return h < 24 ? h * 60 + Integer.parseInt(m.group(5)) : -1;
    }

    /** Name without [tags], (1080p), times, dates and quality/source words. */
    static String clean(String folded) {
        String s = BRACKETS.matcher(folded).replaceAll(" ");
        s = TIME.matcher(s).replaceAll(" ");
        s = DATE.matcher(s).replaceAll(" ");
        return s;
    }

    /** {"team a", "team b"} from the part of the name that holds "vs", or null. */
    static String[] teams(String cleaned) {
        for (String part : cleaned.split("\\s[|\\u2014\\u2013-]\\s|\\|")) {
            Matcher m = VS.matcher(" " + part + " ");
            if (m.find()) {
                String p = " " + part + " ";
                return new String[]{p.substring(0, m.start()), p.substring(m.end())};
            }
        }
        return null;
    }

    private static Set<String> teamWords(String side) {
        Set<String> out = new HashSet<>();
        for (String w : words(side)) {
            if (TEAM_FILLER.contains(w) || w.matches("\\d+")) continue; // "Real Madrid 2" = "Real Madrid 5"
            out.add(w);
        }
        return out;
    }

    static Set<String> words(String s) {
        String t = NOISE.matcher(s).replaceAll(" ");
        Set<String> out = new HashSet<>();
        for (String w : t.split("[^\\p{L}\\p{N}]+")) {
            if (w.isEmpty()) continue;
            out.add(w);
        }
        return out;
    }

    /** Every word of the shorter set is in the longer one (and neither is empty). */
    private static boolean fits(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) return a.isEmpty() && b.isEmpty();
        Set<String> small = a.size() <= b.size() ? a : b, big = small == a ? b : a;
        return big.containsAll(small);
    }
}
