package com.zaa.player;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The text work behind casting to TVs, kept free of Android so it's unit-tested: rewriting HLS and
 * DASH manifests so every request goes through the phone's relay, and DLNA (UPnP) discovery
 * replies, device descriptions and control messages.
 */
final class CastProtocol {
    private CastProtocol() {}

    // ---------- relay addresses ----------

    /** base64url without padding (java.util.Base64 needs Android 8). */
    static String b64(String s) {
        byte[] in = s.getBytes(StandardCharsets.UTF_8);
        final String abc = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
        StringBuilder out = new StringBuilder((in.length * 4 + 2) / 3);
        for (int i = 0; i < in.length; i += 3) {
            int b = (in[i] & 0xff) << 16 | (i + 1 < in.length ? (in[i + 1] & 0xff) << 8 : 0)
                    | (i + 2 < in.length ? in[i + 2] & 0xff : 0);
            out.append(abc.charAt(b >> 18 & 63)).append(abc.charAt(b >> 12 & 63));
            if (i + 1 < in.length) out.append(abc.charAt(b >> 6 & 63));
            if (i + 2 < in.length) out.append(abc.charAt(b & 63));
        }
        return out.toString();
    }

    static String unb64(String s) {
        byte[] out = new byte[s.length() * 3 / 4];
        int n = 0, buf = 0, bits = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            int v = c >= 'A' && c <= 'Z' ? c - 'A' : c >= 'a' && c <= 'z' ? c - 'a' + 26
                    : c >= '0' && c <= '9' ? c - '0' + 52 : c == '-' || c == '+' ? 62 : c == '_' || c == '/' ? 63 : -1;
            if (v < 0) continue;
            buf = buf << 6 | v;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out[n++] = (byte) (buf >> bits & 0xff);
            }
        }
        return new String(out, 0, n, StandardCharsets.UTF_8);
    }

    /** The last path segment of a link ("…/live/index.m3u8?x=1" -> "index.m3u8"), for TVs that look at it. */
    static String fileName(String url) {
        String p = url;
        int q = p.indexOf('?');
        if (q >= 0) p = p.substring(0, q);
        int h = p.indexOf('#');
        if (h >= 0) p = p.substring(0, h);
        int s = p.lastIndexOf('/');
        String name = s >= 0 ? p.substring(s + 1) : p;
        name = name.replaceAll("[^A-Za-z0-9._-]", "");
        return name.isEmpty() ? "media" : name.length() > 60 ? name.substring(name.length() - 60) : name;
    }

    /** relayBase is "http://ip:port/r/session"; the target is an absolute link. */
    static String relayUrl(String relayBase, String absolute) {
        if (absolute.startsWith("data:")) return relayBase + "/d/" + b64(absolute) + "/key";
        return relayBase + "/u/" + b64(absolute) + "/" + fileName(absolute);
    }

    static String resolve(String base, String ref) {
        try {
            return URI.create(base).resolve(ref.trim().replace(" ", "%20")).toString();
        } catch (RuntimeException e) {
            return ref;
        }
    }

    // ---------- HLS ----------

    private static final Pattern URI_ATTR = Pattern.compile("URI=\"([^\"]*)\"");

    static boolean isHlsText(String text) {
        return text != null && text.replace("\uFEFF", "").trim().startsWith("#EXTM3U");
    }

    /**
     * Every link in an HLS playlist (variants, segments, keys, init sections, audio/subtitle
     * renditions) made absolute and sent through the relay. FairPlay ("skd:") keys are left alone.
     */
    static String rewriteHls(String playlist, String playlistUrl, String relayBase) {
        StringBuilder out = new StringBuilder(playlist.length() + 256);
        for (String raw : playlist.split("\r?\n", -1)) {
            String line = raw.trim();
            if (line.isEmpty()) {
                out.append('\n');
                continue;
            }
            if (line.startsWith("#")) {
                if (line.contains("URI=\"")) {
                    Matcher m = URI_ATTR.matcher(line);
                    StringBuffer sb = new StringBuffer();
                    while (m.find()) {
                        String uri = m.group(1);
                        String to = uri.isEmpty() || uri.startsWith("skd:") ? uri
                                : relayUrl(relayBase, uri.startsWith("data:") ? uri : resolve(playlistUrl, uri));
                        m.appendReplacement(sb, Matcher.quoteReplacement("URI=\"" + to + "\""));
                    }
                    m.appendTail(sb);
                    out.append(sb);
                } else {
                    out.append(line);
                }
            } else {
                out.append(relayUrl(relayBase, resolve(playlistUrl, line)));
            }
            out.append('\n');
        }
        return out.toString();
    }

    // ---------- DASH ----------

    private static final Pattern MPD_OPEN = Pattern.compile("<MPD\\b[^>]*>", Pattern.CASE_INSENSITIVE);

    static boolean isMpdText(String text) {
        return text != null && text.contains("<MPD");
    }

    /**
     * Relative segment addresses in a DASH manifest go through the relay: a top-level BaseURL
     * pointing at the manifest's folder on the relay ("/b/<folder>/…"). Absolute BaseURLs inside
     * the manifest are rewritten too.
     */
    static String rewriteMpd(String mpd, String mpdUrl, String relayBase) {
        String folder = mpdUrl.substring(0, mpdUrl.lastIndexOf('/') + 1);
        Matcher abs = Pattern.compile("<BaseURL([^>]*)>\\s*(https?://[^<\\s]+)\\s*</BaseURL>").matcher(mpd);
        StringBuffer sb = new StringBuffer();
        boolean hadBase = false;
        while (abs.find()) {
            hadBase = true;
            String to = relayBase + "/b/" + b64(abs.group(2)) + "/";
            abs.appendReplacement(sb, Matcher.quoteReplacement("<BaseURL" + abs.group(1) + ">" + to + "</BaseURL>"));
        }
        abs.appendTail(sb);
        String out = sb.toString();
        if (hadBase) return out;
        Matcher open = MPD_OPEN.matcher(out);
        if (!open.find()) return out;
        return out.substring(0, open.end()) + "<BaseURL>" + relayBase + "/b/" + b64(folder) + "/</BaseURL>"
                + out.substring(open.end());
    }

    // ---------- DLNA / UPnP ----------

    static final String SSDP_ADDRESS = "239.255.255.250";
    static final int SSDP_PORT = 1900;
    static final String AVTRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1";

    static String mSearch(String target) {
        return "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\n"
                + "ST: " + target + "\r\nUSER-AGENT: Android UPnP/1.1 abah2jer/1.0\r\n\r\n";
    }

    /** Headers of an SSDP reply (names upper-cased). */
    static Map<String, String> parseSsdp(String reply) {
        Map<String, String> h = new LinkedHashMap<>();
        for (String line : reply.split("\r?\n")) {
            int c = line.indexOf(':');
            if (c > 0) h.put(line.substring(0, c).trim().toUpperCase(Locale.ROOT), line.substring(c + 1).trim());
        }
        return h;
    }

    /** What a renderer's description says: its name and where to send AVTransport commands. */
    static final class Renderer {
        String name, controlUrl, location, udn;
    }

    private static String tag(String xml, String name) {
        Matcher m = Pattern.compile("<(?:\\w+:)?" + name + "\\b[^>]*>([^<]*)</(?:\\w+:)?" + name + ">",
                Pattern.CASE_INSENSITIVE).matcher(xml);
        return m.find() ? xmlUnescape(m.group(1).trim()) : null;
    }

    /** Parses a UPnP device description; null when it has no AVTransport service. */
    static Renderer parseDescription(String xml, String location) {
        Matcher svc = Pattern.compile("<(?:\\w+:)?service\\b[^>]*>(.*?)</(?:\\w+:)?service>",
                Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(xml);
        String control = null;
        while (svc.find()) {
            String block = svc.group(1);
            String type = tag(block, "serviceType");
            if (type != null && type.startsWith("urn:schemas-upnp-org:service:AVTransport:")) {
                control = tag(block, "controlURL");
                break;
            }
        }
        if (control == null) return null;
        String base = tag(xml, "URLBase");
        Renderer r = new Renderer();
        r.location = location;
        r.controlUrl = resolve(base != null && !base.isEmpty() ? base : location, control);
        String name = tag(xml, "friendlyName");
        r.name = name != null && !name.isEmpty() ? name : "TV";
        r.udn = tag(xml, "UDN");
        return r;
    }

    static String xmlEscape(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
                .replace("'", "&apos;");
    }

    static String xmlUnescape(String s) {
        return s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'")
                .replace("&amp;", "&");
    }

    /** DIDL-Lite metadata: some TVs refuse a link without it. */
    static String didl(String title, String url, String mime, boolean live) {
        String flags = live ? "DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
                : "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000";
        return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" "
                + "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">"
                + "<item id=\"1\" parentID=\"0\" restricted=\"1\"><dc:title>" + xmlEscape(title) + "</dc:title>"
                + "<upnp:class>object.item.videoItem</upnp:class>"
                + "<res protocolInfo=\"http-get:*:" + mime + ":" + flags + "\">" + xmlEscape(url) + "</res>"
                + "</item></DIDL-Lite>";
    }

    /** A SOAP envelope for an AVTransport action; args are name/value pairs, values escaped here. */
    static String soap(String action, String... args) {
        StringBuilder b = new StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>"
                + "<u:" + action + " xmlns:u=\"" + AVTRANSPORT + "\"><InstanceID>0</InstanceID>");
        for (int i = 0; i + 1 < args.length; i += 2) {
            b.append('<').append(args[i]).append('>').append(xmlEscape(args[i + 1]))
                    .append("</").append(args[i]).append('>');
        }
        return b.append("</u:").append(action).append("></s:Body></s:Envelope>").toString();
    }

    /** 3723000 ms -> "1:02:03" (UPnP REL_TIME). */
    static String hms(long ms) {
        long t = Math.max(0, ms / 1000);
        return String.format(Locale.US, "%d:%02d:%02d", t / 3600, (t / 60) % 60, t % 60);
    }

    /** "1:02:03" or "01:02:03.500" -> ms; -1 when unknown ("NOT_IMPLEMENTED", empty). */
    static long parseHms(String s) {
        if (s == null) return -1;
        Matcher m = Pattern.compile("^(\\d+):(\\d{1,2}):(\\d{1,2})(?:\\.(\\d+))?").matcher(s.trim());
        if (!m.find()) return -1;
        long ms = (Long.parseLong(m.group(1)) * 3600 + Long.parseLong(m.group(2)) * 60 + Long.parseLong(m.group(3))) * 1000;
        if (m.group(4) != null) {
            String f = (m.group(4) + "00").substring(0, 3);
            ms += Long.parseLong(f);
        }
        return ms;
    }

    /** A value from a SOAP reply, e.g. CurrentTransportState. */
    static String soapValue(String reply, String name) {
        return reply == null ? null : tag(reply, name);
    }

    /** The UPnP error a TV answered with, as text, or null. */
    static String soapError(String reply) {
        if (reply == null) return null;
        String code = tag(reply, "errorCode"), desc = tag(reply, "errorDescription");
        if (code == null && desc == null) return null;
        return (desc != null ? desc : "error") + (code != null ? " (" + code + ")" : "");
    }

    /** Distinct LOCATION addresses from a batch of SSDP replies, in arrival order. */
    static List<String> locations(List<String> replies) {
        List<String> out = new ArrayList<>();
        for (String r : replies) {
            String loc = parseSsdp(r).get("LOCATION");
            if (loc != null && !loc.isEmpty() && !out.contains(loc)) out.add(loc);
        }
        return out;
    }
}
