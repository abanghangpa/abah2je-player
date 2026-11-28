package com.tonton.player;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Parses M3U / M3U8 (extended) IPTV playlists. */
public final class M3uParser {

    public static final String NO_GROUP = "Uncategorised";

    private static final Pattern ATTR = Pattern.compile("([A-Za-z0-9_-]+)=\"([^\"]*)\"");

    private M3uParser() {}

    public static List<Channel> parse(Reader reader) throws IOException {
        BufferedReader br = reader instanceof BufferedReader
                ? (BufferedReader) reader : new BufferedReader(reader, 64 * 1024);
        List<Channel> out = new ArrayList<>();

        String name = null, group = null, logo = null, tvgId = null, ua = null, ref = null, extGrp = null;
        boolean first = true;
        String line;
        while ((line = br.readLine()) != null) {
            if (first) {
                if (line.startsWith("﻿")) line = line.substring(1);
                first = false;
            }
            line = line.trim();
            if (line.isEmpty()) continue;

            if (line.startsWith("#")) {
                String upper = line.toUpperCase(Locale.ROOT);
                if (upper.startsWith("#EXTINF")) {
                    // new entry: forget anything left from a broken previous entry
                    name = group = logo = tvgId = ua = ref = extGrp = null;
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
                            case "tvg-name": tvgName = val; break;
                            case "user-agent":
                            case "http-user-agent": ua = val; break;
                            case "http-referrer":
                            case "http-referer": ref = val; break;
                            default: break;
                        }
                    }
                    name = !title.isEmpty() ? title : tvgName;
                } else if (upper.startsWith("#EXTGRP:")) {
                    extGrp = line.substring(8).trim();
                } else if (upper.startsWith("#EXTVLCOPT:")) {
                    String opt = line.substring(11).trim();
                    String lower = opt.toLowerCase(Locale.ROOT);
                    if (lower.startsWith("http-user-agent=")) ua = opt.substring(16).trim();
                    else if (lower.startsWith("http-referrer=")) ref = opt.substring(14).trim();
                    else if (lower.startsWith("http-referer=")) ref = opt.substring(13).trim();
                }
                continue;
            }

            // A stream URL line
            String url = line;
            String lineUa = null, lineRef = null;
            int pipe = url.indexOf('|');
            if (pipe > 0) {
                String headers = url.substring(pipe + 1);
                url = url.substring(0, pipe).trim();
                for (String kv : headers.split("&")) {
                    int eq = kv.indexOf('=');
                    if (eq <= 0) continue;
                    String k = kv.substring(0, eq).trim().toLowerCase(Locale.ROOT);
                    String v = decode(kv.substring(eq + 1).trim());
                    if (k.equals("user-agent")) lineUa = v;
                    else if (k.equals("referer") || k.equals("referrer")) lineRef = v;
                }
            }

            String g = notEmpty(group) ? group : (notEmpty(extGrp) ? extGrp : NO_GROUP);
            String n = notEmpty(name) ? name : url;
            out.add(new Channel(n, url, g, emptyToNull(logo), emptyToNull(tvgId),
                    lineUa != null ? lineUa : ua, lineRef != null ? lineRef : ref));

            name = group = logo = tvgId = ua = ref = extGrp = null;
        }
        return out;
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
