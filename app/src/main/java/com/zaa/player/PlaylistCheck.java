package com.zaa.player;

/** Is a downloaded "playlist" really one? (pure Java, unit-tested) */
public final class PlaylistCheck {

    private PlaylistCheck() {}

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
        int bad = 0;
        for (int i = 0; i < n; i++) {
            int c = b[i] & 0xFF;
            if (c == 0 || (c < 9) || (c > 13 && c < 32)) bad++;
        }
        if (n > 0 && bad * 10 > n) return "This file isn't a playlist (it looks like a binary file).";
        return null;
    }
}
