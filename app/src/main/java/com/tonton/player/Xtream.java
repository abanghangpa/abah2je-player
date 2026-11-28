package com.tonton.player;

import java.util.Locale;

/** URL helpers for Xtream Codes servers (pure Java, no Android deps). */
public final class Xtream {

    private Xtream() {}

    /** Turns whatever the user typed into "http(s)://host:port[/path]" with no trailing slash. */
    public static String normalizeServer(String input) {
        String s = input == null ? "" : input.trim();
        if (s.isEmpty()) return s;
        if (!s.contains("://")) s = "http://" + s;
        int q = s.indexOf('?');
        if (q >= 0) s = s.substring(0, q);
        String lower = s.toLowerCase(Locale.ROOT);
        for (String suffix : new String[]{"/player_api.php", "/get.php", "/xmltv.php", "/panel_api.php"}) {
            if (lower.endsWith(suffix)) {
                s = s.substring(0, s.length() - suffix.length());
                lower = s.toLowerCase(Locale.ROOT);
            }
        }
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    public static String liveUrl(String server, String user, String pass, String streamId, String ext) {
        return normalizeServer(server) + "/live/" + user + "/" + pass + "/" + streamId + "." + ext;
    }

    /**
     * If an M3U link is really an Xtream "get.php?username=..&password=.." link,
     * returns {server, username, password}; otherwise null.
     */
    public static String[] fromGetPhpLink(String link) {
        if (link == null) return null;
        String l = link.trim();
        int q = l.indexOf('?');
        if (q < 0 || !l.substring(0, q).toLowerCase(Locale.ROOT).endsWith("/get.php")) return null;
        String user = null, pass = null;
        for (String kv : l.substring(q + 1).split("&")) {
            int eq = kv.indexOf('=');
            if (eq <= 0) continue;
            String k = kv.substring(0, eq);
            String v = kv.substring(eq + 1);
            if (k.equalsIgnoreCase("username")) user = v;
            else if (k.equalsIgnoreCase("password")) pass = v;
        }
        if (user == null || pass == null || user.isEmpty() || pass.isEmpty()) return null;
        return new String[]{normalizeServer(l), user, pass};
    }
}
