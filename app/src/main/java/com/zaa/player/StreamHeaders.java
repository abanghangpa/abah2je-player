package com.zaa.player;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;

/** Works out the exact HTTP headers to send for a stream, imitating a web browser where needed. */
public final class StreamHeaders {

    public static final String PLAYER_UA = "VLC/3.0.20 LibVLC/3.0.20";

    public static final String BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    /**
     * Tried in turn when a server answers with a web page or nothing instead of the stream and
     * neither the playlist nor the channel chose a User-Agent: many IPTV panels only serve the
     * players they know.
     */
    public static final String[] FALLBACK_UAS = {PLAYER_UA, "IPTVSmartersPro", BROWSER_UA};

    private StreamHeaders() {}

    /**
     * @param channel       the channel being played
     * @param playlistUa    User-Agent set on the playlist in the app (may be empty)
     * @return all headers including "User-Agent"
     */
    public static Map<String, String> forChannel(Channel channel, String playlistUa) {
        Map<String, String> h = new LinkedHashMap<>(channel.headers);
        String referer = h.get(Channel.REFERER);
        boolean browserStyle = referer != null || h.containsKey(Channel.ORIGIN) || h.containsKey(Channel.COOKIE);

        if (!h.containsKey(Channel.UA)) {
            if (playlistUa != null && !playlistUa.trim().isEmpty()) {
                h.put(Channel.UA, playlistUa.trim());
            } else {
                // Sites that check Referer/Origin usually also reject non-browser user agents
                h.put(Channel.UA, browserStyle ? BROWSER_UA : PLAYER_UA);
            }
        }
        // A browser playing video from a web page sends Origin along with Referer
        if (referer != null && !h.containsKey(Channel.ORIGIN)) {
            String origin = originOf(referer);
            if (origin != null) h.put(Channel.ORIGIN, origin);
        }
        return h;
    }

    static String originOf(String url) {
        try {
            URI u = new URI(url.trim());
            if (u.getScheme() == null || u.getHost() == null) return null;
            String o = u.getScheme() + "://" + u.getHost();
            if (u.getPort() != -1) o += ":" + u.getPort();
            return o;
        } catch (Exception e) {
            return null;
        }
    }
}
