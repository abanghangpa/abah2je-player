package com.zaa.player;

/** Is a downloaded "playlist" really one? (pure Java, unit-tested) */
public final class PlaylistCheck {

    private PlaylistCheck() {}

    /** XML or a web page instead of a playlist: why, or null. */
    static String markupReason(String head) {
        String t = head.startsWith("\uFEFF") ? head.substring(1) : head;
        t = t.trim().toLowerCase(java.util.Locale.ROOT);
        if (!t.startsWith("<")) return null;
        if (t.contains("<addon")) {
            return "This is a Kodi add-on file (addon.xml), not a playlist. Use \"Import from a Kodi add-on or repo…\" "
                    + "on the Add playlist screen.";
        }
        if (t.startsWith("<!doctype html") || t.startsWith("<html") || t.contains("<head") || t.contains("<body")) {
            return "This link returns a web page, not a playlist. If it's a site with folders of playlists, add it as "
                    + "\"Lists from a GitHub repo or website folders\". Otherwise check the link (it may need signing in or may have moved).";
        }
        if (t.contains("<tv") || t.contains("<programme")) return "This is a TV guide (XMLTV), not a playlist.";
        return "This is an XML file, not a playlist.";
    }

    public static boolean isGzip(byte[] b, int n) {
        return n >= 2 && (b[0] & 0xFF) == 0x1F && (b[1] & 0xFF) == 0x8B;
    }

    /** Why these first bytes aren't a playlist, or null if they could be one. */
    public static String notAPlaylist(byte[] b, int n) {
        if (n >= 4 && b[0] == 'P' && b[1] == 'K' && b[2] == 3 && b[3] == 4) {
            return "This link is a zip file, not a playlist. If it's a Kodi add-on or repository, use "
                    + "\"Import from a Kodi add-on or repo…\" on the Add playlist screen.";
        }
        if (isGzip(b, n)) return null; // a gzip'd playlist: unpacked before reading
        String why = markupReason(new String(b, 0, Math.max(0, n), java.nio.charset.StandardCharsets.UTF_8));
        if (why != null) return why;
        int bad = 0;
        for (int i = 0; i < n; i++) {
            int c = b[i] & 0xFF;
            if (c == 0 || (c < 9) || (c > 13 && c < 32)) bad++;
        }
        if (n > 0 && bad * 10 > n) return "This file isn't a playlist (it looks like a binary file).";
        return null;
    }
}
