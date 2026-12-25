package com.zaa.player;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Home Theatre's saved things: the add-on link, and what you were watching and where. */
final class TheatreStore {

    /** Key in the PIN lock list. */
    static final String LOCK_KEY = "theatre:";
    private static final int MAX_WATCHED = 40;

    /** A film, or the show an episode belongs to, with the last position. */
    static final class Watched {
        String type, id, name, poster;
        /** The film or episode to continue, and its label ("S01E05 · Title"; empty for a film). */
        String videoId, label = "";
        long posMs, durMs;

        Watched copy() {
            return fromJson(toJson());
        }

        JSONObject toJson() {
            try {
                return new JSONObject().put("type", type).put("id", id).put("name", name).put("poster", poster)
                        .put("videoId", videoId).put("label", label).put("pos", posMs).put("dur", durMs);
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        }

        static Watched fromJson(JSONObject o) {
            Watched w = new Watched();
            w.type = o.optString("type");
            w.id = o.optString("id");
            w.name = o.optString("name");
            w.poster = o.optString("poster");
            w.videoId = o.optString("videoId");
            w.label = o.optString("label");
            w.posMs = o.optLong("pos");
            w.durMs = o.optLong("dur");
            return w;
        }
    }

    /** What the player's list holds: address in the list -> the film or episode. */
    static Map<String, Watched> queued = new HashMap<>();

    private TheatreStore() {}

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("theatre", Context.MODE_PRIVATE);
    }

    /** When a film's link can't start, try the next by itself. Live TV has its own setting. */
    static boolean autoSwitch(Context c) {
        return prefs(c).getBoolean("autoSwitch", true);
    }

    static void setAutoSwitch(Context c, boolean on) {
        prefs(c).edit().putBoolean("autoSwitch", on).apply();
    }

    /** Look for subtitles on the internet when a film brings none in English; otherwise only when asked in the player. */
    static boolean onlineSubtitles(Context c) {
        return prefs(c).getBoolean("onlineSubtitles", true);
    }

    static void setOnlineSubtitles(Context c, boolean on) {
        prefs(c).edit().putBoolean("onlineSubtitles", on).apply();
    }

    /**
     * The add-on that came with the access code, kept for when the Worker can't be reached. It isn't
     * the viewer's own: never shown, exported or shared.
     */
    static String preloaded(Context c) {
        return prefs(c).getString("preloaded", null);
    }

    static void setPreloaded(Context c, String link) {
        prefs(c).edit().putString("preloaded", link).apply();
    }

    /** The viewer's own add-on, or null. */
    static String link(Context c) {
        return prefs(c).getString("link", null);
    }

    static void setLink(Context c, String link) {
        prefs(c).edit().putString("link", link).apply();
    }

    static List<Watched> watched(Context c) {
        List<Watched> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(prefs(c).getString("watched", "[]"));
            for (int i = 0; i < a.length(); i++) out.add(Watched.fromJson(a.getJSONObject(i)));
        } catch (JSONException ignored) {
        }
        return out;
    }

    private static void save(Context c, List<Watched> l) {
        JSONArray a = new JSONArray();
        for (int i = 0; i < l.size() && i < MAX_WATCHED; i++) a.put(l.get(i).toJson());
        prefs(c).edit().putString("watched", a.toString()).apply();
    }

    static void forget(Context c, String type, String id) {
        List<Watched> l = watched(c);
        for (int i = l.size() - 1; i >= 0; i--) {
            if (l.get(i).id.equals(id) && l.get(i).type.equals(type)) l.remove(i);
        }
        save(c, l);
    }

    /** Where to start: the place it was left at, or 0. */
    static long position(Context c, String ref) {
        Watched q = queued.get(ref);
        if (q == null) return 0;
        for (Watched w : watched(c)) {
            if (w.id.equals(q.id) && w.type.equals(q.type) && w.videoId.equals(q.videoId)) return w.posMs;
        }
        return 0;
    }

    /** Nearly over: the credits are running. */
    static boolean isFinished(long posMs, long durMs) {
        return durMs > 0 && posMs >= durMs * 95 / 100;
    }

    /** Remembers the place. A finished film goes; a finished episode moves on to {@code nextRef}, if any. */
    static void remember(Context c, String ref, long posMs, long durMs, String nextRef) {
        Watched q = queued.get(ref);
        if (q == null) return;
        Watched w = q.copy();
        w.posMs = posMs;
        w.durMs = durMs;
        if (isFinished(posMs, durMs)) {
            Watched next = nextRef != null ? queued.get(nextRef) : null;
            w = next != null && next.id.equals(q.id) ? next.copy() : null;
        }
        forget(c, q.type, q.id);
        if (w == null) return;
        List<Watched> l = watched(c);
        l.add(0, w);
        save(c, l);
    }
}
