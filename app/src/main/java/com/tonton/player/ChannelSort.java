package com.tonton.player;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** A–Z sorting, letter sections and search matching (pure Java). */
public final class ChannelSort {

    private ChannelSort() {}

    /** "[EPL] Arsenal vs Spurs" -> "epl arsenal vs spurs"; "Écran" -> "ecran". */
    public static String sortKey(String name) {
        if (name == null) return "";
        String n = Normalizer.normalize(name, Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        n = n.toLowerCase(Locale.ROOT);
        int i = 0;
        while (i < n.length() && !Character.isLetterOrDigit(n.charAt(i))) i++;
        return n.substring(i);
    }

    /** Section letter for a sort key: A–Z, or "#" for numbers and everything else. */
    public static String section(String key) {
        if (key.isEmpty()) return "#";
        char c = key.charAt(0);
        if (c >= 'a' && c <= 'z') return String.valueOf(Character.toUpperCase(c));
        return "#";
    }

    public static List<Channel> sortAz(List<Channel> list, final Map<Channel, String> keys) {
        List<Channel> out = new ArrayList<>(list);
        Collections.sort(out, (a, b) -> {
            String ka = key(a, keys), kb = key(b, keys);
            // numbers/symbols ("#") go after Z, like most TV apps
            boolean na = "#".equals(section(ka)), nb = "#".equals(section(kb));
            if (na != nb) return na ? 1 : -1;
            int r = ka.compareTo(kb);
            return r != 0 ? r : a.name.compareTo(b.name);
        });
        return out;
    }

    public static String key(Channel c, Map<Channel, String> keys) {
        String k = keys.get(c);
        if (k == null) {
            k = sortKey(c.name);
            keys.put(c, k);
        }
        return k;
    }

    /**
     * Every word of the query must appear in the channel name or its group, in any order:
     * "sport hd" finds "Sky Sports HD" and "HD Sports 1".
     */
    public static boolean matches(Channel c, String[] words, Map<Channel, String> keys) {
        String name = key(c, keys);
        String group = c.group == null ? "" : sortKey(c.group);
        for (String w : words) {
            if (w.isEmpty()) continue;
            if (!name.contains(w) && !group.contains(w)) return false;
        }
        return true;
    }

    public static String[] queryWords(String query) {
        return sortKey(query).trim().split("\\s+");
    }

    /** Builds section letters and their first positions for a sorted list. */
    public static void buildSections(List<Channel> sorted, Map<Channel, String> keys,
                                     List<String> letters, List<Integer> starts) {
        letters.clear();
        starts.clear();
        for (int i = 0; i < sorted.size(); i++) {
            String s = section(key(sorted.get(i), keys));
            if (letters.isEmpty() || !letters.get(letters.size() - 1).equals(s)) {
                letters.add(s);
                starts.add(i);
            }
        }
    }

    public static Map<Channel, String> newKeyCache() {
        return new IdentityHashMap<>();
    }
}
