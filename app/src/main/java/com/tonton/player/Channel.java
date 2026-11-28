package com.tonton.player;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** One playable channel. Immutable. */
public final class Channel {
    public static final String UA = "User-Agent";
    public static final String REFERER = "Referer";
    public static final String ORIGIN = "Origin";
    public static final String COOKIE = "Cookie";

    public final String name;
    public final String url;
    public final String group;
    public final String logo;
    public final String tvgId;
    /** Extra HTTP headers the stream needs (User-Agent, Referer, Origin, Cookie, ...). Never null. */
    public final Map<String, String> headers;

    public Channel(String name, String url, String group, String logo, String tvgId,
                   Map<String, String> headers) {
        this.name = name;
        this.url = url;
        this.group = group;
        this.logo = logo;
        this.tvgId = tvgId;
        this.headers = headers == null || headers.isEmpty()
                ? Collections.<String, String>emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(headers));
    }

    public String header(String name) {
        return headers.get(name);
    }

    /** Normalises header names so "user-agent", "http-user-agent", "referrer" etc. all match. */
    public static String canonicalHeader(String raw) {
        String k = raw.trim();
        String l = k.toLowerCase(Locale.ROOT);
        if (l.startsWith("http-")) l = l.substring(5);
        switch (l) {
            case "user-agent":
            case "useragent":
                return UA;
            case "referer":
            case "referrer":
                return REFERER;
            case "origin":
                return ORIGIN;
            case "cookie":
                return COOKIE;
            default:
                return k;
        }
    }
}
