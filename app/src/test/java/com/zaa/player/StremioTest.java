package com.zaa.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.util.Collections;
import java.util.List;

public class StremioTest {

    private static final String BASE = "https://aiostreams.elfhosted.com/stremio/0b1c-uuid/secret";

    private static Channel item() {
        return new Channel("Dune (2021)", Stremio.streamRef(BASE, "movie", "tt1160419"), "Movies", "p.jpg", null,
                Collections.<String, String>emptyMap());
    }

    @Test
    public void recognisesAddonLinks() {
        String want = BASE + "/manifest.json";
        assertEquals(want, Stremio.manifestLink(" " + want + " "));
        assertEquals(want, Stremio.manifestLink(want.replace("https://", "stremio://")));
        assertEquals(want, Stremio.manifestLink(BASE + "/configure"));
        assertEquals(want, Stremio.manifestLink(want.substring("https://".length())));
        String open = "https://aiostreams.elfhosted.com/stremio/manifest.json";
        assertEquals(open, Stremio.manifestLink("https://aiostreams.elfhosted.com"));
        assertEquals(open, Stremio.manifestLink("https://aiostreams.elfhosted.com/"));
        assertEquals(open, Stremio.manifestLink(Stremio.AIOSTREAMS_SETUP));
        assertNull(Stremio.manifestLink("https://example.com/list.m3u"));
        assertNull(Stremio.manifestLink("https://github.com/owner/repo"));
        assertNull(Stremio.manifestLink("aiostreams movie"));
        assertNull(Stremio.manifestLink(""));
        assertEquals(BASE, Stremio.baseOf(want));
    }

    @Test
    public void refsEncodeEpisodeIdsAndAreNeverProbed() {
        String ref = Stremio.streamRef(BASE, "series", "tt0903747:1:2");
        assertEquals("stremio+" + BASE + "/stream/series/tt0903747%3A1%3A2.json", ref);
        assertTrue(Stremio.isRef(ref));
        assertFalse(Stremio.isRef(BASE));
        assertEquals(StreamProbe.ONLINE, StreamProbe.check(ref, Collections.<String, String>emptyMap()));
    }

    @Test
    public void readsManifest() throws Exception {
        Stremio.Addon a = Stremio.parseManifest(new JSONObject("{\"id\":\"x\",\"name\":\"AIO\","
                + "\"resources\":[\"catalog\",{\"name\":\"stream\",\"types\":[\"movie\"],\"idPrefixes\":[\"tt\"]}],"
                + "\"catalogs\":["
                + "{\"type\":\"movie\",\"id\":\"top\",\"name\":\"Popular\",\"extra\":[{\"name\":\"search\"},{\"name\":\"skip\"},"
                + "{\"name\":\"genre\",\"options\":[\"Drama\"]}]},"
                + "{\"type\":\"movie\",\"id\":\"find\",\"extra\":[{\"name\":\"search\",\"isRequired\":true}]},"
                + "{\"type\":\"movie\",\"id\":\"year\",\"extra\":[{\"name\":\"genre\",\"isRequired\":true,\"options\":[\"2024\"]}]},"
                + "{\"type\":\"movie\",\"id\":\"odd\",\"extra\":[{\"name\":\"videoIds\",\"isRequired\":true}]}]}"), BASE);
        assertTrue(a.streams);
        assertFalse(a.meta);
        assertFalse(a.needsSetup);
        assertEquals(3, a.catalogs.size()); // the one needing something unknown is left out
        Stremio.Catalog top = a.catalogs.get(0), find = a.catalogs.get(1), year = a.catalogs.get(2);
        assertTrue(top.browse && top.search && top.skip);
        assertTrue(find.search && !find.browse);
        assertTrue(year.browse && year.genreRequired && !year.search);
        assertEquals(BASE + "/catalog/movie/top.json", Stremio.catalogUrl(top, null, null, 0));
        assertEquals(BASE + "/catalog/movie/top/genre=Drama&skip=100.json", Stremio.catalogUrl(top, "Drama", null, 100));
        assertEquals(BASE + "/catalog/movie/top/search=the%20matrix.json", Stremio.catalogUrl(top, null, "the matrix", 0));
        assertEquals(BASE + "/catalog/movie/year/genre=2024.json", Stremio.catalogUrl(year, null, null, 0));
    }

    @Test
    public void publicManifestNeedsSetup() throws Exception {
        // what https://aiostreams.elfhosted.com/stremio/manifest.json answers without an account
        Stremio.Addon a = Stremio.parseManifest(new JSONObject("{\"name\":\"AIOStreams | ElfHosted\","
                + "\"id\":\"com.aiostreams.viren070\",\"catalogs\":[],\"resources\":[],\"types\":[],"
                + "\"behaviorHints\":{\"configurable\":true,\"configurationRequired\":true}}"), BASE);
        assertTrue(a.needsSetup);
        assertFalse(a.streams);
    }

    @Test
    public void readsItemsAndEpisodes() throws Exception {
        List<Stremio.Item> items = Stremio.parseItems(new JSONObject("{\"metas\":[{\"id\":\"tt1\",\"type\":\"movie\","
                + "\"name\":\"Dune\",\"releaseInfo\":null,\"year\":\"2021\",\"behaviorHints\":{\"defaultVideoId\":null}},"
                + "{\"type\":\"movie\",\"name\":\"no id\"}]}"));
        assertEquals(1, items.size());
        assertEquals("Dune (2021)", items.get(0).title());
        assertEquals("tt1", items.get(0).videoId);
        assertEquals("", items.get(0).about + items.get(0).facts); // none sent: nothing shown
        Stremio.Item full = Stremio.parseItems(new JSONObject("{\"metas\":[{\"id\":\"tt2\",\"type\":\"movie\","
                + "\"name\":\"Heat\",\"description\":\" A thief and a detective. \",\"imdbRating\":\"8.3\","
                + "\"runtime\":\"170 min\",\"genre\":[\"Action\",\"Crime\",\"Drama\",\"Thriller\"]}]}")).get(0);
        assertEquals("A thief and a detective.", full.about);
        assertEquals("★ 8.3 · 170 min · Action, Crime, Drama", full.facts);

        List<Stremio.Video> v = Stremio.parseVideos(new JSONObject("{\"meta\":{\"videos\":["
                + "{\"id\":\"s:0:1\",\"season\":0,\"episode\":1,\"name\":\"Special\"},"
                + "{\"id\":\"s:2:1\",\"season\":2,\"number\":1,\"name\":\"C\"},"
                + "{\"id\":\"s:1:2\",\"season\":1,\"episode\":2,\"title\":\"B\"},"
                + "{\"id\":\"s:1:1\",\"season\":1,\"episode\":1,\"title\":\"A\"}]}}"));
        StringBuilder ids = new StringBuilder();
        for (Stremio.Video x : v) ids.append(x.id).append(' ');
        assertEquals("s:1:1 s:1:2 s:2:1 s:0:1 ", ids.toString());
        String name = Stremio.episodeName("Dark", v.get(1));
        assertEquals("Dark S01E02 · B", name);
        assertEquals("dark", IntroSkip.showKey(name)); // so skip-intro and next-episode work
        assertTrue(Stremio.parseVideos(new JSONObject("{\"meta\":null}")).isEmpty());
    }

    @Test
    public void readsLinksInOrderWithHeaders() throws Exception {
        Stremio.Links l = Stremio.parseLinks(new JSONObject("{\"streams\":["
                + "{\"name\":\"[TB] 4K\",\"description\":\"Dune.mkv\\n24 GB\",\"url\":\"https://h/1.mkv\","
                + "\"behaviorHints\":{\"proxyHeaders\":{\"request\":{\"user-agent\":\"X\",\"Referer\":\"https://r/\"}}}},"
                + "{\"name\":\"torrent\",\"infoHash\":\"0123456789abcdef0123456789abcdef01234567\"},"
                + "{\"name\":\"same\",\"url\":\"https://h/1.mkv\"},"
                + "{\"name\":\"yt\",\"ytId\":\"dQw4w9WgXcQ\"},"
                + "{\"url\":\"https://h/2.mp4\"}]}"), item(), false);
        assertEquals(3, l.playable.size());
        assertEquals(1, l.torrents);
        Channel first = l.playable.get(0);
        assertEquals("Dune (2021)", first.name);
        assertEquals("[TB] 4K · Dune.mkv · 24 GB", first.group);
        assertEquals("X", first.header(Channel.UA));
        assertEquals("https://r/", first.header(Channel.REFERER));
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", l.playable.get(1).url);
        assertEquals("https://h/2.mp4", l.playable.get(2).url);
    }

    @Test
    public void torrentsComeAfterDirectLinks() throws Exception {
        String hash = "0123456789abcdef0123456789abcdef01234567";
        Stremio.Links l = Stremio.parseLinks(new JSONObject("{\"streams\":["
                + "{\"name\":\"4K\",\"infoHash\":\"" + hash + "\",\"fileIdx\":2,\"sources\":[\"tracker:udp://t:1/a\","
                + "\"dht:" + hash + "\"],\"behaviorHints\":{\"filename\":\"A & B.mkv\",\"videoSize\":5000000000}},"
                + "{\"name\":\"bad\",\"infoHash\":\"abc\"},"
                + "{\"name\":\"again\",\"infoHash\":\"" + hash.toUpperCase() + "\",\"fileIdx\":2},"
                + "{\"url\":\"https://h/2.mp4\"}]}"), item(), true);
        assertEquals(2, l.playable.size());
        assertEquals(0, l.torrents);
        assertEquals("https://h/2.mp4", l.playable.get(0).url);
        assertEquals("Torrent · 4K", l.playable.get(1).group);
        TorrentLink t = TorrentLink.parse(l.playable.get(1).url);
        assertEquals(hash, t.hash);
        assertEquals(2, t.file);
        assertEquals(5000000000L, t.size);
        assertEquals("A & B.mkv", t.fileName);
        assertEquals("Dune (2021)", t.title);
        assertEquals(Collections.singletonList("udp://t:1/a"), t.trackers);
        assertEquals("magnet:?…", AppLog.safe(l.playable.get(1).url)); // what's watched stays out of the log
    }

    @Test
    public void commonTrackersWhenNoneAreNamed() throws Exception {
        Stremio.Links l = Stremio.parseLinks(new JSONObject("{\"streams\":[{\"name\":\"1080p\","
                + "\"infoHash\":\"0123456789abcdef0123456789abcdef01234567\"}]}"), item(), true);
        assertEquals(java.util.Arrays.asList(TorrentLink.COMMON_TRACKERS),
                TorrentLink.parse(l.playable.get(0).url).trackers);
    }

    @Test
    public void featuredComesBeforePopular() throws Exception {
        StringBuilder m = new StringBuilder("{\"id\":\"c\",\"name\":\"Cinemeta\",\"catalogs\":[");
        for (String id : new String[]{"top", "year", "imdbRating"})
            for (String type : new String[]{"movie", "series"})
                m.append(m.toString().endsWith("[") ? "" : ",").append("{\"type\":\"" + type + "\",\"id\":\"" + id + "\",\"name\":\"n\"}");
        StringBuilder order = new StringBuilder();
        for (Stremio.Catalog c : Stremio.featuredFirst(Stremio.parseManifest(new JSONObject(m + "]}"), "https://c").catalogs))
            order.append(c.id).append('/').append(c.type).append(' ');
        assertEquals("imdbRating/movie imdbRating/series top/movie top/series ", order.toString());
    }

    @Test
    public void addonErrorsAreShown() throws Exception {
        Stremio.Links l = Stremio.parseLinks(new JSONObject("{\"streams\":[{\"name\":\"[X] AIOStreams\","
                + "\"description\":\"Invalid API key\",\"externalUrl\":\"https://x/\"}]}"), item(), true);
        assertTrue(l.playable.isEmpty());
        assertEquals("[X] AIOStreams · Invalid API key", l.message);
        assertTrue(Stremio.parseLinks(new JSONObject("{}"), item(), true).playable.isEmpty());
    }

    @Test
    public void addonLoginsStayOutOfTheLog() {
        String uuid = "0b1c2d3e-0000-4000-8000-123456789abc", pw = "eyJpIjoiQUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVoi";
        String safe = AppLog.safe("https://aiostreams.elfhosted.com/stremio/" + uuid + "/" + pw + "/stream/movie/tt1.json");
        assertEquals("https://aiostreams.elfhosted.com/stremio/***/***/stream/movie/tt1.json", safe);
        assertEquals("https://a-very-long-host-name-with-many-parts.example.com/live.m3u8",
                AppLog.safe("https://a-very-long-host-name-with-many-parts.example.com/live.m3u8"));
    }

    @Test
    public void readsPreloadedManifest() {
        assertEquals(BASE + "/manifest.json", Managed.parseTheatre("{\"manifest\":\"" + BASE + "/manifest.json\"}"));
        assertNull(Managed.parseTheatre("{\"manifest\":\"\"}"));
        assertNull(Managed.parseTheatre("Not found"));
    }

    @Test
    public void finishedNearTheEnd() {
        assertFalse(TheatreStore.isFinished(0, 0));
        assertFalse(TheatreStore.isFinished(50, 100));
        assertTrue(TheatreStore.isFinished(96, 100));
    }
}
