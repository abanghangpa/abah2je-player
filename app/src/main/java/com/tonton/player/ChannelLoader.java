package com.tonton.player;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Loads channels for a playlist, from cache or from the network. Call off the main thread. */
public final class ChannelLoader {

    private ChannelLoader() {}

    public static List<Channel> load(Context ctx, Source s, boolean refresh) throws Exception {
        File cache = Store.cacheFile(ctx, s.id);
        if (!refresh) {
            List<Channel> cached = ChannelCache.read(cache);
            if (cached != null && !cached.isEmpty()) return cached;
        }
        List<Channel> list;
        if (Source.TYPE_XTREAM.equals(s.type)) {
            list = loadXtream(ctx, s);
        } else {
            try (InputStream in = Http.open(ctx, s.url, s.userAgent)) {
                list = M3uParser.parse(new InputStreamReader(in, StandardCharsets.UTF_8));
            }
        }
        if (list.isEmpty()) throw new IOException("No channels found in this playlist");
        try {
            ChannelCache.write(cache, list);
        } catch (IOException ignored) {
        }
        return list;
    }

    private static List<Channel> loadXtream(Context ctx, Source s) throws Exception {
        String base = Xtream.normalizeServer(s.server);
        String api = base + "/player_api.php?username=" + enc(s.username) + "&password=" + enc(s.password);

        String authText = Http.getString(ctx, api, s.userAgent).trim();
        if (authText.startsWith("{")) {
            JSONObject auth = new JSONObject(authText);
            JSONObject info = auth.optJSONObject("user_info");
            if (info != null) {
                if (info.optInt("auth", 1) == 0) throw new IOException("Login failed: check username and password");
                String status = info.optString("status", "Active");
                if (!status.isEmpty() && !status.equalsIgnoreCase("Active")) {
                    throw new IOException("Account status: " + status);
                }
            }
        } else if (authText.isEmpty() || authText.startsWith("<")) {
            throw new IOException("This doesn't look like an Xtream server");
        }

        Map<String, String> cats = new HashMap<>();
        try {
            JSONArray arr = new JSONArray(Http.getString(ctx, api + "&action=get_live_categories", s.userAgent));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                cats.put(o.optString("category_id"), o.optString("category_name"));
            }
        } catch (Exception ignored) {
            // categories are optional
        }

        JSONArray streams = new JSONArray(Http.getString(ctx, api + "&action=get_live_streams", s.userAgent));
        String ext = "m3u8".equals(s.format) ? "m3u8" : "ts";
        List<Channel> out = new ArrayList<>(streams.length());
        for (int i = 0; i < streams.length(); i++) {
            JSONObject o = streams.getJSONObject(i);
            String id = o.optString("stream_id");
            if (id.isEmpty()) continue;
            String name = o.optString("name", "Channel " + id);
            String cat = cats.get(o.optString("category_id"));
            String group = cat != null && !cat.isEmpty() ? cat : M3uParser.NO_GROUP;
            String logo = o.optString("stream_icon");
            String epg = o.optString("epg_channel_id");
            out.add(new Channel(name, Xtream.liveUrl(base, s.username, s.password, id, ext), group,
                    logo.isEmpty() ? null : logo, epg.isEmpty() || "null".equals(epg) ? null : epg,
                    null, null));
        }
        return out;
    }

    private static String enc(String v) throws Exception {
        return URLEncoder.encode(v, "UTF-8");
    }
}
