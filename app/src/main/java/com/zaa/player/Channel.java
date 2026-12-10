package com.zaa.player;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One playable channel. The playlist data is immutable; derived details (search text, merge key…)
 * are worked out once on first use and remembered, so large lists stay fast.
 */
public final class Channel {
    public static final String UA = "User-Agent";
    public static final String REFERER = "Referer";
    public static final String ORIGIN = "Origin";
    public static final String COOKIE = "Cookie";

    public final String name;
    public final String url;
    public final String group;
    public final String logo;
    public final String tvgId;
    /** The playlist's own channel number (tvg-chno), 0 when it has none. */
    public int chno;
    /** Extra HTTP headers the stream needs (User-Agent, Referer, Origin, Cookie, ...). Never null. */
    public final Map<String, String> headers;
    /** The playlist says this stream needs a DRM licence. */
    public boolean drm;
    /** DRM system from the playlist ("widevine", "playready", "clearkey") or null. */
    public String drmType;
    /** Licence info from the playlist: a licence-server address (optionally "|headers"), or null. */
    public String drmLicense;
    /** #EXT-X-KEY attributes from the channel list ("METHOD=AES-128,URI=\"…\""), or null. */
    public String hlsKey;
    /** Same-stream tag from the playlist (x-stream="…", set by abah2jer's own server), or null. */
    public String streamId;
    /** Which file of the playlist the row came from (x-list="…", set by abah2jer's own server), or null. */
    public String listTag;
    /** The playlist (source id) the row belongs to; set when the library is built. */
    public String sourceId;

    /** "sourceId|name": identifies the channel for favourites, offline status and quality. Set on load. */
    public String key;

    // ----- cached derived details (computing twice is harmless, so no locking) -----
    private String sortKey, mergeKey, baseName, nameTier, streamNorm;
    private boolean tierDone;
    private InlineKey inlineKey;
    private boolean inlineKeyDone;

    // Thousands of channels share the same group names and header sets: keep one copy of each.
    private static final Map<String, String> GROUP_POOL = new ConcurrentHashMap<>();
    private static final Map<String, String> GROUP_SORT_POOL = new ConcurrentHashMap<>();
    private static final Map<Map<String, String>, Map<String, String>> HEADER_POOL = new HashMap<>();

    public Channel(String name, String url, String group, String logo, String tvgId,
                   Map<String, String> headers) {
        this(name, url, group, logo, tvgId, headers, false);
    }

    public Channel(String name, String url, String group, String logo, String tvgId,
                   Map<String, String> headers, boolean drm) {
        this(name, url, group, logo, tvgId, headers, drm, null, null);
    }

    public Channel(String name, String url, String group, String logo, String tvgId,
                   Map<String, String> headers, boolean drm, String drmType, String drmLicense) {
        this(name, url, group, logo, tvgId, headers, drm, drmType, drmLicense, null);
    }

    public Channel(String name, String url, String group, String logo, String tvgId,
                   Map<String, String> headers, boolean drm, String drmType, String drmLicense,
                   String hlsKey) {
        this.drm = drm;
        this.drmType = drmType;
        this.drmLicense = drmLicense;
        this.hlsKey = hlsKey;
        this.name = name;
        this.url = url;
        this.group = pool(group);
        this.logo = logo;
        this.tvgId = tvgId;
        this.headers = sharedHeaders(headers);
    }

    private static String pool(String s) {
        if (s == null) return null;
        // (putIfAbsent needs Android 7; this works on 5 and 6 too)
        String p = GROUP_POOL.get(s);
        if (p != null) return p;
        GROUP_POOL.put(s, s);
        return s;
    }

    private static Map<String, String> sharedHeaders(Map<String, String> h) {
        if (h == null || h.isEmpty()) return Collections.emptyMap();
        synchronized (HEADER_POOL) {
            Map<String, String> shared = HEADER_POOL.get(h);
            if (shared == null) {
                shared = Collections.unmodifiableMap(new LinkedHashMap<>(h));
                HEADER_POOL.put(shared, shared);
            }
            return shared;
        }
    }

    /**
     * Content key written straight into the playlist ({@code "kid:key"} or {@code "key"} in
     * {@code #KODIPROP:inputstream.adaptive.license_key=…}, or ClearKey JSON), or null. Such
     * channels play through ClearKey without a licence server — see {@link InlineClearKeyCallback}.
     */
    public InlineKey inlineKey() {
        if (!inlineKeyDone) {
            inlineKey = InlineKey.parse(drmLicense);
            inlineKeyDone = true;
        }
        return inlineKey;
    }

    /**
     * Copies key material from another playlist's copy of the same stream. Lists that strip the
     * key lines still link the same channels as lists that keep them (see {@link Dedupe#shareKeys}).
     */
    public void adoptKeysFrom(Channel other) {
        if (other != null) adoptKeys(other.drmType, other.drmLicense, other.hlsKey);
    }

    /** Adopts licence/key material the channel doesn't have yet (as from a companion file). */
    public void adoptKeys(String drmType, String drmLicense, String hlsKey) {
        boolean changed = false;
        if (this.drmLicense == null && drmLicense != null) {
            this.drmLicense = drmLicense;
            this.drmType = drmType;
            this.drm = true;
            changed = true;
        }
        if (this.hlsKey == null && hlsKey != null) {
            this.hlsKey = hlsKey;
            changed = true;
        }
        if (changed) {
            inlineKey = null;
            inlineKeyDone = false;
        }
    }

    /**
     * Licence-server address the provider gave for this stream, or null. Keys written straight into
     * a playlist (instead of a licence server) are used through {@link #inlineKey()}.
     */
    public String licenseServer() {
        if (drmLicense == null) return null;
        String u = drmLicense.trim();
        int bar = u.indexOf('|');
        if (bar >= 0) u = u.substring(0, bar).trim();
        return u.startsWith("https://") || u.startsWith("http://") ? u : null;
    }

    /** Extra headers for licence requests ("url|Header=v&Header2=v" Kodi style). */
    public Map<String, String> licenseHeaders() {
        Map<String, String> h = new LinkedHashMap<>();
        if (drmLicense == null) return h;
        String[] parts = drmLicense.split("\\|", -1);
        if (parts.length < 2 || parts[1].trim().isEmpty()) return h;
        for (String kv : parts[1].split("&")) {
            int eq = kv.indexOf('=');
            if (eq <= 0) continue;
            String v = kv.substring(eq + 1).trim();
            try {
                v = java.net.URLDecoder.decode(v.replace("+", "%2B"), "UTF-8");
            } catch (Exception ignored) {
            }
            h.put(kv.substring(0, eq).trim(), v);
        }
        return h;
    }

    public String header(String name) {
        return headers.get(name);
    }

    /** Lower-case, accent-free name for A–Z sorting and search. */
    public String sortKey() {
        String s = sortKey;
        if (s == null) sortKey = s = ChannelSort.sortKey(name);
        return s;
    }

    /** Group name in search form; shared by every channel of the group. */
    public String groupSortKey() {
        if (group == null) return "";
        String g = GROUP_SORT_POOL.get(group);
        if (g == null) {
            g = ChannelSort.sortKey(group);
            GROUP_SORT_POOL.put(group, g);
        }
        return g;
    }

    /** "name|country|id", or "" when the channel can't be matched with others. */
    public String mergeKeyBase() {
        String s = mergeKey;
        if (s == null) mergeKey = s = Dedupe.computeMergeKey(this);
        return s;
    }

    /** "x:<tag>" from the playlist, else the address with tokens etc. left out (see {@link Dedupe#normalizeUrl}). */
    public String streamNorm() {
        String s = streamNorm;
        if (s == null) streamNorm = s = streamId != null ? "x:" + streamId : "u:" + Dedupe.normalizeUrl(Dedupe.urlKey(this));
        return s;
    }

    /** Name without quality tags, for finding other versions ("TV3 HD" -> "tv3"). */
    public String baseName() {
        String s = baseName;
        if (s == null) baseName = s = ChannelMatch.baseName(name);
        return s;
    }

    /** Quality guessed from the name ("CNN HD" -> HD), or null. */
    private static final java.util.regex.Pattern GEO = java.util.regex.Pattern.compile(
            "(?i)geo[ _-]?(blocked|block|restricted|locked|ip)|\u24BC");

    /** The playlist itself says this channel only plays in some countries ("[Geo-blocked]", "Geoblocked"). */
    public boolean isGeoBlocked() {
        return isGeoBlockedName(name);
    }

    static boolean isGeoBlockedName(String name) {
        return name != null && GEO.matcher(name).find();
    }

    public String nameTier() {
        if (!tierDone) {
            nameTier = Quality.fromName(name);
            tierDone = true;
        }
        return nameTier;
    }

    /** Works out every cached detail now (call from a background thread). */
    public void warmUp() {
        sortKey();
        groupSortKey();
        mergeKeyBase();
        streamNorm();
        baseName();
        nameTier();
    }

    /** Normalises header names so "user-agent", "http-user-agent", "referrer" etc. all match. */
    public static String canonicalHeader(String raw) {
        String k = raw.trim();
        String l = k.toLowerCase(Locale.ROOT);
        if (l.startsWith("http-")) l = l.substring(5);
        switch (l) {
            case "user-agent":
            case "useragent":
                return UA;
            case "referer":
            case "referrer":
                return REFERER;
            case "origin":
                return ORIGIN;
            case "cookie":
                return COOKIE;
            default:
                return k;
        }
    }
}
