package com.zaa.player;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * "What did the server actually send?" from the first few hundred bytes of a response, without
 * trusting the link's extension or the Content-Type header (IPTV servers often get both wrong).
 *
 * The player uses it to stop early on a web page or JSON error sent with "200 OK" (an expired
 * link, a login, captcha or block page) instead of failing later with "no extractor could read
 * the stream", and to retry a DASH or Smooth Streaming manifest whose link has no .mpd / .ism.
 * Pure Java so it can be tested off-device.
 */
public final class StreamSniff {

    /** Nothing looked at yet. */
    public static final int NOT_SEEN = -1;
    /** Bytes we can't name: binary we don't know, or encrypted (AES-128) pieces. Never refused. */
    public static final int UNKNOWN = 0;
    public static final int HTML = 1;
    public static final int JSON = 2;
    /** An XML error document such as a CDN's {@code <Error><Code>AccessDenied}…. */
    public static final int ERROR_XML = 3;
    public static final int HLS = 4;
    public static final int DASH = 5;
    public static final int SMOOTH = 6;
    /** A media container the player has an extractor for (TS, MP4/fMP4, Matroska/WebM, Ogg…). */
    public static final int MEDIA = 7;
    /** Subtitles or other text the player asks for on purpose (WebVTT, TTML, plain XML). */
    public static final int TEXT = 8;
    /** "200 OK" with nothing in it: servers do this to players whose User-Agent they refuse. */
    public static final int EMPTY = 9;
    /** gzip-compressed bytes that nobody unpacked (the request asked for gzip itself). */
    public static final int GZIP = 10;

    /** How many bytes {@link #kind} needs to see to tell an MPD from other XML. */
    public static final int BYTES = 512;

    private StreamSniff() {}

    /** True for answers that are certainly not a stream: a web page, JSON, an XML error or nothing. */
    public static boolean isNotMedia(int kind) {
        return kind == HTML || kind == JSON || kind == ERROR_XML || kind == EMPTY;
    }

    /** "3C 21 44 4F" — the first bytes, for the log. */
    public static String hex(byte[] b, int n, int max) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < Math.min(Math.min(n, b.length), max); i++) {
            if (i > 0) s.append(' ');
            s.append(String.format(Locale.ROOT, "%02X", b[i] & 0xFF));
        }
        return s.toString();
    }

    public static String name(int kind) {
        switch (kind) {
            case NOT_SEEN: return "nothing yet";
            case HTML: return "a web page (HTML)";
            case JSON: return "JSON";
            case ERROR_XML: return "an XML error";
            case HLS: return "an HLS playlist";
            case DASH: return "a DASH manifest";
            case SMOOTH: return "a Smooth Streaming manifest";
            case MEDIA: return "video/audio";
            case TEXT: return "text";
            case EMPTY: return "an empty answer";
            case GZIP: return "gzip-compressed data";
            default: return "unrecognised bytes";
        }
    }

    public static int kind(byte[] b, int n) {
        n = Math.min(Math.min(n, b.length), BYTES);
        if (n <= 0) return EMPTY;
        if (bytes(b, n, 0, 0x1F, 0x8B)) return GZIP;

        // ---- binary containers first: their bytes can't be mistaken for text below
        if (ascii(b, n, 4, "ftyp") || ascii(b, n, 4, "moof") || ascii(b, n, 4, "styp")
                || ascii(b, n, 4, "sidx") || ascii(b, n, 4, "moov") || ascii(b, n, 4, "free")) return MEDIA;
        if (bytes(b, n, 0, 0x1A, 0x45, 0xDF, 0xA3)) return MEDIA;           // Matroska / WebM
        if (u(b, 0) == 0x47 && (n < 189 || u(b, 188) == 0x47)) return MEDIA; // MPEG-TS
        if (ascii(b, n, 0, "OggS") || ascii(b, n, 0, "fLaC") || ascii(b, n, 0, "RIFF")
                || ascii(b, n, 0, "FLV") || ascii(b, n, 0, "ID3")) return MEDIA;
        if (n >= 2 && u(b, 0) == 0xFF && (u(b, 1) & 0xE0) == 0xE0) return MEDIA; // MP3 / ADTS frame

        // ---- text: only judged when every byte looks like text, so binary keys and
        // encrypted pieces that happen to start with '{' or '<' are never refused
        if (!looksLikeText(b, n)) return UNKNOWN;
        String t = new String(b, 0, n, StandardCharsets.UTF_8);
        if (t.startsWith("\uFEFF")) t = t.substring(1);
        t = t.trim();
        String l = t.toLowerCase(Locale.ROOT);

        if (l.startsWith("#extm3u") || l.startsWith("#ext")) return HLS; // headerless HLS too
        if (l.startsWith("webvtt")) return TEXT;
        if (l.startsWith("<")) {
            String body = skipXmlPrologue(l);
            if (body.startsWith("<mpd")) return DASH;
            if (body.startsWith("<smoothstreamingmedia")) return SMOOTH;
            if (body.startsWith("<!doctype html") || body.startsWith("<html") || body.startsWith("<head")
                    || body.startsWith("<body") || body.startsWith("<meta") || body.startsWith("<title")
                    || body.startsWith("<script") || body.startsWith("<div")) return HTML;
            if (body.startsWith("<error")) return ERROR_XML;
            return TEXT; // other XML (TTML subtitles, an xlink…): the player asked for it, leave it
        }
        if (l.startsWith("{") || l.startsWith("[")) {
            // JSON: '{' or '[' followed by a quote, a bracket or the end
            String rest = l.substring(1).trim();
            if (rest.isEmpty() || rest.startsWith("\"") || rest.startsWith("{") || rest.startsWith("[")
                    || rest.startsWith("}") || rest.startsWith("]")) return JSON;
        }
        return TEXT;
    }

    /** Drops {@code <?xml …?>}, comments and a non-HTML doctype so the first real element shows. */
    private static String skipXmlPrologue(String l) {
        String s = l;
        for (int guard = 0; guard < 8; guard++) {
            s = s.trim();
            if (s.startsWith("<?")) {
                int e = s.indexOf("?>");
                if (e < 0) return s;
                s = s.substring(e + 2);
            } else if (s.startsWith("<!--")) {
                int e = s.indexOf("-->");
                if (e < 0) return s;
                s = s.substring(e + 3);
            } else if (s.startsWith("<!doctype") && !s.startsWith("<!doctype html")) {
                int e = s.indexOf('>');
                if (e < 0) return s;
                s = s.substring(e + 1);
            } else {
                return s;
            }
        }
        return s;
    }

    private static boolean looksLikeText(byte[] b, int n) {
        for (int i = 0; i < n; i++) {
            int c = b[i] & 0xFF;
            if (c >= 0x20 || c == '\n' || c == '\r' || c == '\t') continue;
            return false; // control byte: binary
        }
        return true;
    }

    private static int u(byte[] b, int i) {
        return b[i] & 0xFF;
    }

    private static boolean ascii(byte[] b, int n, int off, String s) {
        if (n < off + s.length()) return false;
        for (int i = 0; i < s.length(); i++) if (u(b, off + i) != s.charAt(i)) return false;
        return true;
    }

    private static boolean bytes(byte[] b, int n, int off, int... sig) {
        if (n < off + sig.length) return false;
        for (int i = 0; i < sig.length; i++) if (u(b, off + i) != sig[i]) return false;
        return true;
    }
}
