package com.zaa.player;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Community add-ons for YouTube videos (background thread, network):
 *  - SponsorBlock (sponsor.ajay.app): segments to skip (sponsors, self-promotion, like/subscribe
 *    reminders, intros…). Looked up by a 4-character hash prefix, so the server never learns
 *    which video is playing.
 *  - Return YouTube Dislike (returnyoutubedislikeapi.com): like and dislike counts.
 *  - DeArrow (sponsor.ajay.app): community titles instead of clickbait ones.
 * SponsorBlock and DeArrow data is CC BY-NC-SA 4.0 (sponsor.ajay.app); fine for personal use.
 */
public final class YtExtras {

    /** SponsorBlock categories, in the order shown in Settings. */
    public static final String[] CATEGORIES = {"sponsor", "selfpromo", "interaction", "intro", "outro",
            "preview", "music_offtopic", "filler"};
    public static final String[] CATEGORY_NAMES = {"Sponsors", "Self-promotion",
            "Like / subscribe reminders", "Intros", "End cards & credits", "Previews & recaps",
            "Non-music parts of music videos", "Filler & tangents"};
    public static final String DEFAULT_CATEGORIES = "sponsor,selfpromo,interaction,intro";

    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).build();

    private YtExtras() {}

    /** A part of the video to skip: start/end in milliseconds and its category. */
    public static final class Segment {
        public final long startMs, endMs;
        public final String category;

        Segment(long startMs, long endMs, String category) {
            this.startMs = startMs;
            this.endMs = endMs;
            this.category = category;
        }
    }

    /** SponsorBlock segments for the wanted categories, sorted by start; empty when none or offline. */
    public static List<Segment> segments(String videoId, String categoriesCsv) {
        List<Segment> out = new ArrayList<>();
        if (videoId == null || categoriesCsv == null || categoriesCsv.isEmpty()) return out;
        try {
            JSONArray cats = new JSONArray();
            for (String c : categoriesCsv.split(",")) if (!c.trim().isEmpty()) cats.put(c.trim());
            String url = "https://sponsor.ajay.app/api/skipSegments/" + sha256(videoId).substring(0, 4)
                    + "?categories=" + URLEncoder.encode(cats.toString(), "UTF-8")
                    + "&actionTypes=" + URLEncoder.encode("[\"skip\"]", "UTF-8");
            String body = get(url);
            if (body == null) return out;
            JSONArray videos = new JSONArray(body);
            for (int i = 0; i < videos.length(); i++) {
                JSONObject v = videos.getJSONObject(i);
                if (!videoId.equals(v.optString("videoID"))) continue;
                JSONArray segs = v.optJSONArray("segments");
                if (segs == null) continue;
                for (int j = 0; j < segs.length(); j++) {
                    JSONObject s = segs.getJSONObject(j);
                    JSONArray se = s.optJSONArray("segment");
                    if (se == null || se.length() < 2) continue;
                    long a = Math.round(se.getDouble(0) * 1000), b = Math.round(se.getDouble(1) * 1000);
                    if (b - a >= 1000) out.add(new Segment(a, b, s.optString("category")));
                }
            }
            Collections.sort(out, (x, y) -> Long.compare(x.startMs, y.startMs));
        } catch (Exception e) {
            AppLog.w("youtube", "SponsorBlock lookup failed: " + e.getClass().getSimpleName());
        }
        return out;
    }

    /** {likes, dislikes} from Return YouTube Dislike, or null. */
    public static long[] votes(String videoId) {
        if (videoId == null) return null;
        try {
            String body = get("https://returnyoutubedislikeapi.com/votes?videoId=" + videoId);
            if (body == null) return null;
            JSONObject o = new JSONObject(body);
            return new long[]{o.optLong("likes", -1), o.optLong("dislikes", -1)};
        } catch (Exception e) {
            return null;
        }
    }

    /** DeArrow's community title for the video, or null when there is none worth using. */
    public static String betterTitle(String videoId) {
        if (videoId == null) return null;
        try {
            String body = get("https://sponsor.ajay.app/api/branding?videoID=" + videoId);
            if (body == null) return null;
            JSONArray titles = new JSONObject(body).optJSONArray("titles");
            if (titles == null) return null;
            for (int i = 0; i < titles.length(); i++) {
                JSONObject t = titles.getJSONObject(i);
                if (t.optBoolean("original")) continue;
                if (!t.optBoolean("locked") && t.optInt("votes", -1) < 0) continue;
                String s = t.optString("title", "").trim();
                if (s.startsWith(">")) s = s.substring(1).trim(); // ">" = keep the casing as written
                if (!s.isEmpty()) return s;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public static String categoryName(String id) {
        for (int i = 0; i < CATEGORIES.length; i++) if (CATEGORIES[i].equals(id)) return CATEGORY_NAMES[i];
        return id;
    }

    /** "12.3K" style counts. */
    public static String shortCount(long n) {
        if (n < 0) return "?";
        if (n >= 1_000_000) return String.format(Locale.US, "%.1fM", n / 1e6);
        if (n >= 10_000) return String.format(Locale.US, "%.0fK", n / 1e3);
        if (n >= 1_000) return String.format(Locale.US, "%.1fK", n / 1e3);
        return String.valueOf(n);
    }

    private static String get(String url) throws Exception {
        Request req = new Request.Builder().url(url).header("User-Agent", "abah2jer").build();
        try (Response r = HTTP.newCall(req).execute()) {
            if (!r.isSuccessful() || r.body() == null) return null;
            return r.body().string();
        }
    }

    private static String sha256(String s) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        StringBuilder b = new StringBuilder();
        for (byte x : d) b.append(String.format(Locale.US, "%02x", x));
        return b.toString();
    }
}
