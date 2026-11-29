package com.tonton.player;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Collapses duplicate channels (pure Java). */
public final class Dedupe {

    /** Channel names the user said must never be merged (set from the player menu). */
    public static volatile Set<String> neverMerge = new java.util.HashSet<>();

    private Dedupe() {}

    /**
     * Two channels merge only when this key is equal: same name AND same country AND same
     * channel ID (when the playlist gives one). Anything unclear keeps them apart.
     */
    public static String mergeKey(Channel c) {
        String n = nameKey(c);
        if (n.isEmpty() || neverMerge.contains(n)) return null;
        String id = normId(c.tvgId);
        return n + "|" + region(c) + "|" + id;
    }

    /** "CNN.us" -> "cnn.us"; "A.and.E.HD.East.us2@SD" -> "a.and.e.hd.east.us2"; null -> "". */
    static String normId(String tvgId) {
        if (tvgId == null) return "";
        String t = tvgId.trim().toLowerCase(java.util.Locale.ROOT);
        int at = t.indexOf('@');
        if (at >= 0) t = t.substring(0, at);
        return t;
    }

    /**
     * Country/context: the repo list a channel came from ("Malaysia · News" -> "malaysia"),
     * otherwise the country ending of its ID ("CNN.us" -> "us", "x.us2" -> "us"), otherwise "".
     */
    static String region(Channel c) {
        if (c.group != null) {
            int i = c.group.indexOf(" · ");
            if (i > 0) return "l:" + c.group.substring(0, i).trim().toLowerCase(java.util.Locale.ROOT);
        }
        String id = normId(c.tvgId);
        int dot = id.lastIndexOf('.');
        if (dot >= 0 && dot < id.length() - 1) {
            String tail = id.substring(dot + 1).replaceAll("[0-9]+$", "");
            if (tail.matches("[a-z]{2}")) return "c:" + tail;
        }
        return "";
    }

    /** Same channel name, ignoring case/accents/spacing/leading symbols ("CNN", " cnn ", "[CNN]"). */
    public static String nameKey(Channel c) {
        return ChannelSort.sortKey(c.name).replaceAll("[^\\p{L}\\p{N}]+", " ").trim();
    }

    public static String urlKey(Channel c) {
        return c.url.trim();
    }

    /**
     * @param byName     also merge channels with the same name (different links) into one row
     * @param avoid      channels to avoid as the shown copy (e.g. offline ones), may be null
     * @param copiesOut  filled with shown channel -> all its copies (only when there are 2+)
     * @return one channel per row, in original order
     */
    public static List<Channel> collapse(List<Channel> in, boolean byName, Set<Channel> avoid,
                                         Map<Channel, List<Channel>> copiesOut) {
        Map<String, List<Channel>> groups = new LinkedHashMap<>();
        Map<String, String> urlToGroup = new java.util.HashMap<>();
        for (Channel c : in) {
            String u = urlKey(c);
            String g = urlToGroup.get(u);
            if (g == null) {
                String mk = byName ? mergeKey(c) : null;
                g = mk != null ? "n:" + mk : "u:" + u;
                urlToGroup.put(u, g);
            }
            List<Channel> l = groups.get(g);
            if (l == null) {
                l = new ArrayList<>();
                groups.put(g, l);
            }
            // exact same link twice: keep only one copy
            boolean sameLink = false;
            for (Channel x : l) if (urlKey(x).equals(u)) sameLink = true;
            if (!sameLink) l.add(c);
        }
        List<Channel> out = new ArrayList<>(groups.size());
        for (List<Channel> l : groups.values()) {
            Channel pick = l.get(0);
            if (avoid != null) {
                for (Channel c : l) {
                    if (!avoid.contains(c)) {
                        pick = c;
                        break;
                    }
                }
            }
            out.add(pick);
            if (copiesOut != null && l.size() > 1) copiesOut.put(pick, l);
        }
        return out;
    }

    /** Other links for the same channel name across all playlists, excluding this exact link. */
    public static List<Channel> copiesOf(Channel c, List<Channel> all) {
        List<Channel> out = new ArrayList<>();
        if (all == null) return out;
        String k = mergeKey(c);
        if (k == null) return out;
        Set<String> seen = new java.util.HashSet<>();
        seen.add(urlKey(c));
        for (Channel x : all) {
            if (x != c && k.equals(mergeKey(x)) && seen.add(urlKey(x))) out.add(x);
        }
        return out;
    }

    public static Map<Channel, List<Channel>> newCopiesMap() {
        return new IdentityHashMap<>();
    }
}
