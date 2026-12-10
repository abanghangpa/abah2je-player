package com.zaa.player;

import java.util.Locale;

/**
 * Which links are served on this device or the local network (pure Java, unit-tested).
 *
 * <p>Local sources — {@code localhost}, {@code 127.x.x.x}, {@code [::1]}, or a private LAN
 * address — work without internet: the stream app that serves them is right there. So for
 * these links "the internet is down" must never pause their checks or make the player wait
 * for a connection that isn't needed, and their failures should say the local server didn't
 * answer rather than blaming the channel's side.
 */
public final class Hosts {

    private Hosts() {}

    /** True for a link this device or the LAN serves itself (loopback or a private address). */
    public static boolean isLocal(String url) {
        String h = host(url);
        return isLoopback(h) || isPrivate(h);
    }

    /** The host of a link, without scheme, userinfo, port or path; "" when there is none. */
    static String host(String url) {
        if (url == null) return "";
        String u = url.trim();
        int scheme = u.indexOf("://");
        if (scheme < 0) return ""; // not a link with a host
        u = u.substring(scheme + 3);
        int at = u.indexOf('@'); // userinfo never contains '/'
        if (at >= 0) u = u.substring(at + 1);
        int end = u.length();
        for (int i = 0; i < u.length(); i++) {
            char ch = u.charAt(i);
            if (ch == '/' || ch == '?' || ch == '#') {
                end = i;
                break;
            }
        }
        String h = u.substring(0, end);
        if (h.startsWith("[")) { // [::1]:80
            int close = h.indexOf(']');
            return close > 0 ? h.substring(1, close) : h;
        }
        int colon = h.indexOf(':'); // name:port or 1.2.3.4:port (never an unbracketed IPv6 here)
        return colon >= 0 ? h.substring(0, colon) : h;
    }

    /** localhost, *.localhost, 127.0.0.0/8 or ::1. */
    static boolean isLoopback(String host) {
        String h = host == null ? "" : host.toLowerCase(Locale.ROOT);
        if (h.isEmpty()) return false;
        if (h.equals("localhost") || h.endsWith(".localhost")) return true;
        if (h.equals("::1") || h.equals("0:0:0:0:0:0:0:1")) return true;
        return h.startsWith("127.");
    }

    /** A private / LAN address: 10.x, 172.16–31.x, 192.168.x, 169.254.x, or fc00::/7 / fe80::/10. */
    static boolean isPrivate(String host) {
        String h = host == null ? "" : host.toLowerCase(Locale.ROOT);
        if (h.isEmpty()) return false;
        if (h.startsWith("10.") || h.startsWith("192.168.") || h.startsWith("169.254.")) return true;
        if (h.startsWith("172.")) { // 172.16.0.0 – 172.31.255.255
            String[] p = h.split("\\.", -1);
            if (p.length == 4) {
                try {
                    int second = Integer.parseInt(p[1]);
                    return second >= 16 && second <= 31;
                } catch (NumberFormatException ignored) {
                    return false;
                }
            }
            return false;
        }
        // IPv6 unique-local (fc00::/7) and link-local (fe80::/10)
        return h.startsWith("fc") || h.startsWith("fd") || h.startsWith("fe8") || h.startsWith("fe9")
                || h.startsWith("fea") || h.startsWith("feb");
    }
}
