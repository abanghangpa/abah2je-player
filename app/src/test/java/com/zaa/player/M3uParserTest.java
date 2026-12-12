package com.zaa.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.StringReader;
import java.util.List;

import org.junit.Test;

public class M3uParserTest {
    private static List<Channel> parse(String text) throws Exception {
        return M3uParser.parse(new StringReader(text));
    }

    @Test
    public void attributesNamesAndGroups() throws Exception {
        List<Channel> l = parse("#EXTM3U\n"
                + "#EXTINF:-1 tvg-id=\"tv3.my\" tvg-logo=\"http://l/tv3.png\" tvg-chno=\"103\" group-title=\"News\",TV3 HD\n"
                + "http://host/tv3.m3u8\n"
                + "#EXTINF:-1 group-title=\"Sports\",Sukan\n"
                + "http://host/sukan.ts\n");
        assertEquals(2, l.size());
        Channel a = l.get(0);
        assertEquals("TV3 HD", a.name);
        assertEquals("News", a.group);
        assertEquals("http://l/tv3.png", a.logo);
        assertEquals("tv3.my", a.tvgId);
        assertEquals(103, a.chno);
        assertEquals("http://host/tv3.m3u8", a.url);
        assertEquals(0, l.get(1).chno);
        assertEquals("Sports", l.get(1).group);
    }

    @Test
    public void commaInsideAttributeDoesNotSplitTheTitle() throws Exception {
        List<Channel> l = parse("#EXTM3U\n#EXTINF:-1 group-title=\"Movies, Drama\",Filem Klasik\nhttp://h/x\n");
        assertEquals("Filem Klasik", l.get(0).name);
        assertEquals("Movies, Drama", l.get(0).group);
    }

    @Test
    public void headersFromVlcOptAndUrlSuffix() throws Exception {
        List<Channel> l = parse("#EXTM3U\n"
                + "#EXTINF:-1,One\n#EXTVLCOPT:http-user-agent=MyUA\nhttp://h/one\n"
                + "#EXTINF:-1,Two\nhttp://h/two.ts|Referer=http://ref/&User-Agent=Other\n");
        assertEquals("MyUA", l.get(0).header("User-Agent"));
        assertEquals("http://h/two.ts", l.get(1).url);
        assertEquals("http://ref/", l.get(1).header("Referer"));
        assertEquals("Other", l.get(1).header("User-Agent"));
    }

    @Test
    public void kodiClearKey() throws Exception {
        String key = "0123456789abcdef0123456789abcdef:fedcba9876543210fedcba9876543210";
        List<Channel> l = parse("#EXTM3U\n"
                + "#KODIPROP:inputstream.adaptive.license_type=clearkey\n"
                + "#KODIPROP:inputstream.adaptive.license_key=" + key + "\n"
                + "#EXTINF:-1,Protected\nhttp://h/a.mpd\n");
        Channel c = l.get(0);
        assertEquals(key, c.drmLicense);
        assertNotNull(InlineKey.parse(c.drmLicense));
    }

    @Test
    public void blankLinesAndMissingHeaderAreTolerated() throws Exception {
        List<Channel> l = parse("\n\n#EXTINF:-1,Solo\n\nhttp://h/solo\n");
        assertEquals(1, l.size());
        assertTrue(l.get(0).url.startsWith("http://h/solo"));
    }

    @Test
    public void binaryJunkIsNotChannels() throws Exception {
        // a zip read as text: no line is a link, so nothing becomes a channel
        assertEquals(0, parse("PK\u0003\u0004\u0014\u0000repository.slyguy/addon.xml\n\u0000\u00ff\u00fe junk\nR\u0001\u0002$u{>v\n").size());
        // stray text between #EXTINF and its link keeps the name for the real link
        List<Channel> l = parse("#EXTM3U\n#EXTINF:-1,TV9\nnot a link\nhttp://h/tv9.m3u8\n");
        assertEquals(1, l.size());
        assertEquals("TV9", l.get(0).name);
        assertEquals("http://h/tv9.m3u8", l.get(0).url);
    }

    @Test
    public void linksInsideOtherTextAreNotChannels() throws Exception {
        assertEquals(0, parse("<addon id=\"r\">\n  <info compressed=\"false\">https://x.example/addons.xml</info>\n</addon>\n").size());
        List<Channel> l = parse("#EXTM3U\n#EXTINF:-1,A\n  rtmp://h/live/a\n#EXTINF:-1,B\nudp://@239.0.0.1:1234\n");
        assertEquals(2, l.size());
    }

    @Test
    public void txtListWithGenreHeadings() throws Exception {
        List<Channel> l = parse("\uFEFFBerita,#genre#\n"
                + "TV3,http://h/tv3.m3u8\n"
                + "Astro Awani, HD ,https://h/awani.m3u8$Line 1#https://backup/awani.m3u8\n"
                + "Sukan,#genre#\n"
                + "Sukan RTM\uFF0Chttp://h/sukan.m3u8|User-Agent=abc\n"
                + "rtmp://h/live/bare\n"
                + "not a channel line\n");
        assertEquals(4, l.size());
        assertEquals("TV3", l.get(0).name);
        assertEquals("Berita", l.get(0).group);
        assertEquals("http://h/tv3.m3u8", l.get(0).url);
        assertEquals("Astro Awani, HD", l.get(1).name);
        assertEquals("https://h/awani.m3u8", l.get(1).url);
        assertEquals("Sukan RTM", l.get(2).name);
        assertEquals("Sukan", l.get(2).group);
        assertEquals("http://h/sukan.m3u8", l.get(2).url);
        assertEquals("abc", l.get(2).headers.get("User-Agent"));
        assertEquals("rtmp://h/live/bare", l.get(3).url);
        assertEquals("Sukan", l.get(3).group);
    }

    @Test
    public void plainLinkListGetsNoGroup() throws Exception {
        List<Channel> l = parse("http://h/a.m3u8\nhttp://h/b.m3u8\n");
        assertEquals(2, l.size());
        assertEquals(M3uParser.NO_GROUP, l.get(0).group);
    }

    @Test
    public void extinfNameWinsOverTxtStyle() throws Exception {
        List<Channel> l = parse("#EXTM3U\n#EXTINF:-1 group-title=\"G\",Real Name\nhttp://h/a.m3u8\n");
        assertEquals("Real Name", l.get(0).name);
        assertEquals("G", l.get(0).group);
    }

    @Test
    public void tellsListsFromReadmes() {
        assertTrue(M3uParser.looksLikeList("#EXTM3U\n"));
        assertTrue(M3uParser.looksLikeList("News,#genre#\nTV3,http://h/tv3.m3u8\nTV9,http://h/tv9.m3u8\n"));
        assertTrue(M3uParser.looksLikeList("http://h/a.m3u8\nhttp://h/b.m3u8\n"));
        assertFalse(M3uParser.looksLikeList("My IPTV lists\nUse the files in the folders.\n"
                + "Made by someone.\nSee https://example.com for more\n"));
        assertFalse(M3uParser.looksLikeList("requests==2.0\nflask\n"));
        assertFalse(M3uParser.looksLikeList(""));
    }
}
