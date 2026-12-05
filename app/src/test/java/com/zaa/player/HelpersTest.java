package com.zaa.player;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Map;

import org.junit.Test;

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
        assertEquals("sports", RepoLists.label("lists/sports.m3u"));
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
}
