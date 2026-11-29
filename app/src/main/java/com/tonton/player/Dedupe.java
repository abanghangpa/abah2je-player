package com.tonton.player;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Collapses duplicate channels (pure Java). */
public final class Dedupe {

    private Dedupe() {}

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
                g = byName ? "n:" + nameKey(c) : "u:" + u;
                if (byName && nameKey(c).isEmpty()) g = "u:" + u;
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
        String n = nameKey(c);
        if (n.isEmpty()) return out;
        Set<String> seen = new java.util.HashSet<>();
        seen.add(urlKey(c));
        for (Channel x : all) {
            if (x != c && n.equals(nameKey(x)) && seen.add(urlKey(x))) out.add(x);
        }
        return out;
    }

    public static Map<Channel, List<Channel>> newCopiesMap() {
        return new IdentityHashMap<>();
    }
}
