package com.tonton.player;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;

/**
 * Cheap "is this stream alive?" check: one request, reads at most a few KB, plays nothing.
 * Pure Java so it can be tested off-device.
 */
public final class StreamProbe {

    private static final int MAX_BYTES = 8 * 1024;

    private StreamProbe() {}

    /** @param headers full header set including User-Agent (see {@link StreamHeaders}) */
    public static boolean isOnline(String url, Map<String, String> headers) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return true; // can't probe, assume ok
        String current = url;
        try {
            for (int hop = 0; hop < 6; hop++) {
                HttpURLConnection c = (HttpURLConnection) new URL(current).openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(10000);
                c.setReadTimeout(12000);
                for (Map.Entry<String, String> h : headers.entrySet()) {
                    c.setRequestProperty(h.getKey(), h.getValue());
                }
                int code = c.getResponseCode();
                if (code >= 300 && code < 400) {
                    String loc = c.getHeaderField("Location");
                    c.disconnect();
                    if (loc == null) return false;
                    current = new URL(new URL(current), loc).toString();
                    continue;
                }
                if (code < 200 || code >= 300) {
                    c.disconnect();
                    return false;
                }
                String type = c.getContentType() == null ? "" : c.getContentType().toLowerCase(Locale.ROOT);
                byte[] data = readSome(c.getInputStream());
                c.disconnect();
                return looksLikeStream(current, type, data);
            }
        } catch (Exception e) {
            return false;
        }
        return false;
    }

    static boolean looksLikeStream(String url, String contentType, byte[] data) {
        if (data.length == 0) return false;
        String head = new String(data, 0, Math.min(data.length, 512), StandardCharsets.ISO_8859_1)
                .trim().toLowerCase(Locale.ROOT);
        boolean hlsUrl = url.toLowerCase(Locale.ROOT).contains(".m3u8");
        if (head.startsWith("#extm3u")) return true;               // HLS playlist
        if (head.startsWith("<?xml") && head.contains("<mpd")) return true;   // DASH
        if (head.startsWith("<!doctype") || head.startsWith("<html")) return false; // error/landing page
        if (head.startsWith("{")) return false;                      // JSON error
        if (hlsUrl || contentType.contains("mpegurl")) return false; // should have been a playlist
        // MPEG-TS packets start with 0x47; otherwise accept any video/binary payload
        if ((data[0] & 0xFF) == 0x47) return true;
        return contentType.startsWith("video/") || contentType.startsWith("application/octet-stream")
                || contentType.isEmpty() || data.length >= 1024;
    }

    private static byte[] readSome(InputStream in) throws Exception {
        try {
            byte[] buf = new byte[MAX_BYTES];
            int total = 0, n;
            while (total < MAX_BYTES && (n = in.read(buf, total, MAX_BYTES - total)) != -1) {
                total += n;
                if (total >= 1024) break; // enough to judge
            }
            byte[] out = new byte[total];
            System.arraycopy(buf, 0, out, 0, total);
            return out;
        } finally {
            in.close();
        }
    }
}
