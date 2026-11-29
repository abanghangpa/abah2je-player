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
        } else if (Source.TYPE_REPO.equals(s.type)) {
            list = loadRepoParts(ctx, s);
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

    /** Downloads each picked list and merges them; each list's channels are grouped under its name. */
    private static List<Channel> loadRepoParts(Context ctx, Source s) throws Exception {
        if (s.parts.isEmpty()) throw new IOException("No lists picked. Edit the playlist and choose some.");
        List<Channel> out = new ArrayList<>();
        int failed = 0;
        for (String[] part : s.parts) {
            String label = part[0];
            try (InputStream in = Http.open(ctx, part[1], s.userAgent)) {
                for (Channel c : M3uParser.parse(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    String g = M3uParser.NO_GROUP.equals(c.group) ? label : label + " · " + c.group;
                    out.add(new Channel(c.name, c.url, g, c.logo, c.tvgId, c.headers));
                }
            } catch (Exception e) {
                failed++; // one broken list shouldn't stop the others
            }
        }
        if (out.isEmpty() && failed > 0) throw new IOException("Couldn't download the picked lists");
        return out;
    }

    /** Lists every .m3u/.m3u8 in a GitHub repo (or one folder of it): {label, rawUrl}, sorted by label. */
    public static List<String[]> findRepoLists(Context ctx, RepoLists.Ref ref) throws Exception {
        String api = "https://api.github.com/repos/" + ref.owner + "/" + ref.repo;
        String branch = ref.branch;
        if (branch.isEmpty()) {
            branch = new JSONObject(Http.getString(ctx, api, null)).optString("default_branch", "main");
        }
        JSONObject tree = new JSONObject(Http.getString(ctx, api + "/git/trees/" + branch + "?recursive=1", null));
        JSONArray items = tree.optJSONArray("tree");
        List<String[]> out = new ArrayList<>();
        if (items == null) return out;
        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.getJSONObject(i);
            String path = it.optString("path");
            if (!"blob".equals(it.optString("type")) || !RepoLists.isPlaylist(path)) continue;
            if (!RepoLists.inFolder(path, ref.path)) continue;
            out.add(new String[]{RepoLists.label(path), RepoLists.rawUrl(ref, branch, path), path});
        }
        // same label twice (e.g. two files in one folder): fall back to the file path
        Map<String, Integer> counts = new HashMap<>();
        for (String[] r : out) counts.put(r[0], counts.containsKey(r[0]) ? counts.get(r[0]) + 1 : 1);
        for (String[] r : out) if (counts.get(r[0]) > 1) r[0] = r[2];
        java.util.Collections.sort(out, (a, b) -> a[0].compareToIgnoreCase(b[0]));
        return out;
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
                    null));
        }
        return out;
    }

    private static String enc(String v) throws Exception {
        return URLEncoder.encode(v, "UTF-8");
    }
}
