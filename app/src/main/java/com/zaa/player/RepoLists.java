package com.zaa.player;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Helpers for picking playlists out of a GitHub repository (pure Java). */
public final class RepoLists {

    /** File names too generic to describe a list; the folder name is used instead. */
    private static final Set<String> GENERIC = new HashSet<>(Arrays.asList(
            "livetv", "live", "playlist", "playlists", "index", "channels", "channel", "list", "tv",
            "streams", "main", "all", "output", "m3u", "default"));

    /** Folder names that say nothing about what's inside ("SpecialLinks/CHILE/Unknown/..."): skipped when naming. */
    private static final Set<String> FILLER_FOLDERS = new HashSet<>(Arrays.asList(
            "unknown", "other", "others", "misc", "files", "data", "output", "lists", "list", "playlist",
            "playlists", "m3u", "default", "all", "main", "src"));

    private static boolean isFiller(String segment) {
        return FILLER_FOLDERS.contains(segment.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", ""));
    }

    /**
     * A name for a list whose file name is shared with others ("SpecialLinks/BEIN_SPORTS/Unknown/SpecialLinks.m3u"
     * -> "BEIN SPORTS"): the nearest folder that isn't filler and isn't just the file's own name again.
     * {@code depth} 2 joins the two nearest such folders ("Chile / Sports").
     */
    public static String distinctLabel(String path, int depth) {
        String[] parts = path.split("/");
        String file = parts[parts.length - 1];
        int dot = file.lastIndexOf('.');
        String stem = (dot > 0 ? file.substring(0, dot) : file).toLowerCase(Locale.ROOT);
        List<String> picked = new java.util.ArrayList<>();
        for (int i = parts.length - 2; i >= 0 && picked.size() < depth; i--) {
            String seg = parts[i];
            if (seg.isEmpty() || isFiller(seg) || seg.toLowerCase(Locale.ROOT).equals(stem)) continue;
            picked.add(0, tidyName(seg));
        }
        if (picked.isEmpty()) return label(path);
        return join(picked);
    }

    private static String join(List<String> parts) {
        StringBuilder b = new StringBuilder();
        for (String p : parts) {
            if (b.length() > 0) b.append(" / ");
            b.append(p);
        }
        return b.toString();
    }

    /** A folder path made readable for people: filler folders dropped, country shown ("x/StreamsTV-RU" -> "Russia (StreamsTV-RU)"). */
    public static String folderTitle(String folderPath, int depth) {
        String[] parts = folderPath.split("/");
        List<String> picked = new java.util.ArrayList<>();
        for (int i = parts.length - 1; i >= 0 && picked.size() < depth; i--) {
            if (parts[i].isEmpty() || isFiller(parts[i])) continue;
            picked.add(0, tidyName(parts[i]));
        }
        if (picked.isEmpty()) return folderPath;
        picked.set(picked.size() - 1, folderDisplay(picked.get(picked.size() - 1)));
        return join(picked);
    }

    /** The repo's top folder a file is in ("SpecialLinks/CHILE/Unknown/x.m3u" -> "SpecialLinks"), or "". */
    public static String topFolder(String path) {
        int i = path.indexOf('/');
        return i > 0 ? tidyName(path.substring(0, i)) : "";
    }

    private RepoLists() {}

    /** Parsed "owner/repo[/tree/branch/path]". branch/path may be empty. */
    public static final class Ref {
        public final String owner, repo, branch, path;

        Ref(String owner, String repo, String branch, String path) {
            this.owner = owner;
            this.repo = repo;
            this.branch = branch;
            this.path = path;
        }

        public String display() {
            return owner + "/" + repo + (path.isEmpty() ? "" : "/" + path);
        }
    }

    /**
     * Accepts "https://github.com/o/r", "github.com/o/r/tree/main/LiveTV", "o/r",
     * "https://github.com/o/r.git". Returns null if it doesn't look like a repo.
     */
    public static Ref parse(String input) {
        if (input == null) return null;
        String s = input.trim();
        s = s.replaceFirst("(?i)^https?://", "").replaceFirst("(?i)^www\\.", "");
        if (s.toLowerCase(Locale.ROOT).startsWith("github.com/")) s = s.substring("github.com/".length());
        int q = s.indexOf('?');
        if (q >= 0) s = s.substring(0, q);
        int hash = s.indexOf('#');
        if (hash >= 0) s = s.substring(0, hash);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        String[] p = s.split("/");
        if (p.length < 2 || p[0].isEmpty() || p[1].isEmpty()) return null;
        String owner = p[0];
        String repo = p[1].endsWith(".git") ? p[1].substring(0, p[1].length() - 4) : p[1];
        String branch = "", path = "";
        if (p.length >= 4 && (p[2].equals("tree") || p[2].equals("blob"))) {
            branch = p[3];
            StringBuilder b = new StringBuilder();
            for (int i = 4; i < p.length; i++) {
                if (b.length() > 0) b.append('/');
                b.append(decodeSpaces(p[i]));
            }
            path = b.toString();
        }
        if (!owner.matches("[A-Za-z0-9-]+") || !repo.matches("[A-Za-z0-9_.-]+")) return null;
        return new Ref(owner, repo, branch, path);
    }

    /** GitHub's own pages that look like "github.com/name" but aren't a user or organisation. */
    private static final Set<String> NOT_ACCOUNTS = new HashSet<>(Arrays.asList(
            "features", "topics", "collections", "trending", "explore", "marketplace", "sponsors", "settings",
            "login", "logout", "signup", "join", "about", "pricing", "enterprise", "team", "customer-stories",
            "security", "readme", "search", "notifications", "issues", "pulls", "discussions", "codespaces",
            "orgs", "users", "new", "organizations", "site", "contact", "apps", "events", "stars", "watching",
            "dashboard", "account", "home", "resources", "solutions", "partners", "git-guides", "copilot"));

    /**
     * The GitHub user or organisation of an account link ("github.com/Jstore7", ".../Jstore7?tab=repositories"),
     * else null. A repo link ("github.com/owner/repo") isn't an account link.
     */
    public static String accountOf(String input) {
        if (input == null) return null;
        String s = input.trim().replaceFirst("(?i)^https?://", "").replaceFirst("(?i)^www\\.", "");
        if (!s.toLowerCase(Locale.ROOT).startsWith("github.com/")) return null;
        s = s.substring("github.com/".length());
        for (char c : new char[]{'?', '#'}) {
            int i = s.indexOf(c);
            if (i >= 0) s = s.substring(0, i);
        }
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (s.startsWith("orgs/")) s = s.substring(5); // github.com/orgs/Name(/repositories)
        if (s.endsWith("/repositories")) s = s.substring(0, s.length() - "/repositories".length());
        if (s.isEmpty() || s.contains("/")) return null;
        if (!s.matches("[A-Za-z0-9](?:[A-Za-z0-9-]{0,38})")) return null;
        if (NOT_ACCOUNTS.contains(s.toLowerCase(Locale.ROOT))) return null;
        return s;
    }

    /**
     * Repo names on a GitHub account page's HTML (the fallback when GitHub's API limit is used up):
     * links like href="/owner/repo" marked as code repositories.
     */
    public static List<String> reposInAccountPage(String owner, String html) {
        List<String> out = new ArrayList<>();
        if (html == null) return out;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "href=\"/" + java.util.regex.Pattern.quote(owner) + "/([A-Za-z0-9_.-]+)\"[^>]*codeRepository",
                java.util.regex.Pattern.CASE_INSENSITIVE).matcher(html);
        while (m.find()) {
            if (!out.contains(m.group(1))) out.add(m.group(1));
        }
        return out;
    }

    /** A GitHub repository page (not a single file): it holds playlists, so it's added as "GitHub lists". */
    public static boolean isRepoPage(String link) {
        if (link == null) return false;
        String l = link.trim().toLowerCase(Locale.ROOT).replaceFirst("^https?://", "").replaceFirst("^www\\.", "");
        if (!l.startsWith("github.com/")) return false;
        if (l.contains("/blob/") || l.contains("/raw/")) return false;
        return parse(link) != null;
    }

    /** A link to a .txt file: added as a playlist (never a stream to play). */
    public static boolean isTextLink(String link) {
        if (link == null) return false;
        String l = link.trim().toLowerCase(Locale.ROOT);
        int cut = l.length();
        for (char c : new char[]{'?', '#', '|'}) {
            int i = l.indexOf(c);
            if (i >= 0 && i < cut) cut = i;
        }
        return l.startsWith("http") && l.substring(0, cut).endsWith(".txt");
    }

    /** A link to a playlist file (.m3u anywhere; .m3u/.m3u8 kept on GitHub), not a video stream. */
    public static boolean isPlaylistLink(String link) {
        if (link == null) return false;
        String l = link.trim().toLowerCase(Locale.ROOT);
        int cut = l.length();
        for (char c : new char[]{'?', '#', '|'}) {
            int i = l.indexOf(c);
            if (i >= 0 && i < cut) cut = i;
        }
        String path = l.substring(0, cut);
        boolean m3u = path.endsWith(".m3u"), m3u8 = path.endsWith(".m3u8");
        if (!m3u && !m3u8) return false;
        boolean github = path.contains("://github.com/") || path.contains("://www.github.com/")
                || path.contains("://raw.githubusercontent.com/") || path.contains("://gist.githubusercontent.com/");
        return m3u || github; // a .m3u8 elsewhere is usually a stream (HLS), not a list
    }

    /**
     * A .m3u8 file on GitHub: it may be a channel list or one stream (collector repos keep one HLS
     * playlist per channel), so it has to be looked inside before deciding to play it or add it.
     */
    public static boolean isGithubM3u8(String link) {
        if (link == null) return false;
        String l = link.trim().toLowerCase(Locale.ROOT);
        int cut = l.length();
        for (char c : new char[]{'?', '#', '|'}) {
            int i = l.indexOf(c);
            if (i >= 0 && i < cut) cut = i;
        }
        String path = l.substring(0, cut);
        if (!path.endsWith(".m3u8")) return false;
        return path.contains("://github.com/") || path.contains("://www.github.com/")
                || path.contains("://raw.githubusercontent.com/") || path.contains("://gist.githubusercontent.com/");
    }

    /** A channel name for a one-stream file from its link: ".../Web/main/TV3.m3u8" -> "TV3". */
    public static String streamNameFromUrl(String link) {
        String t = link == null ? "" : link.trim();
        int cut = t.length();
        for (char c : new char[]{'?', '#', '|'}) {
            int i = t.indexOf(c);
            if (i >= 0 && i < cut) cut = i;
        }
        t = t.substring(0, cut);
        while (t.endsWith("/")) t = t.substring(0, t.length() - 1);
        String file = t.substring(t.lastIndexOf('/') + 1);
        try {
            file = java.net.URLDecoder.decode(file.replace("+", "%2B"), "UTF-8");
        } catch (Exception ignored) {
        }
        int dot = file.lastIndexOf('.');
        String stem = dot >= 0 ? file.substring(0, dot) : file;
        String name = tidyName(stem);
        return name.isEmpty() ? "Stream" : name;
    }

    /** GitHub "blob" / "raw" page links to a file become the direct file address. */
    public static String directFileUrl(String link) {
        String t = link.trim();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?i)^https?://(?:www\\.)?github\\.com/([^/]+)/([^/]+)/(?:blob|raw)/(.+)$").matcher(t);
        return m.matches() ? "https://raw.githubusercontent.com/" + m.group(1) + "/" + m.group(2) + "/" + m.group(3) : t;
    }

    public static boolean isPlaylist(String path) {
        String l = path.toLowerCase(Locale.ROOT);
        return l.endsWith(".m3u") || l.endsWith(".m3u8");
    }

    /** A plain-text file (".txt"): a channel list only if what's inside says so. */
    public static boolean isTextFile(String path) {
        return path.toLowerCase(Locale.ROOT).endsWith(".txt");
    }

    /** .txt names that are never channel lists (readme, licence, Python requirements, …). */
    private static final Set<String> NOT_LISTS = new HashSet<>(Arrays.asList(
            "readme", "license", "licence", "copying", "notice", "changelog", "changes", "history", "authors",
            "contributors", "contributing", "credits", "thanks", "todo", "requirements", "robots", "humans",
            "security", "version", "cname", "notes", "release", "releasenotes", "news", "install", "log", "ads",
            "keywords", "blacklist", "blocklist", "whitelist", "allowlist", "cookies", "useragent", "useragents"));

    /**
     * A .txt worth looking inside when searching a repo or site for lists. Not a readme-type file, and not
     * the hints file sitting beside a playlist of the same name ("TV3.txt" next to "TV3.m3u").
     */
    public static boolean isTextCandidate(String path, Set<String> allPaths) {
        if (!isTextFile(path)) return false;
        String stemPath = path.substring(0, path.length() - 4);
        String stem = stemPath.substring(stemPath.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]", "");
        if (stem.isEmpty() || NOT_LISTS.contains(stem)) return false;
        if (stem.startsWith("readme") || stem.startsWith("license") || stem.startsWith("requirements")) return false;
        for (String ext : new String[]{".m3u", ".m3u8", ".M3U", ".M3U8"}) {
            if (allPaths.contains(stemPath + ext)) return false;
        }
        return true;
    }

    /** Is this file inside the chosen folder (or anywhere when no folder was given)? */
    public static boolean inFolder(String path, String folder) {
        return folder.isEmpty() || path.startsWith(folder + "/");
    }

    private static final java.util.regex.Pattern CODE_FILE = java.util.regex.Pattern.compile("^([a-z]{2})(?:[_-](.+))?$");

    /** "my" -> "Malaysia", "us_pluto" -> "United States · Pluto" (iptv-org style); null if not a country code. */
    public static String countryFileName(String stem) {
        java.util.regex.Matcher m = CODE_FILE.matcher(stem);
        if (!m.matches()) return null;
        String code = m.group(1).toUpperCase(Locale.ROOT);
        String name;
        if (code.equals("UK")) name = "United Kingdom";
        else if (NOT_COUNTRIES.contains(code)) return null;
        else name = new Locale("", code).getDisplayCountry(Locale.ENGLISH);
        if (name.isEmpty() || name.equalsIgnoreCase(code)) return null;
        return m.group(2) == null ? name : name + " · " + tidyName(m.group(2));
    }

    /** "LiveTV/Malaysia/LiveTV.m3u" -> "Malaysia"; "lists/sports.m3u" -> "Sports"; "a/111_tv_720p_940290f4.m3u8" -> "111 TV 720p"; "streams/my.m3u" -> "Malaysia". */
    public static String label(String path) {
        String[] parts = path.split("/");
        String file = parts[parts.length - 1];
        int dot = file.lastIndexOf('.');
        String stem = dot > 0 ? file.substring(0, dot) : file;
        String country = countryFileName(stem);
        if (country != null) return country;
        if (parts.length >= 2 && GENERIC.contains(stem.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", ""))) {
            for (int i = parts.length - 2; i >= 0; i--) if (!isFiller(parts[i])) return tidyName(parts[i]);
            return tidyName(parts[parts.length - 2]);
        }
        return tidyName(stem);
    }

    /** The folder a file sits in, readable ("x/StreamsTV-RU/1_1.m3u8" -> "Russia (StreamsTV-RU)"); "Streams" at the top. */
    public static String folderLabel(String path) {
        String[] parts = path.split("/");
        return parts.length >= 2 ? folderDisplay(tidyName(parts[parts.length - 2])) : "Streams";
    }

    private static final java.util.regex.Pattern COUNTRY_TAIL = java.util.regex.Pattern.compile("[-_ ]([A-Za-z]{2})$");
    private static final Set<String> NOT_COUNTRIES = new HashSet<>(Arrays.asList("TV", "HD", "SD", "FM", "AM", "UK"));

    /** "StreamsTV-RU" -> "Russia"; null when the name doesn't end in a country code. */
    public static String countryOf(String folderName) {
        if (folderName == null) return null;
        java.util.regex.Matcher m = COUNTRY_TAIL.matcher(folderName.trim());
        if (!m.find()) return null;
        String code = m.group(1).toUpperCase(Locale.ROOT);
        if (NOT_COUNTRIES.contains(code)) return code.equals("UK") ? "United Kingdom" : null;
        String name = new Locale("", code).getDisplayCountry(Locale.ENGLISH);
        return name.isEmpty() || name.equalsIgnoreCase(code) ? null : name;
    }

    /** "StreamsTV-RU" -> "Russia (StreamsTV-RU)"; other names unchanged. */
    public static String folderDisplay(String folderName) {
        String c = countryOf(folderName);
        return c == null ? folderName : c + " (" + folderName + ")";
    }

    /** A channel name for a one-stream file: numbers-only names get the country/folder in front ("Russia 1-1"). */
    public static String streamName(String path) {
        String name = label(path);
        boolean hasLetter = false;
        for (int i = 0; i < name.length() && !hasLetter; i++) hasLetter = Character.isLetter(name.charAt(i));
        if (hasLetter) return name;
        String[] parts = path.split("/");
        if (parts.length < 2) return "Stream " + name;
        String folder = tidyName(parts[parts.length - 2]);
        String c = countryOf(folder);
        return (c != null ? c : folder) + " " + name;
    }

    private static final java.util.regex.Pattern HASH_TAIL =
            java.util.regex.Pattern.compile("(?i)[ _.-]+(?=[a-f]{0,7}[0-9])[0-9a-f]{8}$");
    private static final Set<String> CAPS = new HashSet<>(Arrays.asList(
            "tv", "hd", "fhd", "uhd", "sd", "fm", "am", "uk", "usa", "us", "uae", "4k", "8k", "bbc", "cnn", "vod"));

    /**
     * File names made readable: a trailing hash goes, underscores become spaces, and an all-lowercase
     * name gets capitals ("111_tv_720p_940290f4" -> "111 TV 720p"). Names with capitals keep them.
     */
    public static String tidyName(String raw) {
        if (raw == null) return "";
        String t = HASH_TAIL.matcher(raw.trim()).replaceFirst("");
        if (t.isEmpty()) t = raw.trim();
        t = t.replaceAll("(?<=\\d)_(?=\\d)", "-"); // "1_1" -> "1-1"
        t = t.replace('_', ' ').replaceAll("\\s+", " ").trim();
        if (!t.equals(t.toLowerCase(Locale.ROOT))) return t;
        StringBuilder b = new StringBuilder();
        for (String w : t.split(" ")) {
            if (w.isEmpty()) continue;
            if (b.length() > 0) b.append(' ');
            if (CAPS.contains(w)) b.append(w.toUpperCase(Locale.ROOT));
            else if (Character.isLetter(w.charAt(0))) b.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1));
            else b.append(w);
        }
        return b.toString();
    }

    /** A folder that may hold one stream per file: 20+ files, mostly .m3u8. Confirm by looking inside a couple. */
    public static boolean maybeStreamFolder(List<String> paths) {
        if (paths.size() < 20) return false;
        int m3u8 = 0;
        for (String p : paths) if (p.toLowerCase(Locale.ROOT).endsWith(".m3u8")) m3u8++;
        return m3u8 * 5 >= paths.size() * 4;
    }

    /**
     * Is this downloaded "list" really one video stream (an HLS playlist) rather than a list of
     * channels? Collector repos keep one .m3u8 per stream; each becomes a single channel.
     */
    public static boolean isHlsStream(String text) {
        if (text == null) return false;
        int n = Math.min(text.length(), 64 * 1024);
        String head = text.substring(0, n);
        return head.contains("#EXT-X-STREAM-INF") || head.contains("#EXT-X-TARGETDURATION");
    }

    /** raw.githubusercontent.com link with each path segment URL-encoded. */
    public static String rawUrl(Ref r, String branch, String path) {
        StringBuilder b = new StringBuilder("https://raw.githubusercontent.com/")
                .append(r.owner).append('/').append(r.repo).append('/').append(branch);
        for (String seg : path.split("/")) b.append('/').append(encodeSegment(seg));
        return b.toString();
    }

    static String encodeSegment(String seg) {
        StringBuilder b = new StringBuilder();
        for (char c : seg.toCharArray()) {
            if (Character.isLetterOrDigit(c) && c < 128 || "-._~".indexOf(c) >= 0) {
                b.append(c);
            } else {
                byte[] bytes = String.valueOf(c).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                for (byte x : bytes) b.append('%').append(String.format("%02X", x & 0xFF));
            }
        }
        return b.toString();
    }

    private static String decodeSpaces(String s) {
        try {
            return java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }
}
