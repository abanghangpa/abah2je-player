package com.zaa.player;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Helpers for picking playlists out of a GitHub repository (pure Java). */
public final class RepoLists {

    /** File names too generic to describe a list; the folder name is used instead. */
    private static final Set<String> GENERIC = new HashSet<>(Arrays.asList(
            "livetv", "live", "playlist", "playlists", "index", "channels", "channel", "list", "tv",
            "streams", "main", "all", "output", "m3u", "default"));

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

    /** A GitHub repository page (not a single file): it holds playlists, so it's added as "GitHub lists". */
    public static boolean isRepoPage(String link) {
        if (link == null) return false;
        String l = link.trim().toLowerCase(Locale.ROOT).replaceFirst("^https?://", "").replaceFirst("^www\\.", "");
        if (!l.startsWith("github.com/")) return false;
        if (l.contains("/blob/") || l.contains("/raw/")) return false;
        return parse(link) != null;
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

    /** Is this file inside the chosen folder (or anywhere when no folder was given)? */
    public static boolean inFolder(String path, String folder) {
        return folder.isEmpty() || path.startsWith(folder + "/");
    }

    /** "LiveTV/Malaysia/LiveTV.m3u" -> "Malaysia"; "lists/sports.m3u" -> "sports". */
    public static String label(String path) {
        String[] parts = path.split("/");
        String file = parts[parts.length - 1];
        int dot = file.lastIndexOf('.');
        String stem = dot > 0 ? file.substring(0, dot) : file;
        if (parts.length >= 2 && GENERIC.contains(stem.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", ""))) {
            return parts[parts.length - 2];
        }
        return stem;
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
