package com.zaa.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.StringReader;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.After;
import org.junit.Test;

public class DedupeTest {

    @After
    public void reset() {
        Dedupe.matchStreams = true;
        Dedupe.neverMerge = new HashSet<>();
    }

    private static Channel ch(String name, String url, String group) {
        return new Channel(name, url, group, null, null, null);
    }

    @Test
    public void normalizeUrlDropsWhatDoesNotPickTheStream() {
        assertEquals("khala.example.com/global/espn/index.m3u8",
                Dedupe.normalizeUrl("https://KHALA.example.com:443/global/espn/index.m3u8?token=4415"));
        assertEquals("khala.example.com/global/espn/index.m3u8",
                Dedupe.normalizeUrl("http://khala.example.com/global/espn/index.m3u8?token=7799"));
        assertEquals("1.2.3.4/hls/x.m3u8", Dedupe.normalizeUrl("http://1.2.3.4/hls/x.m3u8|referer=http://a/"));
        assertEquals("h.com/live", Dedupe.normalizeUrl("http://h.com/live/"));
        assertEquals("h.com:8080/a?b=2&id=5", Dedupe.normalizeUrl("http://h.com:8080/a?id=5&exp=9&b=2"));
    }

    @Test
    public void channelIdsInTheQueryKeepChannelsApart() {
        // one path, many channels told apart by ?id= (seen in X001: tv.cloudcdn.me/live.ts)
        assertNotEquals(Dedupe.normalizeUrl("http://tv.cdn.me/live.ts?id=5"),
                Dedupe.normalizeUrl("http://tv.cdn.me/live.ts?id=6"));
    }

    @Test
    public void sameStreamDifferentNamesIsOneRowWithTwoLinks() {
        Channel a = ch("[Snooker] Snooker Shoot-Out (FAWA)", "http://1.2.3.4/hls/S.m3u8", "Live Events");
        Channel b = ch("Snooker Shoot-Out [3:00 PM ET]", "https://1.2.3.4/hls/S.m3u8/", "Snooker");
        Channel c = ch("Other match", "http://1.2.3.4/hls/T.m3u8", "Live Events");
        Map<Channel, List<Channel>> copies = Dedupe.newCopiesMap();
        List<Channel> out = Dedupe.collapse(Arrays.asList(a, b, c), true, null, copies);
        assertEquals(2, out.size());
        assertEquals(2, copies.get(a).size());
        assertEquals(1, Dedupe.copiesOf(a, Dedupe.buildIndex(Arrays.asList(a, b, c)), null).size());
    }

    @Test
    public void workerTagMergesRowsWhoseLinksDiffer() throws Exception {
        List<Channel> l = M3uParser.parse(new StringReader("#EXTM3U\n"
                + "#EXTINF:-1 x-stream=\"abc123\" group-title=\"MALAYSIA\",TV2\n"
                + "https://w.dev/play/aaa.m3u8?code=c&device=d&part=0\n"
                + "#EXTINF:-1 x-stream=\"abc123\" group-title=\"General\",TV2 (Malaysia) (1080p)\n"
                + "https://w.dev/play/bbb.m3u8?code=c&device=d&part=1\n"));
        assertEquals("abc123", l.get(0).streamId);
        List<Channel> out = Dedupe.collapse(l, true, null, Dedupe.newCopiesMap());
        assertEquals(1, out.size());
    }

    @Test
    public void samePlayLinkInAnotherPartIsTheSameLink() {
        Channel a = ch("TV2", "https://w.dev/play/aaa.m3u8?code=c&device=d&part=0", "A");
        Channel b = ch("TV2 copy", "https://w.dev/play/aaa.m3u8?code=c&device=d&part=3", "B");
        assertEquals(Dedupe.urlKey(a), Dedupe.urlKey(b));
        Map<Channel, List<Channel>> copies = Dedupe.newCopiesMap();
        assertEquals(1, Dedupe.collapse(Arrays.asList(a, b), true, null, copies).size());
        assertNull(copies.get(a)); // one link, not "2 links"
    }

    @Test
    public void switchOffMatchesOnlyTheVeryLink() {
        Dedupe.matchStreams = false;
        Channel a = ch("A", "http://h.com/x.m3u8?token=1", "G");
        Channel b = ch("B", "http://h.com/x.m3u8?token=2", "G");
        assertEquals(2, Dedupe.collapse(Arrays.asList(a, b), true, null, null).size());
    }

    @Test
    public void neverMergeKeepsRowsApart() {
        Channel a = ch("CNA", "http://h.com/cna.m3u8?token=1", "NEWS");
        Channel b = ch("CNA", "http://h.com/cna.m3u8?token=2", "SINGAPURA");
        assertEquals(1, Dedupe.collapse(Arrays.asList(a, b), true, null, null).size());
        Dedupe.neverMerge = new HashSet<>(Arrays.asList(Dedupe.nameKey(a)));
        assertEquals(2, Dedupe.collapse(Arrays.asList(a, b), true, null, null).size());
        assertTrue(Dedupe.copiesOf(a, Arrays.asList(a, b)).isEmpty());
    }

    @Test
    public void sameLinkInTwoListsIsOneStreamWhateverTheNames() {
        Channel a = ch("DW News", "https://amagi.tv/dw/playlist.m3u8", "TV");
        Channel b = ch("DW English (1080p)", "https://amagi.tv/dw/playlist.m3u8", "News");
        a.listTag = "ip2.m3u8";
        b.listTag = "playlist.m3u";
        assertEquals(1, Dedupe.collapse(Arrays.asList(a, b), true, null, null).size());
    }

    @Test
    public void placeholderLinkInOneListKeepsEventsApart() {
        Channel a = ch("FURY vs JOSHUA - Dec 11 (12:30 PM EST)", "https://x.br/ppv.m3u8", "FIGHTING RS");
        Channel b = ch("PFL MENA 12: Al Khobar - Dec 12 (10:00 AM EST)", "https://x.br/ppv.m3u8", "FIGHTING RS");
        a.listTag = b.listTag = "ip4.m3u";
        assertEquals(2, Dedupe.collapse(Arrays.asList(a, b), true, null, null).size());
    }

    @Test
    public void sameLinkAndSameNameTiesJoinIntoOneRow() {
        Channel astro = ch("DW English (1080p)", "https://astro.my/linear/9984/default_ott.mpd", "NEWS");
        Channel news = ch("DW News", "https://amagi.tv/dw/playlist.m3u8", "TV");
        Channel eng = ch("DW English (1080p)", "https://amagi.tv/dw/playlist.m3u8", "News");
        astro.listTag = "MYTV.m3u";
        news.listTag = "ip2.m3u8";
        eng.listTag = "playlist.m3u";
        Map<Channel, List<Channel>> copies = Dedupe.newCopiesMap();
        List<Channel> out = Dedupe.collapse(Arrays.asList(astro, news, eng), true, null, copies);
        assertEquals(1, out.size());
        assertEquals(2, copies.get(out.get(0)).size()); // Astro link + Amagi link
    }
}
