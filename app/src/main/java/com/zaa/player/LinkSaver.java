package com.zaa.player;

import android.content.Context;

import java.util.List;
import java.util.Map;

/**
 * Saves a link that was played on its own (pasted into search) into a playlist: YouTube links go to
 * the YouTube folder, anything else to a "Saved links" playlist (kept as M3U text, headers included).
 * Optionally marks it as a favourite once the playlist has loaded and the row has its final name.
 */
final class LinkSaver {
    /** Set when a playlist changed outside the main screen (e.g. from the player); it reloads on return. */
    private static volatile boolean changed;

    private LinkSaver() {}

    static boolean takeChanged() {
        boolean c = changed;
        changed = false;
        return c;
    }

    /** "url|Header=value&…" for a channel that carries request headers, so they survive saving. */
    static String linkOf(Channel c) {
        Map<String, String> h = c.headers;
        if (h == null || h.isEmpty()) return c.url;
        StringBuilder b = new StringBuilder(c.url).append('|');
        boolean first = true;
        for (Map.Entry<String, String> e : h.entrySet()) {
            if (!first) b.append('&');
            b.append(e.getKey()).append('=').append(e.getValue());
            first = false;
        }
        return b.toString();
    }

    /** Adds the link; returns the playlist's name. {@code favourite}: star it once it has loaded. */
    static String save(Context c, String link, String name, boolean favourite) {
        String plain = link.split("\\|")[0].trim();
        String saved;
        if (YouTube.isYouTube(plain)) {
            Source yt = Store.youTubeSource(c);
            if (yt == null) {
                yt = new Source();
                yt.type = Source.TYPE_URL;
                yt.name = "YouTube";
                yt.url = plain;
            } else {
                List<String> links = YouTube.links(yt.url);
                if (!links.contains(plain)) links.add(plain);
                yt.url = android.text.TextUtils.join("\n", links);
            }
            Store.saveSource(c, yt);
            Store.cacheFile(c, yt.id).delete();
            saved = yt.name;
        } else {
            Source s = Store.savedLinksSource(c);
            if (s == null) {
                s = new Source();
                s.type = Source.TYPE_LINKS;
                s.name = "Saved links";
                s.url = "#EXTM3U\n";
            }
            if (!s.url.contains("\n" + link + "\n")) {
                String title = name == null || name.trim().isEmpty() ? "Link" : name.trim().replace('\n', ' ');
                s.url = s.url + "#EXTINF:-1 group-title=\"Saved links\"," + title + "\n" + link + "\n";
            }
            Store.saveSource(c, s);
            Store.cacheFile(c, s.id).delete();
            saved = s.name;
        }
        if (favourite) Store.setPendingFavourite(c, plain);
        changed = true;
        AppLog.i("link", "saved a link to " + saved + (favourite ? " (favourite)" : ""));
        return saved;
    }
}
