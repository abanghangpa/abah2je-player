package com.tonton.player;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Everything the main screen shows, built in one go on a background thread so the screen never
 * freezes, even with tens of thousands of channels. Pure Java (no Android), so it can be tested.
 */
public final class Library {

    public static final String KEY_FAV = "fav";
    public static final String KEY_ALL = "all";
    public static final String KEY_OFF = "off";
    public static final String KEY_QF = "qf";
    public static final String Q_PREFIX = "q:";
    public static final String P_PREFIX = "p:";
    public static final String F_PREFIX = "f:";
    public static final String G_PREFIX = "g:";
    public static final String SEP = " · ";

    /** What the model is built from (a snapshot taken on the main thread). */
    public static final class Inputs {
        public List<String> sourceIds = new ArrayList<>();
        public Map<String, String> sourceNames = new HashMap<>();
        public Map<String, List<Channel>> channels = new HashMap<>();
        public Set<String> favs = new HashSet<>();
        public Map<String, Integer> measured = new HashMap<>();
        public Map<String, Long> offline = new HashMap<>();
        /** key -> link hash of channels confirmed working. */
        public Map<String, Integer> online = new HashMap<>();
        public boolean sortAz;
        public boolean hideDuplicates = true;
    }

    public final List<Channel> all = new ArrayList<>();
    public final Map<Channel, String> sourceIdOf = new IdentityHashMap<>();
    public final Map<String, List<Channel>> listForKey = new HashMap<>();
    public final Map<String, String> parentOf = new HashMap<>();
    public final Map<String, List<String>> childrenOf = new LinkedHashMap<>();
    public final Map<String, String> labelOf = new HashMap<>();
    public final Map<String, List<Channel>> byQuality = new LinkedHashMap<>();
    public final Map<Channel, String> tierOf = new IdentityHashMap<>();
    public final Set<Channel> measuredSet = Collections.newSetFromMap(new IdentityHashMap<>());
    public final List<Channel> offlineList = new ArrayList<>();
    public final Set<Channel> offlineSet = Collections.newSetFromMap(new IdentityHashMap<>());
    public final Set<String> favs;
    public final Set<Channel> onlineSet = Collections.newSetFromMap(new IdentityHashMap<>());
    public Map<String, Long> offlineTimes = new HashMap<>();
    /** Channels with a known status (online with the same link, or offline). */
    public int checkedCount;
    public Map<String, List<Channel>> copiesIndex = new HashMap<>();
    public Map<String, List<Channel>> versionsIndex = new HashMap<>();
    public List<Channel> allUnique;
    public Map<Channel, List<Channel>> allUniqueCopies = new IdentityHashMap<>();
    public int favCount;
    public int uniqueAllCount;

    private Library(Set<String> favs) {
        this.favs = favs;
    }

    public static Library empty() {
        return new Library(new HashSet<>());
    }

    public static Library build(Inputs in) {
        Library lib = new Library(in.favs);
        lib.offlineTimes = in.offline;
        for (String sid : in.sourceIds) {
            List<Channel> l = in.channels.get(sid);
            if (l == null) continue;
            for (Channel c : l) {
                if (c.key == null) c.key = sid + "|" + c.name;
                c.warmUp();
                lib.all.add(c);
                lib.sourceIdOf.put(c, sid);
            }
        }

        for (Channel c : lib.all) {
            String k = c.key;
            if (in.favs.contains(k)) lib.favCount++;
            if (in.offline.containsKey(k)) {
                lib.offlineList.add(c);
                lib.offlineSet.add(c);
                lib.checkedCount++;
            } else {
                Integer h0 = in.online.get(k);
                if (h0 != null && h0 == c.url.hashCode()) {
                    lib.onlineSet.add(c);
                    lib.checkedCount++;
                }
            }
            Integer h = in.measured.get(k);
            String tier = h != null ? Quality.fromHeight(h) : c.nameTier();
            if (h != null) lib.measuredSet.add(c);
            if (tier != null) {
                lib.tierOf.put(c, tier);
                List<Channel> q = lib.byQuality.get(tier);
                if (q == null) {
                    q = new ArrayList<>();
                    lib.byQuality.put(tier, q);
                }
                q.add(c);
            }
        }

        for (String sid : in.sourceIds) lib.buildTree(sid, in);

        lib.copiesIndex = Dedupe.buildIndex(lib.all);
        lib.versionsIndex = ChannelMatch.buildIndex(lib.all);
        if (in.hideDuplicates) {
            lib.allUnique = Dedupe.collapse(lib.all, true, lib.offlineSet, lib.allUniqueCopies);
            lib.uniqueAllCount = lib.allUnique.size();
        } else {
            lib.allUnique = lib.all;
            lib.uniqueAllCount = lib.all.size();
        }
        return lib;
    }

    /** playlist -> (lists ->) groups */
    private void buildTree(String sid, Inputs in) {
        List<Channel> chans = in.channels.get(sid);
        if (chans == null) chans = new ArrayList<>();
        String pKey = P_PREFIX + sid;
        listForKey.put(pKey, chans);
        String name = in.sourceNames.get(sid);
        labelOf.put(pKey, name == null || name.isEmpty() ? "playlist" : name);
        List<String> top = new ArrayList<>();
        childrenOf.put(pKey, top);

        Map<String, List<Channel>> byGroup = new LinkedHashMap<>();
        for (Channel c : chans) {
            List<Channel> g = byGroup.get(c.group);
            if (g == null) {
                g = new ArrayList<>();
                byGroup.put(c.group, g);
            }
            g.add(c);
        }
        List<String> names = new ArrayList<>(byGroup.keySet());
        if (in.sortAz) {
            Collections.sort(names, (x, y) -> ChannelSort.sortKey(x).compareTo(ChannelSort.sortKey(y)));
        }
        Set<String> folderNames = new HashSet<>();
        for (String g : names) {
            int i = g.indexOf(SEP);
            if (i > 0) folderNames.add(g.substring(0, i));
        }
        for (String g : names) {
            String gKey = G_PREFIX + sid + "|" + g;
            listForKey.put(gKey, byGroup.get(g));
            String folder = folderOf(g, folderNames);
            if (folder == null) {
                top.add(gKey);
                parentOf.put(gKey, pKey);
                labelOf.put(gKey, g);
                continue;
            }
            String fKey = F_PREFIX + sid + "|" + folder;
            if (!childrenOf.containsKey(fKey)) {
                childrenOf.put(fKey, new ArrayList<>());
                listForKey.put(fKey, new ArrayList<>());
                labelOf.put(fKey, folder);
                parentOf.put(fKey, pKey);
                top.add(fKey);
            }
            childrenOf.get(fKey).add(gKey);
            listForKey.get(fKey).addAll(byGroup.get(g));
            parentOf.put(gKey, fKey);
            int i = g.indexOf(SEP);
            labelOf.put(gKey, i > 0 ? g.substring(i + SEP.length()) : "Other");
        }
    }

    static String folderOf(String group, Set<String> folderNames) {
        int i = group.indexOf(SEP);
        if (i > 0) return group.substring(0, i);
        return folderNames.contains(group) ? group : null;
    }

    public boolean isFav(Channel c) {
        return c.key != null && favs.contains(c.key);
    }

    // =====================================================================================
    // Filtering (also runs in the background)
    // =====================================================================================

    /** What the channel list shows for a sidebar row + search text. */
    public static final class View {
        public List<Channel> shown = new ArrayList<>();
        public Map<Channel, List<Channel>> copies = new IdentityHashMap<>();
        public List<String> letters = new ArrayList<>();
        public List<Integer> starts = new ArrayList<>();
    }

    public View filter(String selectedKey, String query, boolean sortAz, boolean hideDuplicates) {
        View v = new View();
        String q = query == null ? "" : query.trim();
        boolean combined = !q.isEmpty() || KEY_ALL.equals(selectedKey) || KEY_FAV.equals(selectedKey)
                || KEY_QF.equals(selectedKey) || selectedKey.startsWith(Q_PREFIX);
        List<Channel> list;
        boolean alreadyUnique = false;
        if (!q.isEmpty()) {
            String[] words = ChannelSort.queryWords(q);
            list = new ArrayList<>();
            for (Channel c : all) if (ChannelSort.matches(c, words, null)) list.add(c);
        } else if (KEY_ALL.equals(selectedKey) && hideDuplicates && allUnique != null) {
            list = allUnique; // worked out once when the library was built
            v.copies.putAll(allUniqueCopies);
            alreadyUnique = true;
        } else {
            list = baseList(selectedKey);
        }
        if (hideDuplicates && !alreadyUnique && !KEY_OFF.equals(selectedKey)) {
            list = Dedupe.collapse(list, combined, offlineSet, v.copies);
        }
        if (sortAz) {
            list = ChannelSort.sortAz(list, null);
            ChannelSort.buildSections(list, null, v.letters, v.starts);
        }
        v.shown = list;
        return v;
    }

    /** Roughly how many channels a sidebar row holds (decides instant vs background filtering). */
    public int baseListSizeHint(String key) {
        if (KEY_ALL.equals(key)) return all.size();
        if (KEY_FAV.equals(key)) return favCount;
        if (KEY_OFF.equals(key)) return offlineList.size();
        if (KEY_QF.equals(key)) return tierOf.size();
        List<Channel> l = key.startsWith(Q_PREFIX) ? byQuality.get(key.substring(Q_PREFIX.length()))
                : listForKey.get(key);
        return l != null ? l.size() : 0;
    }

    public List<Channel> baseList(String key) {
        if (KEY_ALL.equals(key)) return all;
        if (KEY_OFF.equals(key)) return new ArrayList<>(offlineList);
        if (KEY_FAV.equals(key)) {
            List<Channel> out = new ArrayList<>();
            for (Channel c : all) if (isFav(c)) out.add(c);
            return out;
        }
        if (KEY_QF.equals(key)) {
            List<Channel> out = new ArrayList<>();
            for (Channel c : all) if (tierOf.containsKey(c)) out.add(c);
            return out;
        }
        List<Channel> l = key.startsWith(Q_PREFIX) ? byQuality.get(key.substring(Q_PREFIX.length()))
                : listForKey.get(key);
        return l != null ? l : new ArrayList<>();
    }
}
