package com.zaa.player;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Client for Stremio add-ons (AIOStreams and others), used by Home Theatre. An add-on is a set of JSON
 * pages next to its manifest.json: catalogs of films and shows, a show's episodes, and the links for a
 * film or an episode. Torrents are left out unless the viewer has turned them on ({@link Torrents}).
 *
 * <p>A film or episode in the player's list is a "stremio+https://…/stream/…" address (see
 * {@link #streamRef}): the add-on is asked for its links when it's about to play, as they expire.
 */
final class Stremio {

    /** Stremio's own public catalog, for add-ons (such as a plain AIOStreams) that only give links. */
    static final String CINEMETA = "https://v3-cinemeta.strem.io";
    static final String AIOSTREAMS_SETUP = "https://aiostreams.elfhosted.com/stremio/configure";

    private static final String REF = "stremio+";
    private static final int MAX_BYTES = 16 * 1024 * 1024;

    private Stremio() {}

    static final class Catalog {
        String base, type, id, name;
        /** Can be opened without typing a search. */
        boolean browse;
        boolean search, skip, genreRequired;
        List<String> genres = new ArrayList<>();
    }

    static final class Addon {
        /** The manifest link without "/manifest.json". */
        String base;
        String name;
        boolean needsSetup, streams, meta;
        List<Catalog> catalogs = new ArrayList<>();
    }

    /** A film, show or TV channel in a catalog. */
    static final class Item {
        String type, id, name, year = "", poster;
        /** What to ask links for when it isn't a show with episodes. */
        String videoId;
        /** The synopsis, or "". */
        String about = "";
        /** "★ 7.7 · 143 min · Action, Comedy", or "". */
        String facts = "";

        String title() {
            return year.isEmpty() ? name : name + " (" + year + ")";
        }

        boolean mayHaveEpisodes() {
            return !"movie".equals(type) && !"tv".equals(type);
        }
    }

    static final class Video {
        String id, title;
        int season, episode;
        /** Release time as "2008-01-21T05:00:00.000Z", or "". */
        String released = "";
    }

    /** What the add-on answered for one film or episode. */
    static final class Links {
        final List<Channel> playable = new ArrayList<>();
        /** Torrents left out because they're off. */
        int torrents;
        /** The add-on's own explanation when it has nothing to play (AIOStreams sends errors as rows). */
        String message = "";
    }

    // ---------------------------------------------------------------- links

    /**
     * The manifest link for whatever was pasted (stremio://…, …/manifest.json, a …/configure page, or a
     * bare AIOStreams address), or null when it isn't an add-on link.
     */
    static String manifestLink(String text) {
        if (text == null) return null;
        String t = text.trim();
        if (t.isEmpty() || t.contains(" ") || t.contains("\n")) return null;
        boolean known = false;
        if (t.toLowerCase(Locale.ROOT).startsWith("stremio://")) {
            t = "https://" + t.substring("stremio://".length());
            known = true;
        } else if (!t.contains("://")) {
            t = "https://" + t;
        }
        String l = t.toLowerCase(Locale.ROOT);
        if (!l.startsWith("https://") && !l.startsWith("http://")) return null;
        for (char cut : new char[]{'#', '?'}) {
            int i = t.indexOf(cut);
            if (i >= 0) t = t.substring(0, i);
        }
        while (t.endsWith("/")) t = t.substring(0, t.length() - 1);
        l = t.toLowerCase(Locale.ROOT);
        if (l.endsWith("/manifest.json")) return t;
        if (l.endsWith("/configure")) return t.substring(0, t.length() - "/configure".length()) + "/manifest.json";
        int slash = t.indexOf('/', t.indexOf("://") + 3);
        String host = (slash < 0 ? t : t.substring(0, slash)).toLowerCase(Locale.ROOT);
        if (host.contains("aiostreams")) {
            if (slash < 0) return t + "/stremio/manifest.json";
            if (l.substring(slash).equals("/stremio")) return t + "/manifest.json";
        }
        return known ? t + "/manifest.json" : null;
    }

    static String baseOf(String manifestLink) {
        return manifestLink.substring(0, manifestLink.length() - "/manifest.json".length());
    }

    /** The player's address for a film or episode. */
    static String streamRef(String base, String type, String videoId) {
        return REF + base + "/stream/" + enc(type) + "/" + enc(videoId) + ".json";
    }

    static boolean isRef(String url) {
        return url != null && url.startsWith(REF);
    }

    static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---------------------------------------------------------------- requests

    private static JSONObject get(String url) throws IOException {
        String text;
        try (java.io.InputStream in = Http.open(null, url, null)) {
            text = new String(Http.readAll(in, MAX_BYTES), java.nio.charset.StandardCharsets.UTF_8);
        }
        try {
            return new JSONObject(text);
        } catch (JSONException e) {
            throw new IOException("The add-on didn't send a proper answer");
        }
    }

    /** Reads an add-on, with Stremio's public catalog filled in for what it can't list or search itself. */
    static Addon load(String manifestLink) throws IOException {
        Addon a = parseManifest(get(manifestLink), baseOf(manifestLink));
        if (a.needsSetup || !a.streams) return a;
        boolean browse = false, search = false;
        for (Catalog c : a.catalogs) {
            browse |= c.browse;
            search |= c.search;
        }
        if (browse && search) return a;
        try {
            for (Catalog c : featuredFirst(parseManifest(get(CINEMETA + "/manifest.json"), CINEMETA).catalogs)) {
                if (browse) c.browse = false; // only borrowed for searching
                if (search) c.search = false;
                if (c.browse || c.search) a.catalogs.add(c);
            }
        } catch (IOException e) {
            if (a.catalogs.isEmpty()) throw e;
        }
        return a;
    }

    /** The two of Cinemeta's catalogs that are shown: Featured (movies, shows), then Popular. */
    static List<Catalog> featuredFirst(List<Catalog> cinemeta) {
        List<Catalog> out = new ArrayList<>();
        for (Catalog c : cinemeta) if ("imdbRating".equals(c.id)) out.add(c);
        for (Catalog c : cinemeta) if ("top".equals(c.id)) out.add(c);
        return out;
    }

    /** One page of a catalog. {@code genre} and {@code search} may be null. */
    static List<Item> catalog(Catalog c, String genre, String search, int skip) throws IOException {
        return parseItems(get(catalogUrl(c, genre, search, skip)));
    }

    static String catalogUrl(Catalog c, String genre, String search, int skip) {
        if (search == null && genre == null && c.genreRequired && !c.genres.isEmpty()) genre = c.genres.get(0);
        StringBuilder extra = new StringBuilder();
        if (search != null) extra.append("search=").append(enc(search));
        else if (genre != null) extra.append("genre=").append(enc(genre));
        if (skip > 0) extra.append(extra.length() > 0 ? "&" : "").append("skip=").append(skip);
        return c.base + "/catalog/" + enc(c.type) + "/" + enc(c.id)
                + (extra.length() > 0 ? "/" + extra : "") + ".json";
    }

    /** A title's synopsis and facts, for one whose catalog didn't send them; null when nobody knows it. */
    static Item details(Addon a, String type, String id) throws IOException {
        IOException failed = null;
        for (String base : metaBases(a, id)) {
            try {
                JSONObject m = get(base + "/meta/" + enc(type) + "/" + enc(id) + ".json").optJSONObject("meta");
                Item it = m == null ? null : parseItem(m);
                if (it != null && !it.about.isEmpty()) return it;
            } catch (IOException e) {
                failed = e;
            }
        }
        if (failed != null) throw failed;
        return null;
    }

    /** Who to ask about a title: the add-on itself when it can tell, then Cinemeta for IMDb numbers. */
    private static List<String> metaBases(Addon a, String id) {
        List<String> bases = new ArrayList<>();
        if (a.meta) bases.add(a.base);
        if (id.startsWith("tt")) bases.add(CINEMETA);
        return bases;
    }

    /** A show's episodes in order; empty when it has none (it's then played as a single film). */
    static List<Video> episodes(Addon a, Item item) throws IOException {
        IOException failed = null;
        for (String base : metaBases(a, item.id)) {
            try {
                List<Video> v = parseVideos(get(base + "/meta/" + enc(item.type) + "/" + enc(item.id) + ".json"));
                if (!v.isEmpty()) return v;
            } catch (IOException e) {
                failed = e;
            }
        }
        if (failed != null) throw failed;
        return new ArrayList<>();
    }

    /** Asks the add-on for the links of a {@link #streamRef}, best first (the add-on's own order). */
    static Links links(Channel item, boolean torrents, TorrentPick.Fit fit) throws IOException {
        return parseLinks(get(item.url.substring(REF.length())), item, torrents, fit);
    }

    // ---------------------------------------------------------------- parsing

    static Addon parseManifest(JSONObject m, String base) throws IOException {
        if (!m.has("id") || !m.has("name")) throw new IOException("That isn't a Stremio add-on");
        Addon a = new Addon();
        a.base = base;
        a.name = str(m, "name");
        JSONObject hints = m.optJSONObject("behaviorHints");
        a.needsSetup = hints != null && hints.optBoolean("configurationRequired");
        JSONArray res = m.optJSONArray("resources");
        for (int i = 0; res != null && i < res.length(); i++) {
            JSONObject o = res.optJSONObject(i);
            String r = o != null ? str(o, "name") : res.optString(i);
            if ("stream".equals(r)) a.streams = true;
            if ("meta".equals(r)) a.meta = true;
        }
        JSONArray cats = m.optJSONArray("catalogs");
        for (int i = 0; cats != null && i < cats.length(); i++) {
            JSONObject o = cats.optJSONObject(i);
            if (o == null) continue;
            Catalog c = new Catalog();
            c.base = base;
            c.type = str(o, "type");
            c.id = str(o, "id");
            c.name = str(o, "name");
            if (c.type.isEmpty() || c.id.isEmpty()) continue;
            if (c.name.isEmpty()) c.name = c.id;
            Set<String> supported = new LinkedHashSet<>(strings(o.optJSONArray("extraSupported")));
            Set<String> required = new LinkedHashSet<>(strings(o.optJSONArray("extraRequired")));
            c.genres.addAll(strings(o.optJSONArray("genres")));
            JSONArray extra = o.optJSONArray("extra");
            for (int j = 0; extra != null && j < extra.length(); j++) {
                JSONObject e = extra.optJSONObject(j);
                if (e == null) continue;
                String n = str(e, "name");
                supported.add(n);
                if (e.optBoolean("isRequired")) required.add(n);
                if ("genre".equals(n) && c.genres.isEmpty()) c.genres.addAll(strings(e.optJSONArray("options")));
            }
            supported.addAll(required);
            c.search = supported.contains("search");
            c.skip = supported.contains("skip");
            c.genreRequired = required.remove("genre");
            c.browse = required.isEmpty() && (!c.genreRequired || !c.genres.isEmpty());
            required.remove("search");
            if (!required.isEmpty()) c.search = false; // needs something we can't give it
            if (c.browse || c.search) a.catalogs.add(c);
        }
        return a;
    }

    static List<Item> parseItems(JSONObject o) {
        List<Item> out = new ArrayList<>();
        JSONArray metas = o.optJSONArray("metas");
        for (int i = 0; metas != null && i < metas.length(); i++) {
            JSONObject m = metas.optJSONObject(i);
            Item it = m == null ? null : parseItem(m);
            if (it != null) out.add(it);
        }
        return out;
    }

    private static Item parseItem(JSONObject m) {
        Item it = new Item();
        it.id = str(m, "id");
        it.type = str(m, "type");
        it.name = str(m, "name");
        if (it.id.isEmpty() || it.type.isEmpty() || it.name.isEmpty()) return null;
        it.year = str(m, "releaseInfo");
        if (it.year.isEmpty()) it.year = str(m, "year");
        it.poster = str(m, "poster");
        JSONObject hints = m.optJSONObject("behaviorHints");
        it.videoId = hints != null ? str(hints, "defaultVideoId") : "";
        if (it.videoId.isEmpty()) it.videoId = it.id;
        it.about = str(m, "description").trim();
        List<String> facts = new ArrayList<>();
        String rating = str(m, "imdbRating");
        if (!rating.isEmpty() && !rating.equals("0")) facts.add("★ " + rating);
        String runtime = str(m, "runtime");
        if (!runtime.isEmpty()) facts.add(runtime);
        List<String> genres = strings(m.optJSONArray(m.optJSONArray("genres") != null ? "genres" : "genre"));
        if (!genres.isEmpty()) facts.add(String.join(", ", genres.subList(0, Math.min(3, genres.size()))));
        it.facts = String.join(" · ", facts);
        return it;
    }

    static List<Video> parseVideos(JSONObject o) {
        List<Video> out = new ArrayList<>();
        JSONObject meta = o.optJSONObject("meta");
        JSONArray videos = meta != null ? meta.optJSONArray("videos") : null;
        for (int i = 0; videos != null && i < videos.length(); i++) {
            JSONObject v = videos.optJSONObject(i);
            if (v == null) continue;
            Video x = new Video();
            x.id = str(v, "id");
            if (x.id.isEmpty()) continue;
            x.title = str(v, "title");
            if (x.title.isEmpty()) x.title = str(v, "name");
            x.season = v.optInt("season", 1);
            x.episode = v.optInt("episode", v.optInt("number", i + 1));
            x.released = str(v, "released");
            out.add(x);
        }
        // seasons in order, with specials (season 0) last
        Collections.sort(out, (a, b) -> {
            int sa = a.season == 0 ? Integer.MAX_VALUE : a.season, sb = b.season == 0 ? Integer.MAX_VALUE : b.season;
            return sa != sb ? Integer.compare(sa, sb) : Integer.compare(a.episode, b.episode);
        });
        return out;
    }

    /** Direct links first, as they start faster and share nothing; then torrents, when they're wanted. */
    static Links parseLinks(JSONObject o, Channel item, boolean torrents) {
        return parseLinks(o, item, torrents, new TorrentPick.Fit());
    }

    static Links parseLinks(JSONObject o, Channel item, boolean torrents, TorrentPick.Fit fit) {
        Links out = new Links();
        List<TorrentPick> after = new ArrayList<>();
        JSONArray streams = o.optJSONArray("streams");
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; streams != null && i < streams.length(); i++) {
            JSONObject s = streams.optJSONObject(i);
            if (s == null) continue;
            String label = label(s);
            String url = str(s, "url");
            String l = url.toLowerCase(Locale.ROOT);
            if (!l.startsWith("http://") && !l.startsWith("https://")) {
                url = str(s, "ytId").isEmpty() ? "" : "https://www.youtube.com/watch?v=" + str(s, "ytId");
            }
            if (url.isEmpty()) {
                TorrentLink t = torrent(s, item.name);
                if (t == null) {
                    if (out.message.isEmpty()) out.message = label;
                } else if (!torrents) {
                    out.torrents++;
                } else if (seen.add(t.hash.toLowerCase(Locale.ROOT) + "/" + t.file)) {
                    after.add(new TorrentPick(new Channel(item.name, t.url(), "Torrent · " + label, item.logo, null,
                            Collections.<String, String>emptyMap()), str(s, "name") + "\n" + str(s, "title") + "\n"
                            + str(s, "description") + "\n" + t.fileName, t.size));
                }
                continue;
            }
            if (!seen.add(url)) continue;
            // the film keeps its title; what this link is (quality, size…) goes in the group line
            out.playable.add(new Channel(item.name, url, label.isEmpty() ? "Link " + (out.playable.size() + 1) : label,
                    item.logo, null, headers(s)));
        }
        out.playable.addAll(TorrentPick.order(after, fit));
        return out;
    }

    /** The torrent a stream stands for, or null when it isn't one. */
    private static TorrentLink torrent(JSONObject s, String title) {
        TorrentLink t = TorrentLink.parse(str(s, "url"));
        if (t == null) {
            if (!TorrentLink.isHash(str(s, "infoHash"))) return null;
            t = new TorrentLink();
            t.hash = str(s, "infoHash");
        }
        if (!s.isNull("fileIdx")) t.file = s.optInt("fileIdx", -1);
        t.title = title;
        JSONObject hints = s.optJSONObject("behaviorHints");
        if (hints != null) {
            t.fileName = str(hints, "filename");
            t.size = Math.max(0, hints.optLong("videoSize"));
        }
        for (String source : strings(s.optJSONArray("sources"))) t.addTracker(source);
        if (t.trackers.isEmpty()) for (String common : TorrentLink.COMMON_TRACKERS) t.addTracker(common);
        return t;
    }

    /** Request headers the link needs ("behaviorHints.proxyHeaders.request"). */
    private static Map<String, String> headers(JSONObject stream) {
        Map<String, String> h = new LinkedHashMap<>();
        JSONObject hints = stream.optJSONObject("behaviorHints");
        JSONObject proxy = hints != null ? hints.optJSONObject("proxyHeaders") : null;
        JSONObject req = proxy != null ? proxy.optJSONObject("request") : null;
        if (req == null) return h;
        java.util.Iterator<String> keys = req.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            String v = str(req, k);
            if (!v.isEmpty()) h.put(Channel.canonicalHeader(k), v);
        }
        return h;
    }

    /** "TB 4K · Dune.2021.2160p… · 24 GB": the add-on's several lines as one. */
    private static String label(JSONObject s) {
        String d = str(s, "description");
        if (d.isEmpty()) d = str(s, "title");
        String all = (str(s, "name") + "\n" + d).trim().replaceAll("\\s*\\n\\s*", " · ").replaceAll("\\s+", " ");
        return all.length() > 180 ? all.substring(0, 179) + "…" : all;
    }

    /** A text field; "" when missing or JSON null (optString would say "null"). */
    private static String str(JSONObject o, String key) {
        return o.isNull(key) ? "" : o.optString(key, "").trim();
    }

    private static List<String> strings(JSONArray a) {
        List<String> out = new ArrayList<>();
        for (int i = 0; a != null && i < a.length(); i++) if (!a.isNull(i)) out.add(a.optString(i));
        return out;
    }

    /** "S01E05", understood by the skip-intro marks and "next episode". */
    static String episodeName(String show, Video v) {
        return String.format(Locale.US, "%s S%02dE%02d", show, v.season, v.episode)
                + (v.title.isEmpty() ? "" : " · " + v.title);
    }
}
