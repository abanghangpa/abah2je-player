package com.tonton.player;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

/** Finds the same channel in other qualities/versions ("TV3 HD" <-> "TV3 SD", "TV3 (Backup)"). */
public final class ChannelMatch {

    private static final Pattern BRACKETS = Pattern.compile("\\([^)]*\\)|\\[[^]]*\\]|\\{[^}]*\\}");
    private static final Pattern TAGS = Pattern.compile(
            "\\b(4k|uhd|fhd|full ?hd|hd|sd|hq|lq|hevc|h ?265|h ?264|x265|2160p?|1080[pi]?|720p?|576[pi]?|480p?|360p?"
                    + "|50 ?fps|60 ?fps|backup|alt|raw|source|server ?\\d+|link ?\\d+|feed)\\b");
    private static final Pattern NON_WORD = Pattern.compile("[^a-z0-9]+");

    private ChannelMatch() {}

    /** "TV3 HD (Backup)" -> "tv3"; "[MY] Astro Arena FHD | S2" -> "astro arena". */
    public static String baseName(String name) {
        String raw = name == null ? "" : name;
        int bar = raw.indexOf(" | ");
        if (bar > 0) raw = raw.substring(0, bar);
        String n = ChannelSort.sortKey(BRACKETS.matcher(raw).replaceAll(" "));
        n = NON_WORD.matcher(n).replaceAll(" ");
        n = TAGS.matcher(n).replaceAll(" ");
        return n.replaceAll("\\s+", " ").trim();
    }

    /** Index of baseName -> channels, built once so finding other versions is instant. */
    public static java.util.Map<String, List<Channel>> buildIndex(List<Channel> all) {
        java.util.Map<String, List<Channel>> idx = new java.util.HashMap<>();
        for (Channel c : all) {
            String b = c.baseName();
            if (b.length() < 2) continue;
            List<Channel> l = idx.get(b);
            if (l == null) {
                l = new ArrayList<>(2);
                idx.put(b, l);
            }
            l.add(c);
        }
        return idx;
    }

    /** Other versions of this channel, lowest quality first (best for a struggling connection). */
    public static List<Channel> alternatives(Channel current, List<Channel> all) {
        List<Channel> out = new ArrayList<>();
        if (all == null) return out;
        String base = current.baseName();
        if (base.length() < 2) return out;
        for (Channel c : all) {
            if (c == current || c.url.equals(current.url)) continue;
            if (base.equals(c.baseName())) out.add(c);
        }
        Collections.sort(out, (a, b) -> rank(a) - rank(b));
        return out.size() > 8 ? new ArrayList<>(out.subList(0, 8)) : out;
    }

    private static int rank(Channel c) {
        String t = c.nameTier();
        if (t == null) return 2;
        switch (t) {
            case Quality.SD: return 0;
            case Quality.HD: return 1;
            case Quality.FHD: return 3;
            default: return 4;
        }
    }
}
