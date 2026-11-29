package com.tonton.player;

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

    private static final String PREFS = "tonton";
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

    public static void deleteSource(Context c, String id) {
        List<Source> list = sources(c);
        List<Source> keep = new ArrayList<>();
        for (Source s : list) if (!s.id.equals(id)) keep.add(s);
        writeSources(c, keep);
        cacheFile(c, id).delete();
        if (id.equals(prefs(c).getString(KEY_CURRENT, null))) {
            setCurrent(c, keep.isEmpty() ? null : keep.get(0).id);
        }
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
