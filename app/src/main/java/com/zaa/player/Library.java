package com.zaa.player;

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
    public static final String KEY_ON = "on";         // confirmed online (or watched)
    public static final String KEY_QF = "qf";
    public static final String KEY_RECENT = "recent";
    public static final String KEY_AZ = "az";          // the A–Z folder
    public static final String L_PREFIX = "l:";        // l:<letter>
    /** Letter rows in order: A … Z, then # for numbers and symbols. */
    public static final String[] LETTERS = {"A", "B", "C", "D", "E", "F", "G", "H", "I", "J", "K", "L", "M",
            "N", "O", "P", "Q", "R", "S", "T", "U", "V", "W", "X", "Y", "Z", "#"};
    public static final String Q_PREFIX = "q:";
    public static final String P_PREFIX = "p:";
    public static final String F_PREFIX = "f:";
    public static final String G_PREFIX = "g:";
    /** One hidden channel: "h:" + its key (sourceId|name). */
    public static final String H_PREFIX = "h:";
    public static final String SEP = " · ";

    /** What the model is built from (a snapshot taken on the main thread). */
    public static final class Inputs {
        public List<String> sourceIds = new ArrayList<>();
        public Map<String, String> sourceNames = new HashMap<>();
        public Map<String, List<Channel>> channels = new HashMap<>();
        public Set<String> favs = new HashSet<>();
        public Map<String, Integer> measured = new HashMap<>();
        public Map<String, Long> offline = new HashMap<>();
        /** key -> {since, lastCheck, fails, wasOnline(0/1), urlHash} for offline channels. */
        public Map<String, long[]> offlineInfo = new HashMap<>();
        public long now = System.currentTimeMillis();
        /** key -> link hash of channels confirmed working. */
        public Map<String, Integer> online = new HashMap<>();
        /** key -> link hash of channels found to be DRM-protected. */
        public Map<String, Integer> protectedOnes = new HashMap<>();
        /** Playlists that have a DRM licence server set up (their encrypted channels can play). */
        public Set<String> licensedSources = new HashSet<>();
        /** DRM check on: channels found encrypted are marked 🔒 DRM. Off with "Block DRM-protected channels". */
        public boolean drmCheck = true;
        public boolean sortAz;
        public boolean hideDuplicates = true;
        /** Sidebar keys (playlist / list / group) the user hid: their channels are left out entirely. */
        public Set<String> hidden = new HashSet<>();
        /** PIN-locked sidebar keys; their channels stay out of everything until unlocked. */
        public Set<String> locked = new HashSet<>();
        public boolean unlocked;
        /** Recently watched channel keys, newest first. */
        public List<String> recent = new ArrayList<>();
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
    /** Channels known to work: confirmed online with the same link, or watched; not offline or DRM-blocked. */
    public final List<Channel> onlineList = new ArrayList<>();
    public final Set<Channel> offlineSet = Collections.newSetFromMap(new IdentityHashMap<>());
    public final Set<String> favs;
    public final Set<Channel> onlineSet = Collections.newSetFromMap(new IdentityHashMap<>());
    /** Encrypted channels: can't be played here (marked 🔒 DRM). */
    public final Set<Channel> protectedSet = Collections.newSetFromMap(new IdentityHashMap<>());
    public Map<String, Long> offlineTimes = new HashMap<>();
    /** Channels with a known status (online with the same link, or offline). */
    public int checkedCount;
    public Map<String, List<Channel>> copiesIndex = new HashMap<>();
    public Map<String, List<Channel>> versionsIndex = new HashMap<>();
    public List<Channel> allUnique;
    public Map<Channel, List<Channel>> allUniqueCopies = new IdentityHashMap<>();
    public int favCount;
    /** Channels in the Quality folder: confirmed online (or watched), with a known quality. */
    public int qualityCount;
    /** Channels by first letter of their name (for the A–Z folder). */
    public final Map<String, List<Channel>> byLetter = new HashMap<>();
    public final List<Channel> recentList = new ArrayList<>();
    public int lockedCount;
    /** Live events that are over (hidden), and normal channels no longer re-checked. */
    public int endedCount;
    public final Set<Channel> givenUpSet = Collections.newSetFromMap(new IdentityHashMap<>());
    public Map<String, long[]> offlineInfo = new HashMap<>();
    public int hiddenCount;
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
        lib.offlineInfo = in.offlineInfo;
        // Lists that strip key lines may link the same streams as lists that keep them: share
        // the key material between same-link copies before anything else looks at the channels
        List<Channel> every = new ArrayList<>();
        for (List<Channel> l : in.channels.values()) every.addAll(l);
        Dedupe.shareKeys(every);
        Map<String, List<Channel>> visible = new HashMap<>();
        for (String sid : in.sourceIds) {
            List<Channel> l = in.channels.get(sid);
            if (l == null) continue;
            if (in.hidden.contains(P_PREFIX + sid)) {
                lib.hiddenCount += l.size();
                continue;
            }
            List<Channel> keep = new ArrayList<>(l.size());
            boolean playlistLocked = !in.unlocked && in.locked.contains(P_PREFIX + sid);
            for (Channel c : l) {
                if (isHidden(sid, c.group, in.hidden)) {
                    lib.hiddenCount++;
                    continue;
                }
                if (c.key == null) c.key = sid + "|" + c.name;
                if (!in.hidden.isEmpty() && in.hidden.contains(H_PREFIX + c.key)) {
                    lib.hiddenCount++; // this one channel was hidden
                    continue;
                }
                long[] off = in.offlineInfo.get(c.key);
                if (off != null && off[4] == c.url.hashCode()
                        && Rechecks.isEnded(Rechecks.isEvent(c), off[0], (int) off[2], off[3] == 1, in.now)) {
                    lib.endedCount++; // a live event that's over: leave it out
                    continue;
                }
                if (playlistLocked || (!in.unlocked && isHidden(sid, c.group, in.locked))) {
                    keep.add(c); // stays in its (locked) folder, but nowhere else
                    lib.lockedCount++;
                    continue;
                }
                c.warmUp();
                lib.all.add(c);
                keep.add(c);
                lib.sourceIdOf.put(c, sid);
            }
            visible.put(sid, keep);
        }
        in.channels = visible; // the tree is built from what's left

        if (!in.recent.isEmpty()) {
            Map<String, Channel> byKey = new HashMap<>();
            for (Channel c : lib.all) if (!byKey.containsKey(c.key)) byKey.put(c.key, c);
            for (String k : in.recent) {
                Channel c = byKey.get(k);
                if (c != null) lib.recentList.add(c);
            }
        }

        for (Channel c : lib.all) {
            String k = c.key;
            if (in.favs.contains(k)) lib.favCount++;
            long[] off = in.offlineInfo.get(k);
            if (off != null || in.offline.containsKey(k)) {
                lib.offlineList.add(c);
                lib.offlineSet.add(c);
                lib.checkedCount++;
                if (off != null && Rechecks.isGivenUp(Rechecks.isEvent(c), off[0], in.now)) lib.givenUpSet.add(c);
            } else {
                Integer p0 = in.protectedOnes.get(k);
                Integer h0 = in.online.get(k);
                boolean licensed = c.licenseServer() != null || in.licensedSources.contains(lib.sourceIdOf.get(c));
                if (in.drmCheck && !licensed && (c.drm || (p0 != null && p0 == c.url.hashCode()))) {
                    lib.protectedSet.add(c);
                    lib.checkedCount++;
                } else if (h0 != null && h0 == c.url.hashCode()) {
                    lib.onlineSet.add(c);
                    lib.checkedCount++;
                }
            }
            Integer h = in.measured.get(k);
            String tier = h != null ? Quality.fromHeight(h) : c.nameTier();
            if (h != null) lib.measuredSet.add(c);
            if (tier != null) lib.tierOf.put(c, tier); // badge shown everywhere
            // the Quality folder only lists channels known to work: confirmed online or watched
            boolean works = !lib.offlineSet.contains(c) && !lib.protectedSet.contains(c)
                    && (lib.onlineSet.contains(c) || h != null);
            if (works) lib.onlineList.add(c);
            if (tier != null && works) {
                lib.qualityCount++;
                List<Channel> q = lib.byQuality.get(tier);
                if (q == null) {
                    q = new ArrayList<>();
                    lib.byQuality.put(tier, q);
                }
                q.add(c);
            }
        }

        for (Channel c : lib.all) {
            String letter = ChannelSort.section(c.sortKey());
            List<Channel> l = lib.byLetter.get(letter);
            if (l == null) {
                l = new ArrayList<>();
                lib.byLetter.put(letter, l);
            }
            l.add(c);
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

    /** Is this group hidden, directly or because its list (folder) is? */
    static boolean isHidden(String sid, String group, Set<String> hidden) {
        if (hidden.isEmpty() || group == null) return false;
        if (hidden.contains(G_PREFIX + sid + "|" + group)) return true;
        int i = group.indexOf(SEP);
        String folder = i > 0 ? group.substring(0, i) : group;
        return hidden.contains(F_PREFIX + sid + "|" + folder);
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
                || KEY_ON.equals(selectedKey)
                || KEY_RECENT.equals(selectedKey) || KEY_AZ.equals(selectedKey) || selectedKey.startsWith(L_PREFIX)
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
        boolean letterView = q.isEmpty() && (KEY_AZ.equals(selectedKey) || selectedKey.startsWith(L_PREFIX));
        if ((sortAz || letterView) && !(q.isEmpty() && KEY_RECENT.equals(selectedKey))) {
            list = ChannelSort.sortAz(list, null);
            ChannelSort.buildSections(list, null, v.letters, v.starts);
        }
        v.shown = list;
        return v;
    }

    /** Roughly how many channels a sidebar row holds (decides instant vs background filtering). */
    public int baseListSizeHint(String key) {
        if (KEY_ALL.equals(key)) return all.size();
        if (KEY_RECENT.equals(key)) return recentList.size();
        if (KEY_AZ.equals(key)) return all.size();
        if (key.startsWith(L_PREFIX)) {
            List<Channel> l = byLetter.get(key.substring(L_PREFIX.length()));
            return l != null ? l.size() : 0;
        }
        if (KEY_FAV.equals(key)) return favCount;
        if (KEY_OFF.equals(key)) return offlineList.size();
        if (KEY_ON.equals(key)) return onlineList.size();
        if (KEY_QF.equals(key)) return qualityCount;
        List<Channel> l = key.startsWith(Q_PREFIX) ? byQuality.get(key.substring(Q_PREFIX.length()))
                : listForKey.get(key);
        return l != null ? l.size() : 0;
    }

    public List<Channel> baseList(String key) {
        if (KEY_ALL.equals(key)) return all;
        if (KEY_RECENT.equals(key)) return recentList;
        if (KEY_AZ.equals(key)) return all;
        if (key.startsWith(L_PREFIX)) {
            List<Channel> l = byLetter.get(key.substring(L_PREFIX.length()));
            return l != null ? l : new ArrayList<>();
        }
        if (KEY_OFF.equals(key)) return new ArrayList<>(offlineList);
        if (KEY_ON.equals(key)) return onlineList;
        if (KEY_FAV.equals(key)) {
            List<Channel> out = new ArrayList<>();
            for (Channel c : all) if (isFav(c)) out.add(c);
            return out;
        }
        if (KEY_QF.equals(key)) {
            List<Channel> out = new ArrayList<>();
            for (String t : Quality.ORDER) {
                List<Channel> l = byQuality.get(t);
                if (l != null) out.addAll(l);
            }
            return out;
        }
        List<Channel> l = key.startsWith(Q_PREFIX) ? byQuality.get(key.substring(Q_PREFIX.length()))
                : listForKey.get(key);
        return l != null ? l : new ArrayList<>();
    }
}
