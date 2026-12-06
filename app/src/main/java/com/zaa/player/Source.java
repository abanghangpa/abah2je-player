package com.zaa.player;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** A playlist the user added: an M3U link, a local M3U file, or an Xtream login. */
public final class Source {
    public static final String TYPE_URL = "url";
    public static final String TYPE_FILE = "file";
    public static final String TYPE_XTREAM = "xtream";
    public static final String TYPE_REPO = "repo";
    /** Links saved one by one (from search or the player), kept as M3U text in {@link #url}. */
    public static final String TYPE_LINKS = "links";
    /** A JSON channel list ({@link #url}) whose links may be built from {@link #linkTemplate}. */
    public static final String TYPE_JSON = "json";

    public String id = UUID.randomUUID().toString();
    public String name = "";
    public String type = TYPE_URL;
    public String url = "";        // M3U link or content:// file
    public String server = "";     // Xtream
    public String username = "";
    public String password = "";
    public String format = "ts";   // Xtream: ts or m3u8
    public String userAgent = "";
    /** Auto-refresh: -1 off, 0 every time the app opens, otherwise every N hours. */
    public int refreshHours = 6;
    /** GitHub repo playlists: the repo link and the lists picked from it. */
    public String repo = "";
    public List<String[]> parts = new ArrayList<>(); // {label, rawUrl, path}
    /** Every list path the repo had at the last scan, so truly new lists can be spotted. */
    public List<String> knownPaths = new ArrayList<>();
    /** When the repo was last scanned for new/renamed lists (ms), so refreshes don't use up GitHub's limit. */
    public long lastRepoScan = 0;
    /** Lists added to the repo later are picked automatically (you're told which). */
    public boolean autoAddNew = true;
    /** Optional DRM licence server your provider gave you for this playlist (widevine/playready/clearkey). */
    public String drmType = "widevine";
    public String drmLicenseUrl = "";
    /** JSON channel lists: the stream link pattern, e.g. https://host/play/{id}.m3u8 (empty: links in the list). */
    public String linkTemplate = "";
    /**
     * A built-in, locked playlist the app seeds by itself (see {@link Managed}). It can't be edited,
     * renamed, deleted, hidden, exported or shared, and its address is never shown. Default false:
     * every playlist the user adds is an ordinary one.
     */
    public boolean managed = false;

    JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("id", id);
        o.put("name", name);
        o.put("type", type);
        o.put("url", url);
        o.put("server", server);
        o.put("username", username);
        o.put("password", password);
        o.put("format", format);
        o.put("userAgent", userAgent);
        o.put("refreshHours", refreshHours);
        o.put("repo", repo);
        JSONArray arr = new JSONArray();
        for (String[] p : parts) arr.put(new JSONArray().put(p[0]).put(p[1]).put(p.length > 2 ? p[2] : ""));
        o.put("parts", arr);
        JSONArray known = new JSONArray();
        for (String k : knownPaths) known.put(k);
        o.put("knownPaths", known);
        o.put("lastRepoScan", lastRepoScan);
        o.put("autoAddNew", autoAddNew);
        o.put("drmType", drmType);
        o.put("drmLicenseUrl", drmLicenseUrl);
        o.put("linkTemplate", linkTemplate);
        o.put("managed", managed);
        return o;
    }

    static Source fromJson(JSONObject o) {
        Source s = new Source();
        s.id = o.optString("id", s.id);
        s.name = o.optString("name");
        s.type = o.optString("type", TYPE_URL);
        s.url = o.optString("url");
        s.server = o.optString("server");
        s.username = o.optString("username");
        s.password = o.optString("password");
        s.format = o.optString("format", "ts");
        s.userAgent = o.optString("userAgent");
        s.refreshHours = o.optInt("refreshHours", 6);
        s.repo = o.optString("repo");
        JSONArray arr = o.optJSONArray("parts");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONArray p = arr.optJSONArray(i);
                if (p != null && p.length() >= 2) {
                    s.parts.add(new String[]{p.optString(0), p.optString(1), p.optString(2, "")});
                }
            }
        }
        s.drmType = o.optString("drmType", "widevine");
        s.drmLicenseUrl = o.optString("drmLicenseUrl", "");
        s.linkTemplate = o.optString("linkTemplate", "");
        s.managed = o.optBoolean("managed", false);
        JSONArray known = o.optJSONArray("knownPaths");
        if (known != null) for (int i = 0; i < known.length(); i++) s.knownPaths.add(known.optString(i));
        s.lastRepoScan = o.optLong("lastRepoScan", 0);
        s.autoAddNew = o.optBoolean("autoAddNew", true);
        return s;
    }
}
