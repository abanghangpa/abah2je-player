package com.zaa.player;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Map;

import org.junit.Test;

import java.util.List;

/** Xtream links, GitHub repo links, upstream hints and quality tiers. */
public class HelpersTest {

    @Test
    public void xtreamServerAndLinks() {
        assertEquals("http://srv.example:8080", Xtream.normalizeServer("srv.example:8080/player_api.php?x=1"));
        assertEquals("http://s:80/live/u/p/42.ts", Xtream.liveUrl("http://s:80/", "u", "p", "42", "ts"));
        assertArrayEquals(new String[]{"http://s:80", "me", "secret"},
                Xtream.fromGetPhpLink("http://s:80/get.php?username=me&password=secret&type=m3u_plus"));
        assertNull(Xtream.fromGetPhpLink("http://s/list.m3u"));
    }

    @Test
    public void githubRepoLinks() {
        RepoLists.Ref r = RepoLists.parse("https://github.com/abanghangpa/abah2je-player/tree/main/Live TV");
        assertNotNull(r);
        assertEquals("abanghangpa", r.owner);
        assertEquals("abah2je-player", r.repo);
        assertEquals("main", r.branch);
        assertEquals("Live TV", r.path);
        assertEquals("https://raw.githubusercontent.com/abanghangpa/abah2je-player/main/Live%20TV/a%2Bb.m3u",
                RepoLists.rawUrl(r, "main", "Live TV/a+b.m3u"));
        assertNotNull(RepoLists.parse("owner/repo.git"));
        assertNull(RepoLists.parse("not a repo"));
        assertTrue(RepoLists.isPlaylist("x/Y.M3U8"));
        assertEquals("Malaysia", RepoLists.label("LiveTV/Malaysia/LiveTV.m3u"));
        assertEquals("Sports", RepoLists.label("lists/sports.m3u"));
    }

    @Test
    public void updateVersionsCompare() {
        assertTrue(Updater.compare("v1.0.52", "1.0.51") > 0);
        assertTrue(Updater.compare("v1.0.9", "1.0.10") < 0);
        assertEquals(0, Updater.compare("v1.0.52", "1.0.52"));
        assertTrue(Updater.compare("v1.1.0", "1.0.99") > 0);
        assertTrue(Updater.compare("nightly", "1.0.1") < 0);
    }

    @Test
    public void upstreamHints() {
        assertEquals("https://x/list.txt", Upstreams.companionUrl("https://x/list.m3u?token=1"));
        Map<String, String> m = Upstreams.parse("Name: A\nURL: http://cdn/a.mpd|User-Agent=x\nSource: https://raw/up.m3u\n"
                + "Name: B\nURL: http://cdn/b.mpd\nSource: http://cdn/b.mpd\n");
        assertEquals("https://raw/up.m3u", m.get("http://cdn/a.mpd"));
        assertNull(m.get("http://cdn/b.mpd")); // a channel isn't its own upstream
    }

    @Test
    public void repoListNames() {
        assertEquals("111 TV 720p", RepoLists.tidyName("111_tv_720p_940290f4"));
        assertEquals("12 TV Parma 540p Not 247", RepoLists.tidyName("12_tv_parma_540p_not_247_5a29cf5b"));
        assertEquals("Malaysia", RepoLists.tidyName("Malaysia"));
        assertEquals("Sports", RepoLists.tidyName("sports"));
        assertEquals("Deadbeef", RepoLists.tidyName("deadbeef")); // no digit: not a hash
        assertEquals("Malaysia", RepoLists.label("LiveTV/Malaysia/LiveTV.m3u"));
        assertEquals("111 TV 720p", RepoLists.label("BugsfreeStreams/111_tv_720p_940290f4.m3u8"));
        assertEquals("BugsfreeStreams", RepoLists.folderLabel("BugsfreeStreams/111_tv_720p_940290f4.m3u8"));
        assertEquals("Streams", RepoLists.folderLabel("one.m3u8"));
        assertEquals("Russia (StreamsTV-RU)", RepoLists.folderLabel("BugsfreeStreams/StreamsTV-RU/1_1.m3u8"));
        assertEquals("Malaysia", RepoLists.countryOf("StreamsTV-MY"));
        assertEquals(null, RepoLists.countryOf("StreamsTV"));
        assertEquals(null, RepoLists.countryOf("Live-TV"));
        assertEquals("StreamsTV-MXD", RepoLists.folderDisplay("StreamsTV-MXD"));
        assertEquals("1-1", RepoLists.tidyName("1_1"));
        assertEquals("BEIN SPORTS", RepoLists.distinctLabel("SpecialLinks/BEIN_SPORTS/Unknown/SpecialLinks.m3u", 1));
        assertEquals("CHILE", RepoLists.distinctLabel("SpecialLinks/CHILE/Unknown/SpecialLinks.m3u", 1));
        assertEquals("CHILE", RepoLists.distinctLabel("SpecialLinks/CHILE/Unknown/SpecialLinks.m3u", 2)); // file-name folder skipped
        assertEquals("Movies / Action", RepoLists.distinctLabel("Movies/Action/Unknown/list.m3u", 2));
        assertEquals("CHILE", RepoLists.folderTitle("SpecialLinks/CHILE/Unknown", 1));
        assertEquals("Russia (StreamsTV-RU)", RepoLists.folderTitle("BugsfreeStreams/StreamsTV-RU", 1));
        assertEquals("SpecialLinks", RepoLists.topFolder("SpecialLinks/CHILE/Unknown/SpecialLinks.m3u"));
        assertEquals("Russia 1-1", RepoLists.streamName("BugsfreeStreams/StreamsTV-RU/1_1.m3u8"));
        assertEquals("111 TV 720p", RepoLists.streamName("BugsfreeStreams/111_tv_720p_940290f4.m3u8"));
    }

    /** Layouts of other public repos, so a change made for one can't quietly break another. */
    @Test
    public void otherRepoLayouts() {
        // iptv-org style: one list per country code, sometimes with a provider after "_"
        assertEquals("Malaysia", RepoLists.label("streams/my.m3u"));
        assertEquals("United States · Pluto", RepoLists.label("streams/us_pluto.m3u"));
        assertEquals("United Kingdom", RepoLists.label("streams/uk.m3u"));
        assertEquals("HD", RepoLists.label("lists/hd.m3u")); // not a country
        // Free-TV style: one generated playlist at the top, named .m3u8 but a real playlist
        assertEquals("Playlist", RepoLists.label("playlist.m3u8"));
        assertTrue(Channel.isGeoBlockedName("France 2 \u24BC"));
        assertTrue(Channel.isGeoBlockedName("Some TV (GeoIP)"));
        // a folder only *may* be one-stream-per-file; the app confirms by opening two files
        List<String> many = new java.util.ArrayList<>();
        for (int i = 0; i < 25; i++) many.add("playlists/country_" + i + ".m3u8");
        assertTrue(RepoLists.maybeStreamFolder(many));
        assertTrue(!RepoLists.maybeStreamFolder(many.subList(0, 10)));
        // LiveTVCollector style (see repoListNames for more)
        assertEquals("Malaysia", RepoLists.label("LiveTV/Malaysia/LiveTV.m3u"));
    }

        @Test
    public void geoBlockedNames() {
        assertTrue(Channel.isGeoBlockedName("51 Radio TV 480p Geoblocked"));
        assertTrue(Channel.isGeoBlockedName("ABC News [Geo-blocked]"));
        assertTrue(Channel.isGeoBlockedName("RTP 1 (Geo Restricted)"));
        assertTrue(!Channel.isGeoBlockedName("Geography Channel"));
        assertTrue(!Channel.isGeoBlockedName("24 News HD"));
    }

        @Test
    public void hlsStreamFiles() {
        assertTrue(RepoLists.isHlsStream("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000\nlow/index.m3u8\n"));
        assertTrue(RepoLists.isHlsStream("#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6.0,\nseg1.ts\n"));
        assertTrue(!RepoLists.isHlsStream("#EXTM3U\n#EXTINF:-1 group-title=\"News\",A\nhttp://a/b.m3u8\n"));
    }

        @Test
    public void pastedPlaylistLinks() {
        assertTrue(RepoLists.isRepoPage("https://github.com/bugsfreeweb/LiveTVCollector"));
        assertTrue(RepoLists.isRepoPage("github.com/o/r/tree/main/LiveTV"));
        assertTrue(!RepoLists.isRepoPage("https://github.com/o/r/blob/main/list.m3u"));
        assertTrue(RepoLists.isPlaylistLink("https://github.com/o/r/blob/main/Live/list.m3u8"));
        assertTrue(RepoLists.isPlaylistLink("https://raw.githubusercontent.com/o/r/main/a.m3u8"));
        assertTrue(RepoLists.isPlaylistLink("http://example.com/tv.m3u?token=1"));
        assertTrue(!RepoLists.isPlaylistLink("http://example.com/live/stream.m3u8"));
        assertEquals("https://raw.githubusercontent.com/o/r/main/Live/list.m3u8",
                RepoLists.directFileUrl("https://github.com/o/r/blob/main/Live/list.m3u8"));
        assertEquals("http://x/y.m3u", RepoLists.directFileUrl("http://x/y.m3u"));
    }

        @Test
    public void qualityTiers() {
        assertEquals(Quality.UHD, Quality.fromHeight(2160));
        assertEquals(Quality.FHD, Quality.fromHeight(1080));
        assertEquals(Quality.HD, Quality.fromHeight(720));
        assertEquals(Quality.SD, Quality.fromHeight(480));
        assertNull(Quality.fromHeight(0));
        assertEquals(Quality.FHD, Quality.fromName("TV3 FHD"));
        assertEquals("4K", Quality.badge(Quality.UHD));
    }

    @Test
    public void managedPlaylistParts() throws Exception {
        assertEquals(23, ChannelLoader.partCount("#EXTM3U x-abah2jer-parts=\"23\"\n#EXTINF:-1,A\nhttp://a\n"));
        assertEquals(1, ChannelLoader.partCount("#EXTM3U\n#EXTINF:-1,A\nhttp://a\n"));
        assertEquals(1, ChannelLoader.partCount("#EXTINF:-1 x-abah2jer-parts=\"5\",A\nhttp://a\n"));
        assertEquals(1, ChannelLoader.partCount("#EXTM3U x-abah2jer-parts=\"0\""));
        assertEquals("https://w/playlist?code=c&device=d&part=2", ChannelLoader.withPart("https://w/playlist?code=c&device=d", 2));
        assertEquals("https://w/p.m3u?part=0", ChannelLoader.withPart("https://w/p.m3u", 0));
        List<Channel> list = M3uParser.parse(new java.io.StringReader(
                "#EXTM3U x-abah2jer-parts=\"2\"\n#EXTINF:-1 group-title=\"G\",A\nhttp://a/1.m3u8\n"));
        assertEquals(1, list.size());
    }

    @Test
    public void textFilesWorthLookingInside() {
        java.util.Set<String> all = new java.util.HashSet<>(java.util.Arrays.asList(
                "README.txt", "lists/TV3.m3u", "lists/TV3.txt", "lists/china.txt", "requirements.txt", "LICENSE.txt"));
        assertTrue(RepoLists.isTextCandidate("lists/china.txt", all));
        assertFalse("readme", RepoLists.isTextCandidate("README.txt", all));
        assertFalse("python", RepoLists.isTextCandidate("requirements.txt", all));
        assertFalse("licence", RepoLists.isTextCandidate("LICENSE.txt", all));
        assertFalse("hints file beside a playlist", RepoLists.isTextCandidate("lists/TV3.txt", all));
        assertFalse(RepoLists.isTextCandidate("lists/TV3.m3u", all));
        assertEquals("China", RepoLists.label("lists/china.txt"));

        assertTrue(RepoLists.isTextLink("https://raw.githubusercontent.com/o/r/main/tv.txt"));
        assertTrue(RepoLists.isTextLink("http://site.test/live.TXT?x=1"));
        assertFalse(RepoLists.isTextLink("http://site.test/live.m3u8"));
    }

    @Test
    public void githubAccountLinks() {
        assertEquals("Jstore7", RepoLists.accountOf("https://github.com/Jstore7/"));
        assertEquals("Jstore7", RepoLists.accountOf("github.com/Jstore7"));
        assertEquals("Jstore7", RepoLists.accountOf("https://www.github.com/Jstore7?tab=repositories"));
        assertEquals("some-org", RepoLists.accountOf("https://github.com/orgs/some-org/repositories"));
        assertNull("a repo, not an account", RepoLists.accountOf("https://github.com/Jstore7/iptv"));
        assertNull(RepoLists.accountOf("https://github.com/features"));
        assertNull(RepoLists.accountOf("https://github.com/"));
        assertNull(RepoLists.accountOf("https://example.com/Jstore7"));
        assertFalse(RepoLists.isRepoPage("https://github.com/Jstore7/"));
        assertFalse("an account isn't crawled as a web folder", WebFolders.isFolderLink("https://github.com/Jstore7/"));

        String html = "<a href=\"/Jstore7/tv-list\" itemprop=\"name codeRepository\" >tv-list</a>"
                + "<a href=\"/Jstore7/other.repo\" itemprop=\"name codeRepository\">x</a>"
                + "<a href=\"/Jstore7/tv-list/stargazers\">1</a><a href=\"/someone/else\" itemprop=\"name codeRepository\">";
        assertEquals(java.util.Arrays.asList("tv-list", "other.repo"), RepoLists.reposInAccountPage("Jstore7", html));
    }
}
