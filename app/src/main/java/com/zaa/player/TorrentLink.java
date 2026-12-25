package com.zaa.player;

import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A torrent from an add-on, kept as a magnet link so it can sit in the player's lists like any other
 * address: the hash, which file to play, and the trackers that know who has it.
 */
final class TorrentLink {
    private static final Pattern HASH = Pattern.compile("[0-9a-fA-F]{40}|[2-7a-zA-Z]{32}");
    private static final Pattern EPISODE = Pattern.compile("(?i)s(\\d{1,2})[ ._-]*e(\\d{1,3})(?!\\d)");
    private static final Pattern VIDEO = Pattern.compile("(?i).+\\.(mkv|mp4|m4v|avi|mov|ts|m2ts|webm|mpg|mpeg|wmv|flv|ogv)");
    private static final int MAX_TRACKERS = 30;
    /** Asked when an add-on names no trackers, as finding who has it is slow without any. */
    static final String[] COMMON_TRACKERS = {
            "udp://tracker.opentrackr.org:1337/announce",
            "udp://open.stealth.si:80/announce",
            "udp://tracker.torrent.eu.org:451/announce",
            "udp://exodus.desync.com:6969/announce",
            "udp://open.demonii.com:1337/announce",
            "udp://explodie.org:6969/announce",
            "udp://tracker.dler.org:6969/announce",
            "udp://tracker.theoks.net:6969/announce",
    };

    String hash = "";
    /** The file's place in the torrent, or -1 when the add-on didn't say. */
    int file = -1;
    /** The file's size when the add-on said, else 0. */
    long size;
    String fileName = "", title = "";
    final List<String> trackers = new ArrayList<>();

    static boolean is(String url) {
        return url != null && url.regionMatches(true, 0, "magnet:?", 0, 8);
    }

    static boolean isHash(String s) {
        return s != null && HASH.matcher(s).matches();
    }

    /** Takes "tracker:udp://…" (as add-ons write it) or the bare address; anything else is left out. */
    void addTracker(String t) {
        if (t.startsWith("tracker:")) t = t.substring("tracker:".length());
        String l = t.toLowerCase(Locale.ROOT);
        if (!l.startsWith("udp://") && !l.startsWith("http://") && !l.startsWith("https://")) return;
        if (trackers.size() < MAX_TRACKERS && !trackers.contains(t)) trackers.add(t);
    }

    String url() {
        StringBuilder b = new StringBuilder("magnet:?xt=urn:btih:").append(hash);
        if (file >= 0) b.append("&so=").append(file);
        if (size > 0) b.append("&xl=").append(size);
        if (!title.isEmpty()) b.append("&dn=").append(Stremio.enc(title));
        if (!fileName.isEmpty()) b.append("&fn=").append(Stremio.enc(fileName));
        for (String t : trackers) b.append("&tr=").append(Stremio.enc(t));
        return b.toString();
    }

    /** Reads a magnet link; null when it has no usable hash. */
    static TorrentLink parse(String url) {
        if (!is(url)) return null;
        TorrentLink l = new TorrentLink();
        for (String part : url.substring(8).split("&")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            String k = part.substring(0, eq).toLowerCase(Locale.ROOT), v;
            try {
                v = URLDecoder.decode(part.substring(eq + 1), "UTF-8");
            } catch (Exception e) {
                continue;
            }
            switch (k) {
                case "xt":
                    if (v.toLowerCase(Locale.ROOT).startsWith("urn:btih:") && isHash(v.substring(9))) l.hash = v.substring(9);
                    break;
                case "so": l.file = (int) number(v, -1); break;
                case "xl": l.size = number(v, 0); break;
                case "dn": l.title = v; break;
                case "fn": l.fileName = v; break;
                case "tr": l.addTracker(v); break;
                default: break;
            }
        }
        return l.hash.isEmpty() ? null : l;
    }

    private static long number(String s, long otherwise) {
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return otherwise;
        }
    }

    /**
     * Which of the torrent's files to play: the one the add-on named, else the episode in the title,
     * else the biggest video. -1 when there's no video.
     */
    int pick(List<String> names, List<Long> sizes) {
        if (file >= 0 && file < names.size()) return file;
        if (!fileName.isEmpty()) {
            for (int i = 0; i < names.size(); i++) if (base(names.get(i)).equalsIgnoreCase(base(fileName))) return i;
        }
        Matcher want = EPISODE.matcher(title);
        if (want.find()) {
            int best = -1;
            for (int i = 0; i < names.size(); i++) {
                Matcher m = EPISODE.matcher(base(names.get(i)));
                if (!VIDEO.matcher(names.get(i)).matches() || !m.find()) continue;
                if (Integer.parseInt(m.group(1)) != Integer.parseInt(want.group(1))
                        || Integer.parseInt(m.group(2)) != Integer.parseInt(want.group(2))) continue;
                if (best < 0 || sizes.get(i) > sizes.get(best)) best = i;
            }
            if (best >= 0) return best;
        }
        int best = -1;
        for (int i = 0; i < names.size(); i++) {
            if (VIDEO.matcher(names.get(i)).matches() && (best < 0 || sizes.get(i) > sizes.get(best))) best = i;
        }
        return best;
    }

    private static String base(String path) {
        return path.substring(Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\')) + 1);
    }
}
