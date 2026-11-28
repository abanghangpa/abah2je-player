package com.tonton.player;

/** One playable channel. Immutable. */
public final class Channel {
    public final String name;
    public final String url;
    public final String group;
    public final String logo;
    public final String tvgId;
    public final String userAgent;
    public final String referrer;

    public Channel(String name, String url, String group, String logo,
                   String tvgId, String userAgent, String referrer) {
        this.name = name;
        this.url = url;
        this.group = group;
        this.logo = logo;
        this.tvgId = tvgId;
        this.userAgent = userAgent;
        this.referrer = referrer;
    }
}
