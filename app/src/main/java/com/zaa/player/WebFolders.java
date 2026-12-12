package com.zaa.player;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Playlists on a plain web server's folders (pure Java, unit-tested).
 *
 * <p>Many sites publish lists as browsable folders ("Index of /" pages from nginx or Apache), e.g.
 * {@code i.mjh.nz}. Starting from the pasted link this walks every sub-folder under it and collects:
 * <ul>
 *   <li>.m3u / .m3u8 files,</li>
 *   <li>.txt files that hold channels (links, or "Name,link" lines), looked inside first,</li>
 *   <li>.json / .json.gz channel lists, kept only when they hold channels with their own links,</li>
 *   <li>an .m3u8 sitting next to a TV guide ({@code us.xml} → {@code us.m3u8}) that the folder page
 *       doesn't show, which is how some sites make their playlists on the fly.</li>
 * </ul>
 * Rows come back as {label, url, path} like GitHub lists, so the same picker and loader handle them.
 */
public final class WebFolders {

    private WebFolders() {}

    /** The network side, kept out so the walk can be tested without a server. */
    public interface Fetcher {
        /** The page's HTML, or null when the link isn't a web page. */
        String page(String url) throws IOException;

        /** Does this link return a playlist (starts with #EXTM3U)? */
        boolean isPlaylist(String url);

        /** Does this .txt file hold a channel list (M3U, links, or "Name,link" lines)? */
        boolean isTextList(String url);

        /** How many channels with links this JSON file holds (0 if none or unreadable). */
        int jsonChannels(String url);
    }

    static final int MAX_PAGES = 200, MAX_DEPTH = 6, MAX_PROBES = 120, MAX_JSON = 80, MAX_TEXT = 80, THREADS = 6;

    public static boolean isWebLink(String link) {
        String l = link == null ? "" : link.trim().toLowerCase(Locale.ROOT);
        return l.startsWith("http://") || l.startsWith("https://");
    }

    /** A link that may be a folder rather than a file: no path, a trailing "/", or a last part with no extension. */
    public static boolean mightBeFolder(String link) {
        if (!isWebLink(link) || RepoLists.isRepoPage(link) || RepoLists.accountOf(link) != null) return false;
        String path = pathOf(link);
        if (path.isEmpty() || path.endsWith("/")) return true;
        String last = path.substring(path.lastIndexOf('/') + 1);
        return !last.contains(".") || last.matches("(?i).+\\.(html?|php|aspx?)$");
    }

    /** Only a site's top or a link ending in "/": clearly a folder, never one stream. */
    public static boolean isFolderLink(String link) {
        if (!isWebLink(link) || RepoLists.isRepoPage(link) || RepoLists.accountOf(link) != null) return false;
        String path = pathOf(link);
        return path.isEmpty() || path.endsWith("/");
    }

    private static String pathOf(String link) {
        String t = link.trim();
        int q = t.length();
        for (char c : new char[]{'?', '#'}) {
            int i = t.indexOf(c);
            if (i >= 0 && i < q) q = i;
        }
        t = t.substring(0, q);
        int scheme = t.indexOf("://");
        int slash = t.indexOf('/', scheme + 3);
        return slash < 0 ? "" : t.substring(slash);
    }

    /** The folder link with "https://" added and a "/" at the end, so links under it can be told apart. */
    public static String folderRoot(String link) {
        String t = link.trim();
        if (!t.contains("://")) t = "https://" + t;
        int cut = t.length();
        for (char c : new char[]{'?', '#'}) {
            int i = t.indexOf(c);
            if (i >= 0 && i < cut) cut = i;
        }
        t = t.substring(0, cut);
        String path = pathOf(t);
        if (path.endsWith("/")) return t;
        if (path.isEmpty()) return t + "/";
        String last = path.substring(path.lastIndexOf('/') + 1);
        // "…/index.html" is the folder it sits in; "…/SamsungTVPlus" is a folder missing its "/"
        return last.contains(".") ? t.substring(0, t.length() - last.length()) : t + "/";
    }

    /** A readable name for the site or folder ("i.mjh.nz", "i.mjh.nz/au"). */
    public static String display(String link) {
        String root = folderRoot(link);
        String noScheme = root.substring(root.indexOf("://") + 3);
        if (noScheme.startsWith("www.")) noScheme = noScheme.substring(4);
        return noScheme.endsWith("/") ? noScheme.substring(0, noScheme.length() - 1) : noScheme;
    }

    private static final Pattern HREF = Pattern.compile("(?i)href\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))");

    static List<String> hrefs(String html) {
        List<String> out = new ArrayList<>();
        Matcher m = HREF.matcher(html);
        while (m.find()) {
            String h = m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3);
            out.add(h.replace("&amp;", "&").trim());
        }
        return out;
    }

    /** {@code href} made absolute against the page, fragment dropped; null if it can't be. */
    static String resolve(String base, String href) {
        if (href.isEmpty() || href.startsWith("#") || href.toLowerCase(Locale.ROOT).startsWith("javascript:")
                || href.toLowerCase(Locale.ROOT).startsWith("mailto:")) return null;
        try {
            URI u = new URI(base).resolve(new URI(href.replace(" ", "%20")));
            String s = u.toString();
            int hash = s.indexOf('#');
            if (hash >= 0) s = s.substring(0, hash);
            return isWebLink(s) ? s : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** Same place, ignoring http/https (sites like i.mjh.nz send their folders to http://). */
    private static String key(String url) {
        String t = url.substring(url.indexOf("://") + 3);
        return t.startsWith("www.") ? t.substring(4) : t;
    }

    static boolean under(String url, String root) {
        return key(url).startsWith(key(root));
    }

    /** Where a link sits under the root ("au/Sydney/tv.json.gz"); a link elsewhere keeps its host. */
    static String relPath(String url, String root) {
        String k = key(url);
        String rk = key(root);
        String p = k.startsWith(rk) ? k.substring(rk.length()) : k;
        int q = p.indexOf('?');
        if (q >= 0) p = p.substring(0, q);
        try {
            p = java.net.URLDecoder.decode(p.replace("+", "%2B"), "UTF-8");
        } catch (Exception ignored) {
        }
        return p;
    }

    private static String lowerPath(String url) {
        String l = url.toLowerCase(Locale.ROOT);
        int q = l.indexOf('?');
        return q >= 0 ? l.substring(0, q) : l;
    }

    static boolean isJson(String url) {
        String p = lowerPath(url);
        return p.endsWith(".json") || p.endsWith(".json.gz");
    }

    static boolean isGuide(String url) {
        String p = lowerPath(url);
        return p.endsWith(".xml") || p.endsWith(".xml.gz");
    }

    private static String nameOf(String path) {
        String p = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        return p.substring(p.lastIndexOf('/') + 1);
    }

    /** "SamsungTVPlus/us.xml.gz" → "SamsungTVPlus/us". */
    private static String stem(String path) {
        String p = path.replaceFirst("(?i)\\.gz$", "");
        int dot = p.lastIndexOf('.');
        int slash = p.lastIndexOf('/');
        return dot > slash ? p.substring(0, dot) : p;
    }

    /**
     * Walks the folders under {@code link}. Throws when the link itself isn't a web page; returns an empty
     * list when it is one but nothing usable was found.
     */
    public static List<String[]> crawl(String link, final Fetcher f) throws IOException {
        final String root = folderRoot(link);
        String first = f.page(root);
        if (first == null) throw new IOException("That link isn't a web page or folder");

        Map<String, String> playlists = new LinkedHashMap<>(); // path -> url
        Map<String, String> jsons = new LinkedHashMap<>();
        Map<String, String> guides = new LinkedHashMap<>();
        Map<String, String> texts = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        seen.add(key(root));

        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        try {
            List<String[]> level = new ArrayList<>(); // {url, html}
            level.add(new String[]{root, first});
            int pages = 1;
            for (int depth = 0; !level.isEmpty(); depth++) {
                List<String> next = new ArrayList<>();
                for (String[] pg : level) {
                    for (String h : hrefs(pg[1])) {
                        String u = resolve(pg[0], h);
                        if (u == null) continue;
                        String path = relPath(u, root);
                        String name = nameOf(path);
                        if (name.startsWith(".") || name.isEmpty()) continue; // hidden files, "../"
                        if (u.contains("?") && !RepoLists.isPlaylist(lowerPath(u)) && !isJson(u)) continue; // sort links
                        if (lowerPath(u).endsWith("/")) {
                            if (!under(u, root) || !seen.add(key(u))) continue;
                            if (depth + 1 < MAX_DEPTH && pages + next.size() < MAX_PAGES) next.add(u);
                        } else if (RepoLists.isPlaylist(lowerPath(u))) {
                            if (!playlists.containsKey(path)) playlists.put(path, u);
                        } else if (isJson(u)) {
                            if (!jsons.containsKey(path)) jsons.put(path, u);
                        } else if (isGuide(u) && under(u, root)) {
                            if (!guides.containsKey(path)) guides.put(path, u);
                        } else if (RepoLists.isTextFile(lowerPath(u)) && under(u, root)) {
                            if (!texts.containsKey(path)) texts.put(path, u);
                        }
                    }
                }
                List<Future<String>> got = new ArrayList<>();
                for (final String u : next) got.add(pool.submit(() -> {
                    try {
                        return f.page(u);
                    } catch (Exception e) {
                        return null;
                    }
                }));
                level = new ArrayList<>();
                for (int i = 0; i < next.size(); i++) {
                    String html;
                    try {
                        html = got.get(i).get();
                    } catch (Exception e) {
                        html = null;
                    }
                    if (html != null) level.add(new String[]{next.get(i), html});
                }
                pages += next.size();
            }

            // a guide with no playlist beside it: the site may make "us.m3u8" on request without listing it
            Set<String> listed = new HashSet<>();
            for (String p : playlists.keySet()) listed.add(stem(p));
            Map<String, String> probes = new LinkedHashMap<>();
            for (Map.Entry<String, String> g : guides.entrySet()) {
                String s = stem(g.getKey());
                if (listed.contains(s) || probes.containsKey(s + ".m3u8") || probes.size() >= MAX_PROBES) continue;
                String gu = g.getValue();
                String base = gu.substring(0, gu.length() - nameOf(g.getKey()).length());
                probes.put(s + ".m3u8", base + nameOf(s) + ".m3u8");
            }
            Map<String, Future<Boolean>> probed = new LinkedHashMap<>();
            for (final Map.Entry<String, String> p : probes.entrySet()) {
                probed.put(p.getKey(), pool.submit(() -> f.isPlaylist(p.getValue())));
            }

            // the same list as .json and .json.gz: check one
            Map<String, String> jsonOnce = new LinkedHashMap<>();
            Set<String> jsonStems = new HashSet<>();
            for (Map.Entry<String, String> j : jsons.entrySet()) {
                if (jsonOnce.size() >= MAX_JSON) break;
                if (jsonStems.add(stem(j.getKey()))) jsonOnce.put(j.getKey(), j.getValue());
            }
            Map<String, Future<Integer>> counted = new LinkedHashMap<>();
            for (final Map.Entry<String, String> j : jsonOnce.entrySet()) {
                counted.put(j.getKey(), pool.submit(() -> f.jsonChannels(j.getValue())));
            }

            // .txt files: only those that hold channels (not readmes, not a playlist's hints file)
            Set<String> allPaths = new HashSet<>(playlists.keySet());
            allPaths.addAll(texts.keySet());
            Map<String, Future<Boolean>> textChecked = new LinkedHashMap<>();
            for (final Map.Entry<String, String> t : texts.entrySet()) {
                if (textChecked.size() >= MAX_TEXT) break;
                if (!RepoLists.isTextCandidate(t.getKey(), allPaths)) continue;
                textChecked.put(t.getKey(), pool.submit(() -> f.isTextList(t.getValue())));
            }

            List<String[]> out = new ArrayList<>();
            for (Map.Entry<String, String> p : playlists.entrySet()) out.add(row(p.getKey(), p.getValue()));
            for (Map.Entry<String, Future<Boolean>> p : probed.entrySet()) {
                if (Boolean.TRUE.equals(get(p.getValue()))) out.add(row(p.getKey(), probes.get(p.getKey())));
            }
            for (Map.Entry<String, Future<Integer>> j : counted.entrySet()) {
                Integer n = get(j.getValue());
                if (n != null && n > 0) out.add(row(j.getKey(), jsonOnce.get(j.getKey())));
            }
            for (Map.Entry<String, Future<Boolean>> t : textChecked.entrySet()) {
                if (Boolean.TRUE.equals(get(t.getValue()))) out.add(row(t.getKey(), texts.get(t.getKey())));
            }
            distinctLabels(out);
            return out;
        } finally {
            pool.shutdownNow();
        }
    }

    private static <T> T get(Future<T> f) {
        try {
            return f.get();
        } catch (Exception e) {
            return null;
        }
    }

    private static String[] row(String path, String url) {
        return new String[]{RepoLists.label(path.replaceFirst("(?i)\\.gz$", "")), url, path};
    }

    /**
     * The same name more than once (Samsung's and Pluto's "us.m3u8" are both "United States"): add the
     * folder ("United States · Samsung TV Plus"), then two folders, and only then the file path. Sorted by name.
     */
    public static void distinctLabels(List<String[]> out) {
        String[] base = new String[out.size()];
        for (int i = 0; i < out.size(); i++) base[i] = out.get(i)[0];
        for (int depth = 1; depth <= 3; depth++) {
            Map<String, Integer> counts = new HashMap<>();
            for (String[] r : out) counts.put(r[0], counts.containsKey(r[0]) ? counts.get(r[0]) + 1 : 1);
            boolean any = false;
            for (int i = 0; i < out.size(); i++) {
                String[] r = out.get(i);
                if (counts.get(r[0]) <= 1) continue;
                any = true;
                String path = r[2];
                int slash = path.lastIndexOf('/');
                String folder = slash > 0 ? RepoLists.folderTitle(path.substring(0, slash), depth) : "";
                r[0] = depth < 3 && !folder.isEmpty() && !folder.equals(base[i]) ? base[i] + "  ·  " + folder : path;
            }
            if (!any) break;
        }
        java.util.Collections.sort(out, (a, b) -> a[0].compareToIgnoreCase(b[0]));
    }
}
