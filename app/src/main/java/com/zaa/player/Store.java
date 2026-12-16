package com.zaa.player;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Saved playlists, the current playlist and favourites. */
public final class Store {

    private static final String PREFS = "tonton"; // storage name from the first version (keeps your data)
    private static final String KEY_SOURCES = "sources";
    private static final String KEY_CURRENT = "current";
    private static final String KEY_FAVS = "favourites";

    private Store() {}

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // ---------- playlists ----------

    public static List<Source> sources(Context c) {
        List<Source> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(prefs(c).getString(KEY_SOURCES, "[]"));
            for (int i = 0; i < arr.length(); i++) out.add(Source.fromJson(arr.getJSONObject(i)));
        } catch (JSONException ignored) {
        }
        return out;
    }

    public static Source source(Context c, String id) {
        if (id == null) return null;
        for (Source s : sources(c)) if (s.id.equals(id)) return s;
        return null;
    }

    public static void saveSource(Context c, Source src) {
        List<Source> list = sources(c);
        boolean replaced = false;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id.equals(src.id)) {
                list.set(i, src);
                replaced = true;
            }
        }
        if (!replaced) list.add(src);
        writeSources(c, list);
    }

    /** Folds every YouTube-only playlist into the first one, called "YouTube". True when something changed. */
    public static boolean mergeYouTubeSources(Context c) {
        List<Source> yt = new ArrayList<>();
        for (Source s : sources(c)) {
            if (Source.TYPE_URL.equals(s.type) && YouTube.isYouTubeLinks(s.url)) yt.add(s);
        }
        if (yt.size() < 2) return false;
        Source keep = yt.get(0);
        List<String> links = YouTube.links(keep.url);
        for (int i = 1; i < yt.size(); i++) {
            for (String l : YouTube.links(yt.get(i).url)) if (!links.contains(l)) links.add(l);
        }
        keep.url = android.text.TextUtils.join("\n", links);
        if (ChannelLoader.isAutoName(keep.name)) keep.name = "YouTube";
        saveSource(c, keep);
        cacheFile(c, keep.id).delete();
        for (int i = 1; i < yt.size(); i++) deleteSource(c, yt.get(i).id);
        return true;
    }

    /** The "Saved links" playlist, or null if nothing was saved yet. */
    public static Source savedLinksSource(Context c) {
        for (Source s : sources(c)) if (Source.TYPE_LINKS.equals(s.type)) return s;
        return null;
    }

    /** A saved link to star once its playlist has loaded (its row name isn't known before that). */
    public static void setPendingFavourite(Context c, String url) {
        prefs(c).edit().putString("pendingFavUrl", url).apply();
    }

    public static String pendingFavourite(Context c) {
        return prefs(c).getString("pendingFavUrl", null);
    }

    /** The YouTube folder, or null if there isn't one yet. */
    public static Source youTubeSource(Context c) {
        for (Source s : sources(c)) {
            if (Source.TYPE_URL.equals(s.type) && YouTube.isYouTubeLinks(s.url)) return s;
        }
        return null;
    }

    public static void deleteSource(Context c, String id) {
        List<Source> list = sources(c);
        List<Source> keep = new ArrayList<>();
        for (Source s : list) if (!s.id.equals(id)) keep.add(s);
        writeSources(c, keep);
        cacheFile(c, id).delete();
        deleteRepoDir(c, id);
        if (id.equals(prefs(c).getString(KEY_CURRENT, null))) {
            setCurrent(c, keep.isEmpty() ? null : keep.get(0).id);
        }
        cleanupOrphans(c); // forget everything that belonged to the deleted playlist
    }

    /** The playlist id inside a saved key: "p:ID", "f:ID|list", "g:ID|group", or a channel key "ID|name". */
    static String sourceIdIn(String key) {
        String k = key;
        if (k.startsWith("p:")) return k.substring(2);
        if (k.startsWith("f:") || k.startsWith("g:") || k.startsWith("h:")) k = k.substring(2);
        int bar = k.indexOf('|');
        return bar > 0 ? k.substring(0, bar) : null;
    }

    /**
     * Removes hidden/locked rows, favourites, recently watched, per-channel settings and statuses
     * of playlists that no longer exist. Safe to call any time; also fixes leftovers from older versions.
     */
    public static void cleanupOrphans(Context c) {
        Set<String> ids = new HashSet<>();
        for (Source s : sources(c)) ids.add(s.id);
        SharedPreferences p = prefs(c);
        SharedPreferences.Editor e = p.edit();
        boolean changed = false;

        for (String setKey : new String[]{"hidden", "locked", KEY_FAVS}) {
            Set<String> in = p.getStringSet(setKey, new HashSet<>());
            Set<String> out = new HashSet<>();
            for (String k : in) {
                String sid = sourceIdIn(k);
                if (sid == null || ids.contains(sid)) out.add(k);
                else e.remove("hiddenLabel:" + k);
            }
            if (out.size() != in.size()) {
                e.putStringSet(setKey, out);
                changed = true;
            }
        }
        List<String> recent = recent(c);
        List<String> keepRecent = new ArrayList<>();
        for (String k : recent) {
            String sid = sourceIdIn(k);
            if (sid == null || ids.contains(sid)) keepRecent.add(k);
        }
        if (keepRecent.size() != recent.size()) {
            e.putString("recent", new JSONArray(keepRecent).toString());
            changed = true;
        }
        if (changed) e.apply();

        // per-channel memory ("r:/a:/c:" + channel key) and measured quality
        for (SharedPreferences sp : new SharedPreferences[]{memPrefs(c), qualityPrefs(c)}) {
            SharedPreferences.Editor se = sp.edit();
            boolean any = false;
            for (String k : sp.getAll().keySet()) {
                String ck = k.length() > 2 && k.charAt(1) == ':' && sp == memPrefs(c) ? k.substring(2) : k;
                String sid = sourceIdIn(ck);
                if (sid != null && !ids.contains(sid)) {
                    se.remove(k);
                    any = true;
                }
            }
            if (any) se.apply();
        }
        StatusStore.get(c).removeSourcesExcept(ids);
    }

    private static void writeSources(Context c, List<Source> list) {
        JSONArray arr = new JSONArray();
        try {
            for (Source s : list) arr.put(s.toJson());
        } catch (JSONException ignored) {
        }
        prefs(c).edit().putString(KEY_SOURCES, arr.toString()).apply();
    }

    public static int bufferMode(Context c) {
        return BufferMode.clamp(prefs(c).getInt("bufferMode", BufferMode.BALANCED));
    }

    public static void setBufferMode(Context c, int mode) {
        prefs(c).edit().putInt("bufferMode", BufferMode.clamp(mode)).apply();
    }

    public static int qualityCap(Context c) {
        return QualityCap.clamp(prefs(c).getInt("qualityCap", QualityCap.DEFAULT));
    }

    public static void setQualityCap(Context c, int cap) {
        prefs(c).edit().putInt("qualityCap", QualityCap.clamp(cap)).apply();
    }

    /**
     * Block DRM-protected channels up front with the 🔒 message (default on). When off, no function
     * blocks playback: every channel is attempted and failures surface as ordinary errors. Key and
     * licence handling are untouched — they only help playback, never block it.
     */
    public static boolean drmBlock(Context c) {
        return prefs(c).getBoolean("drmBlock", true);
    }

    public static void setDrmBlock(Context c, boolean on) {
        prefs(c).edit().putBoolean("drmBlock", on).apply();
    }

    /** Ad breaks a channel marks (SCTE-35): 0 = leave alone, 1 = mute, 2 = mute and dim. Default mute. */
    public static int adBreakMode(Context c) {
        return Math.max(0, Math.min(2, prefs(c).getInt("adBreakMode", 1)));
    }

    public static void setAdBreakMode(Context c, int mode) {
        prefs(c).edit().putInt("adBreakMode", mode).apply();
    }

    /** Skip a show's intro by itself once it has been marked (default off: show a button). */
    public static boolean autoSkipIntro(Context c) {
        return prefs(c).getBoolean("autoSkipIntro", false);
    }

    public static void setAutoSkipIntro(Context c, boolean on) {
        prefs(c).edit().putBoolean("autoSkipIntro", on).apply();
    }

    /** Look for app updates once a day on start (default on). */
    public static boolean autoUpdateCheck(Context c) {
        return prefs(c).getBoolean("autoUpdateCheck", true);
    }

    public static void setAutoUpdateCheck(Context c, boolean on) {
        prefs(c).edit().putBoolean("autoUpdateCheck", on).apply();
    }

    /** Send anonymous crash reports (on unless turned off in Settings). */
    public static boolean crashReports(Context c) {
        return prefs(c).getBoolean("crashReports", true);
    }

    public static void setCrashReports(Context c, boolean on) {
        prefs(c).edit().putBoolean("crashReports", on).apply();
    }

    public static long lastUpdateCheck(Context c) {
        return prefs(c).getLong("lastUpdateCheck", 0);
    }

    public static void setLastUpdateCheck(Context c, long t) {
        prefs(c).edit().putLong("lastUpdateCheck", t).apply();
    }

    /** Release tag the viewer chose to skip, or null. */
    public static String skippedUpdate(Context c) {
        return prefs(c).getString("skippedUpdate", null);
    }

    public static void setSkippedUpdate(Context c, String tag) {
        prefs(c).edit().putString("skippedUpdate", tag).apply();
    }

    /** SponsorBlock categories to skip on YouTube videos, comma-separated ("" = off). */
    public static String sponsorCategories(Context c) {
        return prefs(c).getString("sbCategories", YtExtras.DEFAULT_CATEGORIES);
    }

    public static void setSponsorCategories(Context c, String csv) {
        prefs(c).edit().putString("sbCategories", csv == null ? "" : csv).apply();
    }

    /** Show like/dislike counts (Return YouTube Dislike) on YouTube videos. */
    public static boolean ytVotes(Context c) {
        return prefs(c).getBoolean("ytVotes", true);
    }

    public static void setYtVotes(Context c, boolean on) {
        prefs(c).edit().putBoolean("ytVotes", on).apply();
    }

    /** Replace clickbait YouTube titles with community ones (DeArrow). */
    public static boolean ytDeArrow(Context c) {
        return prefs(c).getBoolean("ytDeArrow", true);
    }

    public static void setYtDeArrow(Context c, boolean on) {
        prefs(c).edit().putBoolean("ytDeArrow", on).apply();
    }

    /** Intro/credits marks for a show (see {@link IntroSkip}); never null. */
    public static IntroSkip.Marks introMarks(Context c, String showKey) {
        if (showKey == null) return new IntroSkip.Marks();
        return IntroSkip.Marks.decode(introPrefs(c).getString(showKey, null));
    }

    public static void setIntroMarks(Context c, String showKey, IntroSkip.Marks m) {
        if (showKey == null) return;
        if (m == null || m.isEmpty()) introPrefs(c).edit().remove(showKey).apply();
        else introPrefs(c).edit().putString(showKey, m.encode()).apply();
    }

    private static SharedPreferences introPrefs(Context c) {
        return c.getSharedPreferences("intro-marks", Context.MODE_PRIVATE);
    }

    /** Show captions automatically when a stream has them (default on). */
    public static boolean captionsOn(Context c) {
        return prefs(c).getBoolean("captionsOn", true);
    }

    public static void setCaptionsOn(Context c, boolean on) {
        prefs(c).edit().putBoolean("captionsOn", on).apply();
    }

    /** Switch the TV's refresh rate to match the channel (smooth motion). */
    public static boolean matchFrameRate(Context c) {
        return prefs(c).getBoolean("matchFrameRate", true);
    }

    public static void setMatchFrameRate(Context c, boolean on) {
        prefs(c).edit().putBoolean("matchFrameRate", on).apply();
    }

    /** Even out loudness between channels. */
    public static boolean levelVolume(Context c) {
        return prefs(c).getBoolean("levelVolume", true);
    }

    public static void setLevelVolume(Context c, boolean on) {
        prefs(c).edit().putBoolean("levelVolume", on).apply();
    }

    /**
     * Send Dolby / DTS sound to the TV untouched (for a soundbar or receiver). Off by default:
     * many TVs report Dolby support over HDMI but stay silent, so abah2jer decodes it to stereo.
     */
    public static boolean dolbyPassthrough(Context c) {
        return prefs(c).getBoolean("dolbyPassthrough", false);
    }

    public static void setDolbyPassthrough(Context c, boolean on) {
        prefs(c).edit().putBoolean("dolbyPassthrough", on).apply();
    }

    /** Last audio language picked by the user (ISO code), or null. */
    public static String audioLanguage(Context c) {
        return prefs(c).getString("audioLanguage", null);
    }

    public static void setAudioLanguage(Context c, String lang) {
        prefs(c).edit().putString("audioLanguage", lang).apply();
    }

    /** Show one row per channel when the same channel comes from several links/playlists. */
    public static boolean hideDuplicates(Context c) {
        return prefs(c).getBoolean("hideDuplicates", true);
    }

    public static void setHideDuplicates(Context c, boolean on) {
        prefs(c).edit().putBoolean("hideDuplicates", on).apply();
    }

    /** Same stream under another token, referer or http(s) counts as one channel. */
    public static boolean matchStreams(Context c) {
        return prefs(c).getBoolean("matchStreams", true);
    }

    public static void setMatchStreams(Context c, boolean on) {
        prefs(c).edit().putBoolean("matchStreams", on).apply();
        Dedupe.matchStreams = on;
    }

    /** When a link fails in the player, try the channel's other links by itself. */
    public static boolean autoSwitchLinks(Context c) {
        return prefs(c).getBoolean("autoSwitchLinks", true);
    }

    public static void setAutoSwitchLinks(Context c, boolean on) {
        prefs(c).edit().putBoolean("autoSwitchLinks", on).apply();
    }

    /** Channel names that must never be merged with same-named channels. */
    public static Set<String> neverMerge(Context c) {
        return new HashSet<>(prefs(c).getStringSet("neverMerge", new HashSet<>()));
    }

    public static void addNeverMerge(Context c, String nameKey) {
        Set<String> s = neverMerge(c);
        s.add(nameKey);
        prefs(c).edit().putStringSet("neverMerge", s).apply();
        Dedupe.neverMerge = s;
    }

    public static void clearNeverMerge(Context c) {
        prefs(c).edit().remove("neverMerge").apply();
        Dedupe.neverMerge = new HashSet<>();
    }

    /** Check every channel once in the background while the main screen is open. */
    public static boolean sweepEnabled(Context c) {
        return prefs(c).getBoolean("sweep", true);
    }

    public static void setSweepEnabled(Context c, boolean on) {
        prefs(c).edit().putBoolean("sweep", on).apply();
    }

    // ---------- recently watched ----------

    private static final int MAX_RECENT = 30;

    /** Most recent first. */
    public static List<String> recent(Context c) {
        List<String> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(prefs(c).getString("recent", "[]"));
            for (int i = 0; i < a.length(); i++) out.add(a.getString(i));
        } catch (JSONException ignored) {
        }
        return out;
    }

    public static void addRecent(Context c, String key) {
        if (key == null) return;
        List<String> l = recent(c);
        l.remove(key);
        l.add(0, key);
        while (l.size() > MAX_RECENT) l.remove(l.size() - 1);
        prefs(c).edit().putString("recent", new JSONArray(l).toString()).apply();
    }

    public static void removeRecent(Context c, String key) {
        List<String> l = recent(c);
        if (l.remove(key)) prefs(c).edit().putString("recent", new JSONArray(l).toString()).apply();
    }

    public static void clearRecent(Context c) {
        prefs(c).edit().putString("recent", "[]").apply();
    }

    /** Reopen the last channel when the app starts. */
    public static boolean resumeLast(Context c) {
        return prefs(c).getBoolean("resumeLast", false);
    }

    public static void setResumeLast(Context c, boolean on) {
        prefs(c).edit().putBoolean("resumeLast", on).apply();
    }

    // ---------- hidden playlists / lists / groups ----------

    public static Set<String> hidden(Context c) {
        return new HashSet<>(prefs(c).getStringSet("hidden", new HashSet<>()));
    }

    public static void setHidden(Context c, Set<String> keys) {
        prefs(c).edit().putStringSet("hidden", new HashSet<>(keys)).apply();
    }

    /** Readable names for hidden rows, so they can be listed for un-hiding. */
    public static String hiddenLabel(Context c, String key) {
        return prefs(c).getString("hiddenLabel:" + key, key);
    }

    public static void setHiddenLabel(Context c, String key, String label) {
        prefs(c).edit().putString("hiddenLabel:" + key, label).apply();
    }

    // ---------- per-event stream links hidden by the viewer ----------
    private static String hiddenLinkKey(String eventKey, String urlKey) {
        return eventKey + "\\n" + urlKey;
    }

    public static boolean isLinkHidden(Context c, String eventKey, String urlKey) {
        if (eventKey == null || urlKey == null) return false;
        return prefs(c).getStringSet("hiddenLinks", new HashSet<>())
                .contains(hiddenLinkKey(eventKey, urlKey));
    }

    public static void setLinkHidden(Context c, String eventKey, String urlKey, boolean hidden) {
        if (eventKey == null || urlKey == null) return;
        Set<String> keys = new HashSet<>(prefs(c).getStringSet("hiddenLinks", new HashSet<>()));
        String key = hiddenLinkKey(eventKey, urlKey);
        if (hidden) keys.add(key); else keys.remove(key);
        prefs(c).edit().putStringSet("hiddenLinks", keys).apply();
    }

    public static int hiddenLinkCount(Context c, String eventKey, List<String> urlKeys) {
        int count = 0;
        for (String url : urlKeys) if (isLinkHidden(c, eventKey, url)) count++;
        return count;
    }

    // ---------- per-channel memory: picture size, audio language, working copy ----------

    private static SharedPreferences memPrefs(Context c) {
        return c.getSharedPreferences("channelMemory", Context.MODE_PRIVATE);
    }

    public static int rememberedResize(Context c, String key) {
        return key == null ? -1 : memPrefs(c).getInt("r:" + key, -1);
    }

    public static void rememberResize(Context c, String key, int mode) {
        if (key != null) memPrefs(c).edit().putInt("r:" + key, mode).apply();
    }

    public static String rememberedAudio(Context c, String key) {
        return key == null ? null : memPrefs(c).getString("a:" + key, null);
    }

    public static void rememberAudio(Context c, String key, String lang) {
        if (key != null) memPrefs(c).edit().putString("a:" + key, lang).apply();
    }

    /** The link that last worked for this channel (when its own link had failed). */
    public static String rememberedCopy(Context c, String key) {
        return key == null ? null : memPrefs(c).getString("c:" + key, null);
    }

    public static void rememberCopy(Context c, String key, String url) {
        if (key == null) return;
        if (url == null) memPrefs(c).edit().remove("c:" + key).apply();
        else memPrefs(c).edit().putString("c:" + key, url).apply();
    }

    // ---------- PIN lock (nothing is locked until you lock something) ----------

    public static Set<String> locked(Context c) {
        return new HashSet<>(prefs(c).getStringSet("locked", new HashSet<>()));
    }

    public static void setLocked(Context c, Set<String> keys) {
        prefs(c).edit().putStringSet("locked", new HashSet<>(keys)).apply();
    }

    public static String pinHash(Context c) {
        return prefs(c).getString("pinHash", null);
    }

    public static void setPinHash(Context c, String hash) {
        prefs(c).edit().putString("pinHash", hash).apply();
    }

    public static String hashPin(String pin) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(("zaa-pin:" + pin).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder();
            for (byte x : d) b.append(String.format("%02x", x & 0xff));
            return b.toString();
        } catch (Exception e) {
            return null; // never store the PIN itself
        }
    }

    public static boolean checkPin(Context c, String pin) {
        String h = pinHash(c);
        String given = hashPin(pin);
        return h != null && given != null && h.equals(given);
    }

    // ---------- PIN recovery code (for a forgotten PIN) ----------

    public static String recoveryHash(Context c) {
        return prefs(c).getString("pinRecovery", null);
    }

    public static void setRecoveryHash(Context c, String hash) {
        prefs(c).edit().putString("pinRecovery", hash).apply();
    }

    private static String normaliseRecovery(String code) {
        return code == null ? "" : code.toUpperCase(java.util.Locale.US).replaceAll("[^A-Z0-9]", "");
    }

    /** Makes a new recovery code (replacing any old one) and returns it, e.g. "K7M2-Q9XP". Only its hash is kept. */
    public static String newRecoveryCode(Context c) {
        final String abc = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"; // no 0/O, 1/I/L
        java.security.SecureRandom rnd = new java.security.SecureRandom();
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            if (i == 4) b.append('-');
            b.append(abc.charAt(rnd.nextInt(abc.length())));
        }
        String code = b.toString();
        setRecoveryHash(c, hashPin("recovery:" + normaliseRecovery(code)));
        return code;
    }

    public static boolean checkRecovery(Context c, String code) {
        String h = recoveryHash(c);
        String n = normaliseRecovery(code);
        return h != null && n.length() == 8 && h.equals(hashPin("recovery:" + n));
    }

    /** Names you gave YouTube links (video id or link -> name); they win over YouTube's own. */
    public static String ytName(Context c, String link) {
        String id = YouTube.videoId(link);
        try {
            return new org.json.JSONObject(prefs(c).getString("ytNames", "{}")).optString(id != null ? id : link, null);
        } catch (org.json.JSONException e) {
            return null;
        }
    }

    public static void setYtName(Context c, String link, String name) {
        String id = YouTube.videoId(link);
        try {
            org.json.JSONObject o = new org.json.JSONObject(prefs(c).getString("ytNames", "{}"));
            if (name == null || name.trim().isEmpty()) o.remove(id != null ? id : link);
            else o.put(id != null ? id : link, name.trim());
            prefs(c).edit().putString("ytNames", o.toString()).apply();
        } catch (org.json.JSONException ignored) {
        }
    }

    public static void setFavourites(Context c, Set<String> favs) {
        prefs(c).edit().putStringSet(KEY_FAVS, new HashSet<>(favs)).apply();
    }

    /** Picture-in-picture on phones when leaving the player. */
    public static boolean pipEnabled(Context c) {
        return prefs(c).getBoolean("pip", true);
    }

    public static void setPipEnabled(Context c, boolean on) {
        prefs(c).edit().putBoolean("pip", on).apply();
    }

    // ---------- mobile data used today ----------

    private static String today() {
        return new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(new java.util.Date());
    }

    public static long mobileBytesToday(Context c) {
        return prefs(c).getLong("mobileBytes:" + today(), 0);
    }

    public static void addMobileBytes(Context c, long bytes) {
        if (bytes <= 0) return;
        String k = "mobileBytes:" + today();
        SharedPreferences p = prefs(c);
        p.edit().putLong(k, p.getLong(k, 0) + bytes).apply();
    }

    public static boolean sortAz(Context c) {
        return prefs(c).getBoolean("sortAz", false);
    }

    public static void setSortAz(Context c, boolean on) {
        prefs(c).edit().putBoolean("sortAz", on).apply();
    }

    public static Source current(Context c) {
        Source s = source(c, prefs(c).getString(KEY_CURRENT, null));
        if (s != null) return s;
        List<Source> all = sources(c);
        return all.isEmpty() ? null : all.get(0);
    }

    public static void setCurrent(Context c, String id) {
        prefs(c).edit().putString(KEY_CURRENT, id).apply();
    }

    public static File cacheFile(Context c, String sourceId) {
        return new File(c.getFilesDir(), "channels_" + sourceId + ".tsv");
    }

    /** Each GitHub list's last download and its ETag, so unchanged lists aren't downloaded again. */
    public static File repoDir(Context c, String sourceId) {
        return new File(c.getCacheDir(), "repo_" + sourceId);
    }

    static void deleteRepoDir(Context c, String sourceId) {
        File[] files = repoDir(c, sourceId).listFiles();
        if (files != null) for (File f : files) //noinspection ResultOfMethodCallIgnored
            f.delete();
        //noinspection ResultOfMethodCallIgnored
        repoDir(c, sourceId).delete();
    }

    // ---------- measured quality ----------

    private static SharedPreferences qualityPrefs(Context c) {
        return c.getSharedPreferences("quality", Context.MODE_PRIVATE);
    }

    /** Video heights measured while watching, keyed like favourites. */
    public static Map<String, Integer> measuredHeights(Context c) {
        Map<String, Integer> out = new HashMap<>();
        for (Map.Entry<String, ?> e : qualityPrefs(c).getAll().entrySet()) {
            if (e.getValue() instanceof Integer) out.put(e.getKey(), (Integer) e.getValue());
        }
        return out;
    }

    public static void saveMeasuredHeight(Context c, String key, int height) {
        SharedPreferences p = qualityPrefs(c);
        if (p.getInt(key, -1) != height) p.edit().putInt(key, height).apply();
    }

    // ---------- offline channels ----------

    private static SharedPreferences offlinePrefs(Context c) {
        return c.getSharedPreferences("offline", Context.MODE_PRIVATE);
    }

    /** Channels that failed to play: key -> time they were last checked (ms). */
    public static Map<String, Long> offline(Context c) {
        Map<String, Long> out = new HashMap<>();
        for (Map.Entry<String, ?> e : offlinePrefs(c).getAll().entrySet()) {
            if (e.getValue() instanceof Long) out.put(e.getKey(), (Long) e.getValue());
        }
        return out;
    }

    /** Marks a channel offline, or records that it is still offline after a check. */
    public static void markOffline(Context c, String key) {
        offlinePrefs(c).edit().putLong(key, System.currentTimeMillis()).apply();
    }

    /** Saves a whole round of offline re-checks at once (one write instead of hundreds). */
    public static void applyOfflineResults(Context c, Set<String> backOnline, Set<String> stillDown) {
        SharedPreferences.Editor e = offlinePrefs(c).edit();
        for (String k : backOnline) e.remove(k);
        long now = System.currentTimeMillis();
        for (String k : stillDown) e.putLong(k, now);
        e.apply();
    }

    public static void markOnline(Context c, String key) {
        SharedPreferences p = offlinePrefs(c);
        if (p.contains(key)) p.edit().remove(key).apply();
    }

    // ---------- favourites ----------

    public static String favKey(Source s, Channel ch) {
        return channelKey(s.id, ch);
    }

    public static String channelKey(String sourceId, Channel ch) {
        return sourceId + "|" + ch.name;
    }

    public static Set<String> favourites(Context c) {
        return new HashSet<>(prefs(c).getStringSet(KEY_FAVS, new HashSet<>()));
    }

    /** Returns true if the channel is now a favourite. */
    public static boolean toggleFavourite(Context c, String key) {
        Set<String> favs = favourites(c);
        boolean nowFav;
        if (favs.contains(key)) {
            favs.remove(key);
            nowFav = false;
        } else {
            favs.add(key);
            nowFav = true;
        }
        prefs(c).edit().putStringSet(KEY_FAVS, favs).apply();
        return nowFav;
    }
}
