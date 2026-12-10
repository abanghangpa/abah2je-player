package com.zaa.player;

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
        String base = c.mergeKeyBase();
        if (base.isEmpty()) return null;
        Set<String> nm = neverMerge;
        if (!nm.isEmpty() && nm.contains(base.substring(0, base.indexOf('|')))) return null;
        return base;
    }

    /** Uncached merge key (used once per channel by {@link Channel#mergeKeyBase()}). */
    static String computeMergeKey(Channel c) {
        String n = nameKey(c);
        if (n.isEmpty()) return "";
        return n + "|" + region(c) + "|" + normId(c.tvgId);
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
        return NON_ALNUM.matcher(c.sortKey()).replaceAll(" ").trim();
    }

    private static final java.util.regex.Pattern NON_ALNUM = java.util.regex.Pattern.compile("[^\\p{L}\\p{N}]+");

    /**
     * Two rows on one stream: do they show the same thing? The very same link in two different lists
     * is one stream however each list names it. Inside one list (where a placeholder link can stand
     * for several events), or when only a token differs (one sports feed listed once per match), the
     * names decide.
     */
    static boolean sameThing(Channel a, Channel b) {
        if (urlKey(a).equals(urlKey(b)) && !sameList(a, b)) return true;
        return ShowMatch.sameShow(a.name, b.name);
    }

    private static boolean sameList(Channel a, Channel b) {
        return java.util.Objects.equals(a.sourceId, b.sourceId) && java.util.Objects.equals(a.listTag, b.listTag);
    }

    /** Off ("Match near-identical links" switched off): only the very same link counts as a copy. */
    public static volatile boolean matchStreams = true;

    /**
     * The link itself, for "is this exactly the same link". abah2jer's own server adds which part of
     * the playlist a row came from (&part=N); that doesn't make it another link.
     */
    public static String urlKey(Channel c) {
        String u = c.url;
        if (u == null || !u.contains("/play/") || !u.contains("part=")) return u;
        return PART_ARG.matcher(u).replaceAll("");
    }

    private static final java.util.regex.Pattern PART_ARG = java.util.regex.Pattern.compile("[&?]part=\\d+(?=&|$)");

    /**
     * Rows with the same value play the same stream, even with another token, referer or http(s).
     * null when the user said this channel must never be merged.
     */
    public static String streamKey(Channel c) {
        if (isNeverMerge(c)) return null;
        return matchStreams ? c.streamNorm() : "l:" + urlKey(c);
    }

    private static boolean isNeverMerge(Channel c) {
        Set<String> nm = neverMerge;
        return !nm.isEmpty() && nm.contains(nameKey(c));
    }

    /** Query parts that change per viewer or per hour but don't pick the channel. Keep in step with the worker. */
    private static final java.util.regex.Pattern VOLATILE_PARAM = java.util.regex.Pattern.compile(
            "(?i)token|tk|t|e|s|exp|expire|expires|st|sig|signature|hash|hmac|auth|wmsauthsign|hdnts|hdntl|_|ts|time"
                    + "|nonce|validfrom|validto|md5");

    /**
     * "https://CDN.x.com:443/live/a.m3u8/?token=1&id=5" -> "cdn.x.com/live/a.m3u8?id=5": no scheme, host in
     * lower case, no default port, no trailing "/", no |headers, no token-type query parts. Other query parts
     * (?id=) stay: some servers carry many channels on one path told apart only by them.
     */
    public static String normalizeUrl(String url) {
        if (url == null) return "";
        String u = url;
        int bar = u.indexOf('|');
        if (bar >= 0) u = u.substring(0, bar);
        u = u.trim();
        int hash = u.indexOf('#');
        if (hash >= 0) u = u.substring(0, hash);
        int scheme = u.indexOf("://");
        if (scheme < 0) return u;
        String rest = u.substring(scheme + 3);
        int q = rest.indexOf('?');
        String query = q >= 0 ? rest.substring(q + 1) : "";
        String hostPath = q >= 0 ? rest.substring(0, q) : rest;
        int slash = hostPath.indexOf('/');
        String host = (slash >= 0 ? hostPath.substring(0, slash) : hostPath).toLowerCase(java.util.Locale.ROOT);
        String path = slash >= 0 ? hostPath.substring(slash) : "";
        int at = host.lastIndexOf('@');
        if (at >= 0) host = host.substring(at + 1);
        if (host.endsWith(":80") || host.endsWith(":443")) host = host.substring(0, host.lastIndexOf(':'));
        while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        StringBuilder sb = new StringBuilder(host).append(path);
        if (!query.isEmpty()) {
            List<String> keep = new ArrayList<>();
            for (String part : query.split("&")) {
                if (part.isEmpty()) continue;
                int eq = part.indexOf('=');
                String k = eq >= 0 ? part.substring(0, eq) : part;
                if (!VOLATILE_PARAM.matcher(k).matches()) keep.add(part);
            }
            java.util.Collections.sort(keep);
            for (int i = 0; i < keep.size(); i++) sb.append(i == 0 ? '?' : '&').append(keep.get(i));
        }
        return sb.toString();
    }

    /**
     * @param byName     also merge channels with the same name (different links) into one row
     * @param avoid      channels to avoid as the shown copy (e.g. offline ones), may be null
     * @param copiesOut  filled with shown channel -> all its copies (only when there are 2+)
     * @return one channel per row, in original order
     */
    public static List<Channel> collapse(List<Channel> in, boolean byName, Set<Channel> avoid,
                                         Map<Channel, List<Channel>> copiesOut) {
        // Rows join when they share a name key, or play one stream and show the same thing; both
        // ties count, so "DW News" (same link as "DW English (1080p)") and an Astro "DW English
        // (1080p)" (same name) end up in one row. Union-find over row positions.
        int n = in.size();
        int[] parent = new int[n];
        for (int i = 0; i < n; i++) parent[i] = i;
        Map<String, List<Integer>> streamReps = new java.util.HashMap<>(); // first row of each show per stream
        Map<String, Integer> nameFirst = new java.util.HashMap<>();
        for (int i = 0; i < n; i++) {
            Channel c = in.get(i);
            String sk = streamKey(c);
            if (sk == null) sk = "l:" + urlKey(c); // never merge: only the very same link folds
            List<Integer> reps = streamReps.get(sk);
            boolean joined = false;
            if (reps != null) {
                // same link: join only a row that shows the same thing (placeholder links carry many events)
                for (int r : reps) {
                    if (sameThing(in.get(r), c)) {
                        union(parent, r, i);
                        joined = true;
                        break;
                    }
                }
            }
            if (!joined) {
                if (reps == null) {
                    reps = new ArrayList<>(1);
                    streamReps.put(sk, reps);
                }
                reps.add(i);
            }
            String mk = byName ? mergeKey(c) : null;
            if (mk != null) {
                Integer first = nameFirst.get(mk);
                if (first == null) nameFirst.put(mk, i);
                else union(parent, first, i);
            }
        }
        Map<Integer, List<Channel>> groups = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            Channel c = in.get(i);
            int root = find(parent, i);
            List<Channel> l = groups.get(root);
            if (l == null) {
                l = new ArrayList<>();
                groups.put(root, l);
            }
            // exact same link twice: keep only one copy
            String u = urlKey(c);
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

    private static int find(int[] p, int i) {
        while (p[i] != i) {
            p[i] = p[p[i]];
            i = p[i];
        }
        return i;
    }

    /** Joins two groups; the earlier row stays the root, so rows keep their list order. */
    private static void union(int[] p, int a, int b) {
        int ra = find(p, a), rb = find(p, b);
        if (ra == rb) return;
        if (ra < rb) p[rb] = ra;
        else p[ra] = rb;
    }

    /**
     * Some playlists strip the key lines but link the very same streams as another list that keeps
     * them (same URL). Share key material between those copies so every row can play.
     */
    public static void shareKeys(List<Channel> all) {
        java.util.Map<String, Channel> keyed = new java.util.HashMap<>();
        for (Channel c : all) {
            if (c.drmLicense == null && c.hlsKey == null) continue;
            Channel first = keyed.get(c.url);
            if (first == null) {
                keyed.put(c.url, c);
            } else {
                first.adoptKeysFrom(c); // two keyed copies: each keeps what only the other has
                c.adoptKeysFrom(first);
            }
        }
        for (Channel c : all) {
            if (c.drmLicense == null && c.hlsKey == null) c.adoptKeysFrom(keyed.get(c.url));
        }
    }

    /** Index of mergeKey (and "~" + stream key) -> channels, built once so finding copies is instant. */
    public static Map<String, List<Channel>> buildIndex(List<Channel> all) {
        Map<String, List<Channel>> idx = new java.util.HashMap<>();
        for (Channel c : all) {
            String k = c.mergeKeyBase();
            if (!k.isEmpty()) add(idx, k, c);
            add(idx, "~" + c.streamNorm(), c);
            add(idx, "~l:" + urlKey(c), c);
        }
        return idx;
    }

    private static void add(Map<String, List<Channel>> idx, String k, Channel c) {
        List<Channel> l = idx.get(k);
        if (l == null) {
            l = new ArrayList<>(2);
            idx.put(k, l);
        }
        l.add(c);
    }

    /** Other links for the same channel (same name, or same stream), using the index when there is one. */
    public static List<Channel> copiesOf(Channel c, Map<String, List<Channel>> index, List<Channel> all) {
        if (index == null) return copiesOf(c, all);
        List<Channel> out = new ArrayList<>();
        Set<String> seen = new java.util.HashSet<>();
        seen.add(urlKey(c));
        String sk = streamKey(c);
        if (sk != null) {
            List<Channel> same = index.get("~" + sk);
            if (same != null) {
                for (Channel x : same) {
                    if (x != c && sameThing(c, x) && seen.add(urlKey(x))) out.add(x);
                }
            }
        }
        String k = mergeKey(c);
        if (k != null) {
            List<Channel> same = index.get(k);
            if (same != null) for (Channel x : same) if (x != c && seen.add(urlKey(x))) out.add(x);
        }
        return out;
    }

    /** Other links for the same channel (same name, or same stream) across all playlists, excluding this link. */
    public static List<Channel> copiesOf(Channel c, List<Channel> all) {
        List<Channel> out = new ArrayList<>();
        if (all == null) return out;
        String k = mergeKey(c);
        String sk = streamKey(c);
        if (k == null && sk == null) return out;
        Set<String> seen = new java.util.HashSet<>();
        seen.add(urlKey(c));
        for (Channel x : all) {
            if (x == c) continue;
            boolean same = (sk != null && sk.equals(streamKey(x)) && sameThing(c, x))
                    || (k != null && k.equals(mergeKey(x)));
            if (same && seen.add(urlKey(x))) out.add(x);
        }
        return out;
    }

    public static Map<Channel, List<Channel>> newCopiesMap() {
        return new IdentityHashMap<>();
    }
}
