package com.zaa.player;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;

/**
 * "Will this stream actually play?" check. Plays nothing and reads only a few KB:
 * the stream list, for HLS the first quality's list, and the start of the first video piece.
 * It also spots encrypted (DRM) streams, which answer normally but can't be played here.
 * Pure Java so it can be tested off-device.
 */
public final class StreamProbe {

    public static final int ONLINE = 1;
    public static final int OFFLINE = 2;
    /** Encrypted with DRM (Widevine/PlayReady/FairPlay/scrambled): only the broadcaster's app can play it. */
    public static final int PROTECTED = 3;

    private static final int LIST_BYTES = 64 * 1024;
    private static final int PIECE_BYTES = 4 * 1024;

    private StreamProbe() {}

    /** Old yes/no form, kept for simple callers. */
    public static boolean isOnline(String url, Map<String, String> headers) {
        return check(url, headers) == ONLINE;
    }

    /** @param headers full header set including User-Agent (see {@link StreamHeaders}) */
    public static int check(String url, Map<String, String> headers) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) return ONLINE; // can't probe
        if (YouTube.isPlayable(url)) return ONLINE; // YouTube pages aren't streams: checked when played
        try {
            Fetched f = fetch(url, headers, LIST_BYTES);
            if (f == null) return OFFLINE;
            // a web page / JSON / XML error with "200 OK" (expired link, login or block page)
            if (StreamSniff.isNotMedia(StreamSniff.kind(f.data, f.data.length))) return OFFLINE;
            String text = f.text();
            String head = text.trim().toLowerCase(Locale.ROOT);
            if (head.startsWith("#extm3u") || isHeaderlessHls(text)) return checkHls(f.url, text, headers, 0);
            if (head.startsWith("<?xml") || head.startsWith("<mpd")) {
                if (!head.contains("<mpd")) return OFFLINE;
                return isDashProtected(text) ? PROTECTED : ONLINE;
            }
            if (!looksLikeStream(f.url, f.contentType, f.data)) return OFFLINE;
            if (isScrambledTs(f.data)) return PROTECTED;
            return ONLINE;
        } catch (Exception e) {
            return OFFLINE;
        }
    }

    // ---------------------------------------------------------------- HLS

    private static int checkHls(String listUrl, String text, Map<String, String> headers, int depth) throws Exception {
        if (isHlsProtected(text)) return PROTECTED;
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.contains("#ext-x-stream-inf")) {
            // master list: look at the first quality
            String variant = firstUriAfter(text, "#EXT-X-STREAM-INF");
            if (variant == null || depth > 2) return ONLINE;
            Fetched v = fetch(resolve(listUrl, variant), headers, LIST_BYTES);
            if (v == null) return OFFLINE;
            String vt = v.text();
            if (!vt.trim().toLowerCase(Locale.ROOT).startsWith("#extm3u") && !isHeaderlessHls(vt)) return OFFLINE;
            return checkHls(v.url, vt, headers, depth + 1);
        }
        // media list: an fMP4 init section can carry the encryption info
        String init = mapUri(text);
        if (init != null) {
            Fetched i = fetch(resolve(listUrl, init), headers, PIECE_BYTES);
            if (i == null) return OFFLINE;
            if (isMp4Protected(i.data)) return PROTECTED;
        }
        String piece = firstMediaUri(text);
        if (piece == null) return ONLINE; // empty live window right now; the list itself works
        Fetched p = fetch(resolve(listUrl, piece), headers, PIECE_BYTES);
        if (p == null || p.data.length == 0) return OFFLINE;
        String ph = new String(p.data, 0, Math.min(p.data.length, 64), StandardCharsets.ISO_8859_1)
                .trim().toLowerCase(Locale.ROOT);
        if (ph.startsWith("<!doctype") || ph.startsWith("<html") || ph.startsWith("{")
                || StreamSniff.isNotMedia(StreamSniff.kind(p.data, p.data.length))) return OFFLINE;
        if (isScrambledTs(p.data) || isMp4Protected(p.data)) return PROTECTED;
        return ONLINE;
    }

    /** Widevine / PlayReady / FairPlay keys or SAMPLE-AES. (Plain AES-128 plays fine, so it's not DRM.) */
    static boolean isHlsProtected(String text) {
        for (String line : text.split("\n")) {
            String l = line.trim().toUpperCase(Locale.ROOT);
            if (!l.startsWith("#EXT-X-KEY") && !l.startsWith("#EXT-X-SESSION-KEY")) continue;
            if (l.contains("METHOD=NONE")) continue;
            if (l.contains("METHOD=SAMPLE-AES") || l.contains("SKD://")
                    || l.contains("EDEF8BA9-79D6-4ACE-A3C8-27DCD51D21ED")   // Widevine
                    || l.contains("9A04F079-9840-4286-AB92-E65BE0885F95")   // PlayReady
                    || l.contains("COM.APPLE.STREAMINGKEYDELIVERY")
                    || l.contains("COM.WIDEVINE") || l.contains("COM.MICROSOFT.PLAYREADY")) {
                return true;
            }
        }
        return false;
    }

    static boolean isDashProtected(String mpd) {
        String l = mpd.toLowerCase(Locale.ROOT);
        return l.contains("<contentprotection") && (l.contains("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed")
                || l.contains("9a04f079-9840-4286-ab92-e65be0885f95") || l.contains("urn:mpeg:dash:mp4protection"));
    }

    /** MPEG-TS packets whose "scrambling control" bits are set are encrypted. */
    static boolean isScrambledTs(byte[] d) {
        int scrambled = 0, packets = 0;
        for (int i = 0; i + 188 <= d.length && packets < 20; i += 188) {
            if ((d[i] & 0xFF) != 0x47) return false; // not TS
            int pid = ((d[i + 1] & 0x1F) << 8) | (d[i + 2] & 0xFF);
            if (pid == 0 || pid == 0x1FFF) continue;  // tables and padding are never scrambled
            packets++;
            if ((d[i + 3] & 0xC0) != 0) scrambled++;
        }
        return packets > 0 && scrambled * 2 >= packets;
    }

    /** fMP4 with encryption boxes (pssh / tenc / encv / enca). */
    static boolean isMp4Protected(byte[] d) {
        String s = new String(d, StandardCharsets.ISO_8859_1);
        return s.contains("pssh") || s.contains("tenc") || s.contains("encv") || s.contains("enca");
    }

    private static String firstUriAfter(String text, String tag) {
        String[] lines = text.split("\n");
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].trim().toUpperCase(Locale.ROOT).startsWith(tag)) {
                for (int j = i + 1; j < lines.length; j++) {
                    String u = lines[j].trim();
                    if (!u.isEmpty() && !u.startsWith("#")) return u;
                }
            }
        }
        return null;
    }

    private static String firstMediaUri(String text) {
        for (String line : text.split("\n")) {
            String u = line.trim();
            if (!u.isEmpty() && !u.startsWith("#")) return u;
        }
        return null;
    }

    private static String mapUri(String text) {
        for (String line : text.split("\n")) {
            String l = line.trim();
            if (l.toUpperCase(Locale.ROOT).startsWith("#EXT-X-MAP")) {
                int i = l.indexOf("URI=\"");
                if (i < 0) return null;
                int j = l.indexOf('"', i + 5);
                return j > i ? l.substring(i + 5, j) : null;
            }
        }
        return null;
    }

    static String resolve(String base, String ref) throws Exception {
        return new URL(new URL(base), ref).toString();
    }

    // ---------------------------------------------------------------- generic

    /** An HLS playlist missing its #EXTM3U first line (byte-order mark and blank lines ignored). */
    static boolean isHeaderlessHls(String text) {
        String t = text;
        if (t.startsWith("\uFEFF")) t = t.substring(1);
        t = t.trim().toUpperCase(Locale.ROOT);
        return t.startsWith("#EXT") && !t.startsWith("#EXTM3U");
    }

    static boolean looksLikeStream(String url, String contentType, byte[] data) {
        if (data.length == 0) return false;
        String head = new String(data, 0, Math.min(data.length, 512), StandardCharsets.ISO_8859_1)
                .trim().toLowerCase(Locale.ROOT);
        boolean hlsUrl = url.toLowerCase(Locale.ROOT).contains(".m3u8");
        if (head.startsWith("#extm3u")) return true;
        if (head.startsWith("<?xml") && head.contains("<mpd")) return true;
        if (head.startsWith("<!doctype") || head.startsWith("<html")) return false;
        if (head.startsWith("{")) return false;
        if (hlsUrl || contentType.contains("mpegurl")) return false;
        if ((data[0] & 0xFF) == 0x47) return true;
        return contentType.startsWith("video/") || contentType.startsWith("application/octet-stream")
                || contentType.isEmpty() || data.length >= 1024;
    }

    private static final class Fetched {
        final String url, contentType;
        final byte[] data;

        Fetched(String url, String contentType, byte[] data) {
            this.url = url;
            this.contentType = contentType;
            this.data = data;
        }

        String text() {
            return new String(data, StandardCharsets.UTF_8);
        }
    }

    /** GET following redirects; null on any HTTP error. Reads at most {@code max} bytes. */
    private static Fetched fetch(String url, Map<String, String> headers, int max) throws Exception {
        String current = url;
        for (int hop = 0; hop < 6; hop++) {
            if (WorkerDns.isWorkerUrl(current)) {
                // the Worker's /play link: encrypted DNS, then on to the origin it redirects to
                okhttp3.Request.Builder b = new okhttp3.Request.Builder().url(current);
                for (Map.Entry<String, String> h : headers.entrySet()) b.header(h.getKey(), h.getValue());
                okhttp3.OkHttpClient once = Http.workerClient().newBuilder()
                        .followRedirects(false).followSslRedirects(false).build();
                try (okhttp3.Response r = once.newCall(b.build()).execute()) {
                    int code = r.code();
                    if (code >= 300 && code < 400) {
                        String loc = r.header("Location");
                        if (loc == null) return null;
                        current = new URL(new URL(current), loc).toString();
                        continue;
                    }
                    if (code < 200 || code >= 300 || r.body() == null) return null;
                    String type = r.header("Content-Type", "").toLowerCase(Locale.ROOT);
                    try (InputStream in = r.body().byteStream()) {
                        byte[] buf = new byte[max];
                        int total = 0, n;
                        while (total < max && (n = in.read(buf, total, max - total)) != -1) total += n;
                        byte[] data = new byte[total];
                        System.arraycopy(buf, 0, data, 0, total);
                        return new Fetched(current, type, data);
                    }
                }
            }
            HttpURLConnection c = (HttpURLConnection) new URL(current).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(10000);
            c.setReadTimeout(12000);
            for (Map.Entry<String, String> h : headers.entrySet()) c.setRequestProperty(h.getKey(), h.getValue());
            int code = c.getResponseCode();
            if (code >= 300 && code < 400) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null) return null;
                current = new URL(new URL(current), loc).toString();
                continue;
            }
            if (code < 200 || code >= 300) {
                c.disconnect();
                return null;
            }
            String type = c.getContentType() == null ? "" : c.getContentType().toLowerCase(Locale.ROOT);
            byte[] data;
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[max];
                int total = 0, n;
                while (total < max && (n = in.read(buf, total, max - total)) != -1) total += n;
                data = new byte[total];
                System.arraycopy(buf, 0, data, 0, total);
            } finally {
                c.disconnect();
            }
            return new Fetched(current, type, data);
        }
        return null;
    }
}
