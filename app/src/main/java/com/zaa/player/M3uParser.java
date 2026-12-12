package com.zaa.player;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses M3U / M3U8 (extended) playlists, including the ways playlists attach
 * HTTP headers to a stream:
 * <ul>
 *   <li>EXTINF attributes: user-agent, http-user-agent, http-referrer, http-origin</li>
 *   <li>#EXTVLCOPT:http-user-agent= / http-referrer= / http-origin= / http-cookie=</li>
 *   <li>#EXTHTTP:{"User-Agent":"...","Referer":"...","Cookie":"..."}</li>
 *   <li>#KODIPROP:inputstream.adaptive.stream_headers=User-Agent=..&amp;Referer=..</li>
 *   <li>Kodi style URL suffix: http://host/stream.m3u8|User-Agent=..&amp;Referer=..</li>
 * </ul>
 * It also reads plain-text (.txt) lists: one link per line, or the common "TXT IPTV" style with
 * {@code Name,link} lines under {@code Group,#genre#} headings.
 */
public final class M3uParser {

    public static final String NO_GROUP = "Uncategorised";

    private static final Pattern ATTR = Pattern.compile("([A-Za-z0-9_-]+)=\"([^\"]*)\"");
    private static final Pattern JSON_PAIR =
            Pattern.compile("\"([^\"]+)\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");

    private M3uParser() {}

    /** A link line starts with "scheme://" (http, https, rtmp, udp, …), not just contains one somewhere. */
    private static final java.util.regex.Pattern LINK_START = java.util.regex.Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]*://");

    /** A TXT list's channel line: "Name,link" (the comma right before the link's "scheme://"). */
    private static final Pattern NAME_LINK = Pattern.compile("^(.*?)\\s*[,\uFF0C]\\s*([A-Za-z][A-Za-z0-9+.-]*://\\S.*)$");

    /** A TXT list's group heading: "Group,#genre#". */
    private static final Pattern GENRE = Pattern.compile("^(.*?)\\s*[,\uFF0C]\\s*#genre#\\s*$", Pattern.CASE_INSENSITIVE);

    /** In a TXT line, "link1#link2" lists backup sources: the "#" right before another "scheme://". */
    private static final Pattern NEXT_SOURCE = Pattern.compile("#(?=[A-Za-z][A-Za-z0-9+.-]*://)");

    /** The link of a TXT line: the first source, without a trailing "$label" ("http://x/a.m3u8$HD"). */
    static String txtLink(String s) {
        String u = NEXT_SOURCE.split(s.trim(), 2)[0].trim();
        int dollar = u.lastIndexOf('$');
        if (dollar > 0 && u.indexOf('/', dollar) < 0 && u.indexOf('|', dollar) < 0) u = u.substring(0, dollar).trim();
        return u;
    }

    /**
     * Does this text (the start of a file) look like a channel list? An #EXTM3U header, or mostly lines
     * that are links, "Name,link" or "Group,#genre#". A readme with a link or two in it doesn't count.
     */
    public static boolean looksLikeList(String text) {
        if (text == null) return false;
        String t = text.startsWith("\uFEFF") ? text.substring(1) : text;
        if (t.trim().startsWith("#EXTM3U")) return true;
        int lines = 0, links = 0, other = 0;
        for (String raw : t.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            if (++lines > 300) break;
            if (LINK_START.matcher(line).find() || NAME_LINK.matcher(line).matches()) links++;
            else if (!GENRE.matcher(line).matches()) other++;
        }
        return links > 0 && links >= other * 2;
    }

    public static List<Channel> parse(Reader reader) throws IOException {
        BufferedReader br = reader instanceof BufferedReader
                ? (BufferedReader) reader : new BufferedReader(reader, 64 * 1024);
        List<Channel> out = new ArrayList<>();

        String name = null, group = null, logo = null, tvgId = null, extGrp = null;
        int chno = 0;
        String streamId = null, listTag = null;
        Map<String, String> headers = new LinkedHashMap<>();
        boolean drm = false;
        String drmType = null, drmLicense = null, hlsKey = null;
        boolean first = true;
        String txtGroup = null; // the last "Group,#genre#" heading of a TXT list
        String line;
        while ((line = br.readLine()) != null) {
            if (first) {
                if (line.startsWith("\uFEFF")) line = line.substring(1); // byte-order mark
                first = false;
            }
            line = line.trim();
            if (line.isEmpty()) continue;

            if (line.startsWith("#")) {
                String upper = line.toUpperCase(Locale.ROOT);
                if (upper.startsWith("#EXTINF")) {
                    name = group = logo = tvgId = extGrp = null;
                    chno = 0;
                    streamId = listTag = null;
                    int colon = line.indexOf(':');
                    String body = colon >= 0 ? line.substring(colon + 1) : "";
                    int comma = findTitleComma(body);
                    String attrs = comma >= 0 ? body.substring(0, comma) : body;
                    String title = comma >= 0 ? body.substring(comma + 1).trim() : "";
                    String tvgName = null;
                    Matcher m = ATTR.matcher(attrs);
                    while (m.find()) {
                        String key = m.group(1).toLowerCase(Locale.ROOT);
                        String val = m.group(2).trim();
                        switch (key) {
                            case "group-title": group = val; break;
                            case "tvg-logo": logo = val; break;
                            case "tvg-id": tvgId = val; break;
                            case "tvg-chno":
                            case "channel-number":
                                try {
                                    chno = Integer.parseInt(val.trim());
                                } catch (NumberFormatException ignored) {
                                    chno = 0;
                                }
                                break;
                            case "tvg-name": tvgName = val; break;
                            case "x-stream": streamId = val; break;
                            case "x-list": listTag = val; break;
                            case "user-agent":
                            case "http-user-agent":
                            case "http-referrer":
                            case "http-referer":
                            case "http-origin":
                            case "http-cookie":
                                putHeader(headers, key, val);
                                break;
                            default: break;
                        }
                    }
                    name = !title.isEmpty() ? title : tvgName;
                } else if (upper.startsWith("#EXTGRP:")) {
                    extGrp = line.substring(8).trim();
                } else if (upper.startsWith("#EXTVLCOPT:")) {
                    String opt = line.substring(11).trim();
                    int eq = opt.indexOf('=');
                    if (eq > 0) {
                        String key = opt.substring(0, eq).trim().toLowerCase(Locale.ROOT);
                        if (key.startsWith("http-") && !key.equals("http-reconnect")) {
                            putHeader(headers, key, opt.substring(eq + 1).trim());
                        }
                    }
                } else if (upper.startsWith("#EXTHTTP:")) {
                    Matcher m = JSON_PAIR.matcher(line.substring(9));
                    while (m.find()) putHeader(headers, m.group(1), unescapeJson(m.group(2)));
                } else if (upper.startsWith("#EXT-X-KEY:")) {
                    // Key for the stream, written into the channel list itself
                    String attrs = line.substring(11).trim();
                    if (!attrs.toUpperCase(Locale.ROOT).contains("METHOD=NONE")) {
                        hlsKey = StreamKeys.normalizeKeyAttrs(attrs);
                    }
                } else if (upper.startsWith("#KODIPROP:")) {
                    String prop = line.substring(10).trim();
                    int eq = prop.indexOf('=');
                    if (eq > 0) {
                        String key = prop.substring(0, eq).trim().toLowerCase(Locale.ROOT);
                        if (key.endsWith(".stream_headers") || key.endsWith(".manifest_headers")
                                || key.endsWith(".common_headers")) {
                            parseQueryHeaders(prop.substring(eq + 1), headers);
                        } else if (key.endsWith(".license_type")) {
                            drm = true; // needs a DRM licence
                            drmType = normalizeDrm(prop.substring(eq + 1));
                        } else if (key.endsWith(".license_key")) {
                            drm = true;
                            drmLicense = prop.substring(eq + 1).trim();
                        } else if (key.endsWith(".drm_legacy") || key.endsWith(".drm")) {
                            drm = true;
                            // "com.widevine.alpha|https://licence.server/..."
                            String v = prop.substring(eq + 1).trim();
                            int bar = v.indexOf('|');
                            drmType = normalizeDrm(bar > 0 ? v.substring(0, bar) : v);
                            if (bar > 0) drmLicense = v.substring(bar + 1).trim();
                        }
                    }
                }
                continue;
            }

            // A stream URL line. Anything without "scheme://" isn't one (stray text, or a binary file such as a
            // zip read by mistake): skip it, keeping the #EXTINF details for the real link that follows.
            String url;
            if (LINK_START.matcher(line).find()) {
                url = line;
            } else {
                // a TXT list: "Group,#genre#" starts a group, "Name,link" is a channel; anything else is skipped
                Matcher genre = GENRE.matcher(line);
                if (genre.matches()) {
                    txtGroup = genre.group(1).trim();
                    if (txtGroup.isEmpty()) txtGroup = null;
                    continue;
                }
                Matcher nl = NAME_LINK.matcher(line);
                if (!nl.matches()) continue;
                if (!notEmpty(name)) name = nl.group(1).trim();
                url = txtLink(nl.group(2));
            }
            if (!notEmpty(group) && !notEmpty(extGrp) && txtGroup != null) group = txtGroup;
            int pipe = url.indexOf('|');
            if (pipe > 0) {
                String suffix = url.substring(pipe + 1);
                url = url.substring(0, pipe).trim();
                parseQueryHeaders(suffix, headers);
            }

            String g = notEmpty(group) ? group : (notEmpty(extGrp) ? extGrp : NO_GROUP);
            String n = notEmpty(name) ? name : url;
            out.add(new Channel(n, url, g, emptyToNull(logo), emptyToNull(tvgId), headers, drm,
                    drmType, emptyToNull(drmLicense), emptyToNull(hlsKey)));
            if (chno > 0) out.get(out.size() - 1).chno = chno;
            if (notEmpty(streamId)) out.get(out.size() - 1).streamId = streamId;
            if (notEmpty(listTag)) out.get(out.size() - 1).listTag = listTag;
            chno = 0;
            streamId = listTag = null;

            name = group = logo = tvgId = extGrp = null;
            headers = new LinkedHashMap<>();
            drm = false;
            drmType = drmLicense = hlsKey = null;
        }
        return out;
    }

    static String normalizeDrm(String v) {
        String l = v == null ? "" : v.trim().toLowerCase(Locale.ROOT);
        if (l.contains("widevine")) return "widevine";
        if (l.contains("playready")) return "playready";
        if (l.contains("clearkey") || l.contains("org.w3.clearkey")) return "clearkey";
        return l.isEmpty() ? null : l;
    }

    private static void putHeader(Map<String, String> headers, String rawKey, String value) {
        if (value == null || value.isEmpty()) return;
        String key = Channel.canonicalHeader(rawKey);
        if (key.isEmpty()) return;
        headers.put(key, value);
    }

    /** Parses "User-Agent=abc&amp;Referer=https%3A%2F%2Fx" style header lists. */
    static void parseQueryHeaders(String s, Map<String, String> headers) {
        for (String kv : s.split("&")) {
            int eq = kv.indexOf('=');
            if (eq <= 0) continue;
            putHeader(headers, kv.substring(0, eq), decode(kv.substring(eq + 1).trim()));
        }
    }

    private static String unescapeJson(String s) {
        if (s.indexOf('\\') < 0) return s;
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(++i);
                if (n == 'u' && i + 4 < s.length()) {
                    try {
                        b.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                        i += 4;
                        continue;
                    } catch (NumberFormatException ignored) {
                    }
                }
                b.append(n == 'n' ? '\n' : n == 't' ? '\t' : n);
            } else {
                b.append(c);
            }
        }
        return b.toString();
    }

    /** Index of the comma separating attributes from the title, ignoring commas inside quotes. */
    static int findTitleComma(String s) {
        boolean inQuotes = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"') inQuotes = !inQuotes;
            else if (c == ',' && !inQuotes) return i;
        }
        return -1;
    }

    private static String decode(String s) {
        if (s.indexOf('%') < 0) return s;
        try {
            return URLDecoder.decode(s.replace("+", "%2B"), "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private static boolean notEmpty(String s) {
        return s != null && !s.isEmpty();
    }

    private static String emptyToNull(String s) {
        return notEmpty(s) ? s : null;
    }
}
