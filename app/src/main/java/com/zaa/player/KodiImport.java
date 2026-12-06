package com.zaa.player;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Pulls playable sources out of a Kodi add-on (pure Java, no Android deps).
 *
 * <p>Kodi add-ons are Python programs that only run inside Kodi, so abah2jer can't run them. But many
 * "TV" add-ons are just wrappers around an M3U link, an Xtream login or a handful of direct streams.
 * This reads the add-on's files (no code is ever run) and finds those, so they can be added as a
 * normal playlist. It also understands Kodi repositories (repository.*.zip, addons.xml) and
 * "Install from zip" folder pages, so you can go from a repo to the add-on inside it.
 */
public final class KodiImport {

    private KodiImport() {}

    // ---------- what was found ----------

    public static final int PLAYLIST = 0, XTREAM = 1, STREAM = 2, JSON = 3;

    /** One usable thing found in the add-on. */
    public static final class Found {
        public final int kind;
        public final String url;                 // playlist / stream link (Xtream: the original link)
        public final String server, user, pass;  // Xtream only
        public String label;
        /** JSON channel lists: the stream link pattern found next to the list ("" if none). */
        public String pattern = "";

        Found(int kind, String url, String server, String user, String pass, String label) {
            this.kind = kind;
            this.url = url;
            this.server = server;
            this.user = user;
            this.pass = pass;
            this.label = label;
        }
    }

    /** An add-on's addon.xml, or one entry of a repository's addons.xml. */
    public static final class Addon {
        public String id = "", name = "", version = "";
        /** A repository add-on: where its index (addons.xml) and its zips live. */
        public String repoInfo = "", repoDataDir = "";
        public boolean video;

        public boolean isRepo() {
            return !repoInfo.isEmpty();
        }

        /** Name for people: the add-on's name with Kodi's [COLOR]/[B] tags removed, else its id. */
        public String display() {
            String n = stripKodiTags(name);
            return n.isEmpty() ? id : n;
        }
    }

    // ---------- reading files ----------

    private static final Set<String> TEXT_EXT = new LinkedHashSet<>(java.util.Arrays.asList(
            "py", "xml", "json", "txt", "m3u", "m3u8", "strm", "cfg", "ini", "conf", "js", "yaml", "yml", "csv"));
    static final int MAX_FILE = 1024 * 1024;
    static final int MAX_TOTAL = 16 * 1024 * 1024;
    static final int MAX_ENTRIES = 5000;

    /** Is this a zip (starts with "PK")? */
    public static boolean isZip(byte[] b) {
        return b != null && b.length >= 4 && b[0] == 'P' && b[1] == 'K';
    }

    /** gzip'd bytes (addons.xml.gz) unpacked; anything else returned as it is. */
    public static byte[] gunzipIfNeeded(byte[] b) throws IOException {
        if (b == null || b.length < 2 || (b[0] & 0xFF) != 0x1F || (b[1] & 0xFF) != 0x8B) return b;
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(b))) {
            return readCapped(in, MAX_TOTAL);
        }
    }

    /**
     * The text files of a zip (path -> text). Nothing is written to disk and nothing is run; images,
     * binaries and oversized files are skipped, and the totals are capped so a hostile zip can't fill memory.
     */
    public static Map<String, String> readZip(InputStream raw) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        int total = 0, entries = 0;
        try (ZipInputStream zip = new ZipInputStream(raw)) {
            ZipEntry e;
            while ((e = zip.getNextEntry()) != null) {
                if (++entries > MAX_ENTRIES) break;
                if (e.isDirectory()) continue;
                String name = e.getName().replace('\\', '/');
                int dot = name.lastIndexOf('.');
                String ext = dot >= 0 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
                if (!TEXT_EXT.contains(ext)) continue;
                byte[] data;
                try {
                    data = readCapped(zip, MAX_FILE);
                } catch (IOException tooBig) {
                    continue;
                }
                if (total + data.length > MAX_TOTAL) break;
                total += data.length;
                out.put(name, new String(data, StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    private static byte[] readCapped(InputStream in, int max) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = in.read(buf)) != -1) {
            if (b.size() + n > max) throw new IOException("too large");
            b.write(buf, 0, n);
        }
        return b.toByteArray();
    }

    // ---------- addon.xml / addons.xml ----------

    private static final Pattern ADDON_TAG = Pattern.compile("<addon\\b([^>]*)>", Pattern.CASE_INSENSITIVE);
    private static final Pattern INFO = Pattern.compile("<info\\b[^>]*>\\s*([^<]+?)\\s*</info>", Pattern.CASE_INSENSITIVE);
    private static final Pattern DATADIR = Pattern.compile("<datadir\\b[^>]*>\\s*([^<]+?)\\s*</datadir>", Pattern.CASE_INSENSITIVE);

    private static String attr(String attrs, String key) {
        Matcher m = Pattern.compile("\\b" + key + "\\s*=\\s*([\"'])(.*?)\\1", Pattern.DOTALL).matcher(attrs);
        return m.find() ? unescapeXml(m.group(2)).trim() : "";
    }

    private static Addon addonFrom(String attrs, String body) {
        Addon a = new Addon();
        a.id = attr(attrs, "id");
        a.name = attr(attrs, "name");
        a.version = attr(attrs, "version");
        if (body.contains("xbmc.addon.repository")) {
            Matcher i = INFO.matcher(body), d = DATADIR.matcher(body);
            if (i.find()) a.repoInfo = unescapeXml(i.group(1));
            if (d.find()) a.repoDataDir = unescapeXml(d.group(1));
        }
        String lower = body.toLowerCase(Locale.ROOT);
        a.video = a.id.startsWith("plugin.video.") || a.id.startsWith("pvr.")
                || lower.contains("<provides>video") || lower.contains("xbmc.pvrclient");
        return a;
    }

    /** One add-on's addon.xml; null if it isn't one. */
    public static Addon parseAddonXml(String xml) {
        if (xml == null) return null;
        Matcher m = ADDON_TAG.matcher(xml);
        if (!m.find()) return null;
        Addon a = addonFrom(m.group(1), xml.substring(m.end()));
        return a.id.isEmpty() ? null : a;
    }

    /** The add-on a zip is for: the addon.xml nearest the top of the zip. */
    public static Addon mainAddon(Map<String, String> files) {
        String best = null;
        for (String path : files.keySet()) {
            if (!path.toLowerCase(Locale.ROOT).endsWith("addon.xml")) continue;
            if (!path.equalsIgnoreCase("addon.xml") && !path.toLowerCase(Locale.ROOT).endsWith("/addon.xml")) continue;
            if (best == null || depth(path) < depth(best)) best = path;
        }
        return best == null ? null : parseAddonXml(files.get(best));
    }

    private static int depth(String path) {
        int n = 0;
        for (int i = 0; i < path.length(); i++) if (path.charAt(i) == '/') n++;
        return n;
    }

    /** Every add-on in a repository's addons.xml. */
    public static List<Addon> parseAddonsXml(String xml) {
        List<Addon> out = new ArrayList<>();
        if (xml == null) return out;
        Matcher m = ADDON_TAG.matcher(xml);
        List<int[]> spans = new ArrayList<>();
        while (m.find()) spans.add(new int[]{m.start(), m.end()});
        for (int i = 0; i < spans.size(); i++) {
            int end = i + 1 < spans.size() ? spans.get(i + 1)[0] : xml.length();
            String attrs = xml.substring(spans.get(i)[0] + "<addon".length(), spans.get(i)[1] - 1);
            Addon a = addonFrom(attrs, xml.substring(spans.get(i)[1], end));
            if (!a.id.isEmpty()) out.add(a);
        }
        return out;
    }

    /** Is this text a repository index (addons.xml)? */
    public static boolean isAddonsIndex(String text) {
        return text != null && text.contains("<addons") && text.contains("<addon ");
    }

    /**
     * Add-ons worth offering from a repo, video ones first: libraries, skins, artwork packs,
     * scrapers and other repos are left out since they hold no channels.
     */
    public static List<Addon> pickable(List<Addon> all) {
        List<Addon> video = new ArrayList<>(), other = new ArrayList<>();
        for (Addon a : all) {
            String id = a.id.toLowerCase(Locale.ROOT);
            if (id.startsWith("script.module.") || id.startsWith("resource.") || id.startsWith("skin.")
                    || id.startsWith("metadata.") || id.startsWith("repository.") || id.startsWith("weather.")
                    || id.startsWith("script.skinshortcuts") || id.startsWith("context.") || a.isRepo()) continue;
            (a.video ? video : other).add(a);
        }
        java.util.Comparator<Addon> byName = (x, y) -> x.display().compareToIgnoreCase(y.display());
        java.util.Collections.sort(video, byName);
        java.util.Collections.sort(other, byName);
        video.addAll(other);
        return video;
    }

    /** Where Kodi downloads an add-on from: {datadir}/{id}/{id}-{version}.zip. */
    public static String zipUrl(String dataDir, Addon a) {
        String d = dataDir.endsWith("/") ? dataDir : dataDir + "/";
        return d + a.id + "/" + a.id + "-" + a.version + ".zip";
    }

    /** The folder an addons.xml link is in (zips usually sit next to it). */
    public static String folderOf(String url) {
        int q = url.indexOf('?');
        String u = q >= 0 ? url.substring(0, q) : url;
        int slash = u.lastIndexOf('/');
        return slash > u.indexOf("://") + 2 ? u.substring(0, slash + 1) : u + "/";
    }

    private static final Pattern HREF = Pattern.compile("href\\s*=\\s*[\"']([^\"'#?]+\\.zip)[\"']", Pattern.CASE_INSENSITIVE);

    /** .zip links on a web folder page (the kind you'd add in Kodi's "Install from zip"), made absolute. */
    public static List<String> zipLinks(String html, String pageUrl) {
        Set<String> out = new LinkedHashSet<>();
        if (html == null) return new ArrayList<>(out);
        Matcher m = HREF.matcher(html);
        String base = pageUrl.endsWith("/") || pageUrl.substring(pageUrl.lastIndexOf('/') + 1).contains(".")
                ? pageUrl : pageUrl + "/";
        while (m.find()) {
            try {
                // a GitHub file page link ("/blob/") becomes the file itself
                out.add(RepoLists.directFileUrl(URI.create(base).resolve(m.group(1).replace(" ", "%20")).toString()));
            } catch (Exception ignored) {
                // not a usable link
            }
        }
        return new ArrayList<>(out);
    }

    /**
     * From a GitHub repo's files ({path, rawUrl}), what to offer: repository indexes (addons.xml) first,
     * shallowest first, then repository zips, then add-on zips A–Z. Old versions of the same add-on
     * ("zips/plugin.video.x/plugin.video.x-1.0.zip" next to "-1.1.zip") are left out.
     */
    public static List<String[]> githubPicks(List<String[]> files) {
        List<String[]> index = new ArrayList<>(), repos = new ArrayList<>(), addons = new ArrayList<>();
        Map<String, String[]> newest = new LinkedHashMap<>();
        for (String[] f : files) {
            String p = f[0], lower = p.toLowerCase(Locale.ROOT);
            String file = lower.substring(lower.lastIndexOf('/') + 1);
            if (file.equals("addons.xml") || file.equals("addons.xml.gz")) {
                index.add(f);
            } else if (file.endsWith(".zip")) {
                // "plugin.video.x-1.2.3.zip" -> key "dir|plugin.video.x"
                String id = file.substring(0, file.length() - 4).replaceFirst("-\\d[\\w.+~-]*$", "");
                String key = lower.substring(0, lower.lastIndexOf('/') + 1) + id;
                String[] had = newest.get(key);
                if (had == null || compareVersions(versionOf(f[0]), versionOf(had[0])) > 0) newest.put(key, f);
            }
        }
        for (String[] f : newest.values()) {
            String file = f[0].substring(f[0].lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
            (file.startsWith("repository.") ? repos : addons).add(f);
        }
        java.util.Collections.sort(index, (a, b) -> depth(a[0]) != depth(b[0]) ? depth(a[0]) - depth(b[0]) : a[0].compareTo(b[0]));
        java.util.Comparator<String[]> byFile = (a, b) -> fileName(a[0]).compareToIgnoreCase(fileName(b[0]));
        java.util.Collections.sort(repos, byFile);
        java.util.Collections.sort(addons, byFile);
        index.addAll(repos);
        index.addAll(addons);
        return index;
    }

    static String fileName(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    private static String versionOf(String path) {
        String f = fileName(path);
        Matcher m = Pattern.compile("-(\\d[\\w.+~-]*)\\.zip$", Pattern.CASE_INSENSITIVE).matcher(f);
        return m.find() ? m.group(1) : "";
    }

    /** "1.10.0" vs "1.9.2": number by number. */
    static int compareVersions(String a, String b) {
        String[] x = a.split("[^0-9]+"), y = b.split("[^0-9]+");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            long p = i < x.length && !x[i].isEmpty() ? parseLong(x[i]) : 0;
            long q = i < y.length && !y[i].isEmpty() ? parseLong(y[i]) : 0;
            if (p != q) return p < q ? -1 : 1;
        }
        return 0;
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s.length() > 15 ? s.substring(0, 15) : s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // ---------- finding sources in the files ----------

    private static final Pattern URL = Pattern.compile("https?://[^\\s\"'<>\\\\`)\\]}{,|^]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern QUOTED_B64 = Pattern.compile("[\"']([A-Za-z0-9+/_-]{24,}={0,2})[\"']");

    /** Finds M3U playlists, Xtream logins and direct streams anywhere in the add-on's text files. */
    public static List<Found> scan(Map<String, String> files) {
        Set<String> urls = new LinkedHashSet<>();
        Set<String> patterns = new LinkedHashSet<>();
        for (Map.Entry<String, String> f : files.entrySet()) {
            String text = unescapeXml(f.getValue());
            collectUrls(text, urls);
            collectPatterns(text, patterns);
            // links hidden as base64 text, a common way add-ons tuck their sources away
            Matcher b = QUOTED_B64.matcher(text);
            int tries = 0;
            while (b.find() && tries++ < 2000) {
                String decoded = decodeBase64(b.group(1));
                if (decoded != null && decoded.contains("http")) {
                    collectUrls(decoded, urls);
                    collectPatterns(decoded, patterns);
                }
            }
        }
        List<Found> xtream = new ArrayList<>(), lists = new ArrayList<>(), streams = new ArrayList<>(), json = new ArrayList<>();
        String bestPattern = bestPattern(patterns);
        Set<String> logins = new LinkedHashSet<>();
        for (String u : urls) {
            Found f = classify(u);
            if (f == null) continue;
            if (f.kind == XTREAM) {
                if (logins.add(f.server + "\n" + f.user + "\n" + f.pass)) xtream.add(f);
            } else if (f.kind == PLAYLIST) {
                lists.add(f);
            } else if (f.kind == JSON) {
                f.pattern = bestPattern;
                json.add(f);
            } else {
                streams.add(f);
            }
        }
        List<Found> out = new ArrayList<>(xtream);
        out.addAll(lists);
        out.addAll(json);
        out.addAll(streams);
        return out;
    }

    // ---------- JSON channel lists + link patterns ----------

    /** A link with {placeholders} in it, as add-ons write the pattern their stream links are built from. */
    private static final Pattern TEMPLATE = Pattern.compile(
            "https?://[^\\s\"'<>\\\\`)\\]|^,]*\\{[A-Za-z_][A-Za-z0-9_.]*\\}[^\\s\"'<>\\\\`)\\]|^,]*",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PLACE = Pattern.compile("\\{([^}]*)\\}");

    private static void collectPatterns(String text, Set<String> into) {
        Matcher m = TEMPLATE.matcher(text);
        while (m.find()) {
            String u = m.group();
            while (!u.isEmpty() && ".;:!*'".indexOf(u.charAt(u.length() - 1)) >= 0) u = u.substring(0, u.length() - 1);
            if (isStreamPattern(u)) into.add(u);
        }
    }

    /** A pattern for stream links: simple {name} placeholders, not in the host, and not a picture, guide or list. */
    static boolean isStreamPattern(String u) {
        int hostEnd = u.indexOf('/', u.indexOf("://") + 3);
        if (hostEnd < 0 || u.substring(0, hostEnd).contains("{")) return false;
        Matcher p = PLACE.matcher(u);
        int n = 0;
        while (p.find()) {
            if (!p.group(1).matches("[A-Za-z_][A-Za-z0-9_.]*")) return false; // {} or {0} or {x:>2}: Python-only
            n++;
        }
        if (n == 0) return false;
        String lower = u.toLowerCase(Locale.ROOT);
        int q = lower.indexOf('?');
        String path = q >= 0 ? lower.substring(0, q) : lower;
        for (String ext : new String[]{".png", ".jpg", ".jpeg", ".webp", ".gif", ".svg", ".xml", ".xml.gz", ".json", ".json.gz",
                ".js", ".css", ".html", ".php", ".txt", ".md5"}) {
            if (path.endsWith(ext)) return false;
        }
        return !lower.contains("/epg") && !lower.contains("epg.") && !lower.contains("/image") && !lower.contains("/logo");
    }

    /** The pattern most likely to give stream links: .m3u8/.mpd first, then no file type, then the fewest placeholders. */
    static String bestPattern(Set<String> patterns) {
        String best = "";
        int bestScore = Integer.MIN_VALUE;
        for (String p : patterns) {
            String lower = p.toLowerCase(Locale.ROOT);
            int q = lower.indexOf('?');
            String path = q >= 0 ? lower.substring(0, q) : lower;
            int score = path.endsWith(".m3u8") || path.endsWith(".mpd") ? 20 : path.substring(path.lastIndexOf('/') + 1).contains(".") ? 0 : 10;
            Matcher m = PLACE.matcher(p);
            while (m.find()) score -= 3;
            if (score > bestScore) {
                bestScore = score;
                best = p;
            }
        }
        return best;
    }

    private static final Set<String> NOT_CHANNEL_JSON = new LinkedHashSet<>(java.util.Arrays.asList(
            "manifest", "package", "settings", "config", "version", "versions", "addons", "addon", "strings",
            "update", "updates", "changelog", "news", "metadata", "info"));

    /** A link to a JSON file that may be a channel list (not a config, manifest or API call with a body). */
    static boolean isJsonList(String url) {
        String lower = url.toLowerCase(Locale.ROOT);
        int q = lower.indexOf('?');
        String path = q >= 0 ? lower.substring(0, q) : lower;
        if (!path.endsWith(".json") && !path.endsWith(".json.gz")) return false;
        if (lower.contains("api.github.com")) return false;
        String file = path.substring(path.lastIndexOf('/') + 1).replaceFirst("\\.json(\\.gz)?$", "").replaceFirst("^\\.", "");
        return !NOT_CHANNEL_JSON.contains(file);
    }

    private static void collectUrls(String text, Set<String> into) {
        Matcher m = URL.matcher(text);
        while (m.find()) {
            String u = m.group();
            while (!u.isEmpty() && ".;:!*'".indexOf(u.charAt(u.length() - 1)) >= 0) u = u.substring(0, u.length() - 1);
            if (u.length() > 12 && !u.contains("%s") && !u.contains("{") && !u.contains("+str(")) into.add(u);
        }
    }

    /** What a link is: an Xtream login, a playlist, a direct stream, or nothing useful (null). */
    public static Found classify(String url) {
        String[] xt = Xtream.fromGetPhpLink(url);
        if (xt == null) xt = fromPlayerApiLink(url);
        if (xt != null) return new Found(XTREAM, url, xt[0], xt[1], xt[2], xt[1] + " @ " + hostOf(xt[0]));
        String lower = url.toLowerCase(Locale.ROOT);
        int q = lower.indexOf('?');
        String path = q >= 0 ? lower.substring(0, q) : lower;
        if (RepoLists.isPlaylistLink(url) || lower.contains("type=m3u") || lower.contains("output=m3u")) {
            return new Found(PLAYLIST, RepoLists.directFileUrl(url), "", "", "", nameFor(url, "Playlist"));
        }
        if (isJsonList(url)) {
            return new Found(JSON, url, "", "", "", hostOf(url) + " · " + fileName(url.split("\\?")[0]));
        }
        // .ts only for Xtream-style "/live/user/pass/1.ts" links: elsewhere it's usually a TypeScript file
        boolean ts = path.endsWith(".ts") && path.contains("/live/");
        if (path.endsWith(".m3u8") || path.endsWith(".mpd") || ts) {
            return new Found(STREAM, url, "", "", "", nameFor(url, "Stream"));
        }
        return null;
    }

    /** "http://s:80/player_api.php?username=u&password=p" -> {server, user, pass}; null otherwise. */
    public static String[] fromPlayerApiLink(String link) {
        if (link == null) return null;
        int q = link.indexOf('?');
        if (q < 0 || !link.substring(0, q).toLowerCase(Locale.ROOT).endsWith("/player_api.php")) return null;
        String fake = link.substring(0, q - "player_api.php".length()) + "get.php" + link.substring(q);
        return Xtream.fromGetPhpLink(fake);
    }

    private static final Set<String> GENERIC_STEMS = new LinkedHashSet<>(java.util.Arrays.asList(
            "index", "playlist", "master", "chunklist", "manifest", "live", "stream", "mono", "tracks-v1a1",
            "get", "list", "tv", "channels", "iptv", "main", "default"));

    /** A readable name: the file's name, or the site's name when the file name says nothing. */
    static String nameFor(String url, String fallback) {
        try {
            URI u = URI.create(url.replace(" ", "%20").split("\\|")[0]);
            String path = u.getPath() == null ? "" : u.getPath();
            String[] parts = path.split("/");
            for (int i = parts.length - 1; i >= 0; i--) {
                String seg = parts[i];
                int dot = seg.lastIndexOf('.');
                String stem = dot > 0 ? seg.substring(0, dot) : seg;
                if (stem.isEmpty() || GENERIC_STEMS.contains(stem.toLowerCase(Locale.ROOT))
                        || stem.matches("[0-9a-fA-F_-]{12,}|\\d+")) continue;
                return RepoLists.tidyName(java.net.URLDecoder.decode(stem.replace("+", "%2B"), "UTF-8"));
            }
            String host = hostOf(url);
            return host.isEmpty() ? fallback : host;
        } catch (Exception e) {
            return fallback;
        }
    }

    static String hostOf(String url) {
        try {
            String h = URI.create(url.split("\\|")[0].replace(" ", "%20")).getHost();
            if (h == null) return "";
            return h.startsWith("www.") ? h.substring(4) : h;
        } catch (Exception e) {
            return "";
        }
    }

    /** Direct streams as an M3U playlist, so they load like any other list. */
    public static String toM3u(List<Found> streams, String group) {
        StringBuilder b = new StringBuilder("#EXTM3U\n");
        Map<String, Integer> seen = new LinkedHashMap<>();
        for (Found f : streams) {
            if (f.kind != STREAM) continue;
            String name = f.label.replace(",", " ").replace("\n", " ").trim();
            Integer n = seen.get(name);
            seen.put(name, n == null ? 1 : n + 1);
            if (n != null) name = name + " " + (n + 1);
            b.append("#EXTINF:-1 group-title=\"").append(group.replace("\"", "'")).append("\",").append(name).append('\n');
            b.append(f.url).append('\n');
        }
        return b.toString();
    }

    // ---------- small text helpers ----------

    /** Kodi label tags ("[COLOR red][B]My TV[/B][/COLOR]") removed. */
    public static String stripKodiTags(String s) {
        if (s == null) return "";
        return s.replaceAll("(?i)\\[/?(?:COLOR|B|I|UPPERCASE|LOWERCASE|CAPITALIZE|LIGHT|CR)[^\\]]*\\]", "").trim();
    }

    static String unescapeXml(String s) {
        if (s == null || s.indexOf('&') < 0) return s;
        return s.replace("&amp;", "&").replace("&quot;", "\"").replace("&apos;", "'")
                .replace("&#38;", "&").replace("&lt;", "<").replace("&gt;", ">");
    }

    private static final String B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

    /** Base64 (standard or URL-safe) to text; null if it isn't base64 of readable text. */
    static String decodeBase64(String s) {
        String t = s.replace('-', '+').replace('_', '/');
        int pad = t.indexOf('=');
        if (pad >= 0) t = t.substring(0, pad);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int buffer = 0, bits = 0;
        for (int i = 0; i < t.length(); i++) {
            int v = B64.indexOf(t.charAt(i));
            if (v < 0) return null;
            buffer = (buffer << 6) | v;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out.write((buffer >> bits) & 0xFF);
            }
        }
        byte[] bytes = out.toByteArray();
        int bad = 0;
        for (byte b : bytes) {
            int c = b & 0xFF;
            if (c < 9 || (c > 13 && c < 32)) bad++;
        }
        if (bytes.length == 0 || bad * 20 > bytes.length) return null;
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
