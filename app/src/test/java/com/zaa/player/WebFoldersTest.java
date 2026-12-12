package com.zaa.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Walking a site's folder pages (like i.mjh.nz) for playlists and JSON channel lists. */
public class WebFoldersTest {

    /** An nginx-style "Index of" page. */
    private static String index(String... entries) {
        StringBuilder b = new StringBuilder("<html><head><title>Index of /</title></head><body><pre>"
                + "<a href=\"../\">../</a>\n");
        for (String e : entries) b.append("<a href=\"").append(e).append("\">").append(e).append("</a> 01-Jan-2026\n");
        return b.append("</pre></body></html>").toString();
    }

    /** A pretend site: pages by link, plus which links are playlists and how many channels each JSON holds. */
    private static final class Site implements WebFolders.Fetcher {
        final Map<String, String> pages = new HashMap<>();
        final List<String> playlists = new ArrayList<>();
        final Map<String, Integer> json = new HashMap<>();
        final List<String> textLists = new ArrayList<>();
        final List<String> asked = new ArrayList<>();

        @Override
        public synchronized String page(String url) {
            asked.add(url);
            // like i.mjh.nz: folders answer on http even when asked on https
            String key = url.replaceFirst("^https://", "http://");
            return pages.get(key);
        }

        @Override
        public synchronized boolean isPlaylist(String url) {
            asked.add(url);
            return playlists.contains(url.replaceFirst("^https://", "http://"));
        }

        @Override
        public synchronized boolean isTextList(String url) {
            asked.add(url);
            return textLists.contains(url.replaceFirst("^https://", "http://"));
        }

        @Override
        public synchronized int jsonChannels(String url) {
            asked.add(url);
            Integer n = json.get(url.replaceFirst("^https://", "http://"));
            return n == null ? 0 : n;
        }
    }

    private static Site mjh() {
        Site s = new Site();
        s.pages.put("http://i.mjh.nz/", index("SamsungTVPlus/", "PlutoTV/", "au/", "Kayo/", ".r/", "SUPPORT_ME",
                "?C=N;O=D"));
        s.pages.put("http://i.mjh.nz/SamsungTVPlus/", index("all.xml", "all.xml.gz", "us.xml", "us.xml.gz", "kr.xml"));
        s.pages.put("http://i.mjh.nz/PlutoTV/", index("all.xml", "us.xml", "extra.m3u8"));
        s.pages.put("http://i.mjh.nz/au/", index("Sydney/", "all/"));
        s.pages.put("http://i.mjh.nz/au/Sydney/", index("tv.json.gz", "radio.json.gz", "epg.xml"));
        s.pages.put("http://i.mjh.nz/au/all/", index("tv.json", "tv.json.gz", "radio.json.gz"));
        s.pages.put("http://i.mjh.nz/Kayo/", index("app.json.gz", "epg.xml"));
        for (String p : new String[]{"SamsungTVPlus/all", "SamsungTVPlus/us", "PlutoTV/all", "PlutoTV/us"}) {
            s.playlists.add("http://i.mjh.nz/" + p + ".m3u8");
        }
        s.json.put("http://i.mjh.nz/au/Sydney/tv.json.gz", 40);
        s.json.put("http://i.mjh.nz/au/Sydney/radio.json.gz", 12);
        s.json.put("http://i.mjh.nz/au/all/tv.json", 170);
        s.json.put("http://i.mjh.nz/au/all/radio.json.gz", 80);
        // Kayo's app.json has no links of its own: 0
        return s;
    }

    private static Map<String, String> byPath(List<String[]> rows) {
        Map<String, String> m = new HashMap<>();
        for (String[] r : rows) m.put(r[2], r[0]);
        return m;
    }

    @Test
    public void walksTheFoldersLikeMjh() throws IOException {
        Site site = mjh();
        List<String[]> rows = WebFolders.crawl("https://i.mjh.nz", site);
        Map<String, String> got = byPath(rows);

        // playlists the site makes beside its guides, though its pages don't list them
        assertTrue(got.containsKey("SamsungTVPlus/all.m3u8"));
        assertTrue(got.containsKey("SamsungTVPlus/us.m3u8"));
        assertFalse("kr.m3u8 isn't there", got.containsKey("SamsungTVPlus/kr.m3u8"));
        assertTrue(got.containsKey("PlutoTV/all.m3u8"));
        assertTrue("a listed playlist", got.containsKey("PlutoTV/extra.m3u8"));
        // JSON lists with channels; the .json/.json.gz pair checked once; app.json (no links) left out
        assertTrue(got.containsKey("au/Sydney/tv.json.gz"));
        assertTrue(got.containsKey("au/all/tv.json"));
        assertFalse(got.containsKey("au/all/tv.json.gz"));
        assertFalse(got.containsKey("Kayo/app.json.gz"));
        assertFalse("epg.xml has no tv list beside it", got.containsKey("au/Sydney/epg.m3u8"));
        // hidden folders and sort links aren't followed
        for (String a : site.asked) {
            assertFalse(a, a.contains("/.r/"));
            assertFalse(a, a.contains("?C="));
        }

        assertEquals("SamsungTVPlus", got.get("SamsungTVPlus/all.m3u8"));
        assertEquals("PlutoTV", got.get("PlutoTV/all.m3u8"));
        // the same country in two services: told apart by folder
        assertEquals("United States  ·  SamsungTVPlus", got.get("SamsungTVPlus/us.m3u8"));
        assertEquals("United States  ·  PlutoTV", got.get("PlutoTV/us.m3u8"));
    }

    @Test
    public void rowsLinkToTheFiles() throws IOException {
        for (String[] r : WebFolders.crawl("i.mjh.nz/au/", mjh())) {
            assertTrue(r[1], r[1].startsWith("https://i.mjh.nz/au/") || r[1].startsWith("http://i.mjh.nz/au/"));
            assertFalse(r[2], r[2].startsWith("/"));
        }
    }

    @Test(expected = IOException.class)
    public void notAWebPage() throws IOException {
        WebFolders.crawl("https://example.com/list.m3u", new Site());
    }

    @Test
    public void staysInsideTheFolder() throws IOException {
        Site s = new Site();
        s.pages.put("http://host.test/lists/", index("/", "/other/", "https://elsewhere.test/x/", "sub/", "a.m3u",
                "https://cdn.test/b.m3u8"));
        s.pages.put("http://host.test/lists/sub/", index("c.m3u"));
        Map<String, String> got = byPath(WebFolders.crawl("http://host.test/lists", s));
        assertTrue(got.containsKey("a.m3u"));
        assertTrue(got.containsKey("sub/c.m3u"));
        assertTrue("a playlist linked from the page, even on another server", got.containsKey("cdn.test/b.m3u8"));
        for (String a : s.asked) {
            assertFalse(a, a.contains("elsewhere") || a.endsWith("/other/") || a.equals("http://host.test/"));
        }
    }

    @Test
    public void folderLinks() {
        assertTrue(WebFolders.isFolderLink("https://i.mjh.nz"));
        assertTrue(WebFolders.isFolderLink("https://i.mjh.nz/SamsungTVPlus/"));
        assertFalse(WebFolders.isFolderLink("https://i.mjh.nz/SamsungTVPlus/all.m3u8"));
        assertFalse(WebFolders.isFolderLink("http://host/live/12345"));
        assertFalse(WebFolders.isFolderLink("https://github.com/owner/repo"));

        assertTrue(WebFolders.mightBeFolder("https://i.mjh.nz/SamsungTVPlus"));
        assertTrue(WebFolders.mightBeFolder("https://site.test/lists/index.html"));
        assertFalse(WebFolders.mightBeFolder("https://site.test/lists/all.m3u"));
        assertFalse(WebFolders.mightBeFolder("https://github.com/owner/repo"));

        assertEquals("https://i.mjh.nz/", WebFolders.folderRoot("i.mjh.nz"));
        assertEquals("https://i.mjh.nz/au/", WebFolders.folderRoot("https://i.mjh.nz/au"));
        assertEquals("https://site.test/lists/", WebFolders.folderRoot("https://site.test/lists/index.html"));
        assertEquals("i.mjh.nz/au", WebFolders.display("https://i.mjh.nz/au/"));
    }

    @Test
    public void mjhJsonChannels() {
        String json = "{\"mjh-10-shake\":{\"epg_id\":\"mjh-10-shake\",\"headers\":{\"referer\":\" \",\"user-agent\":\"otg/1.5.1\"},"
                + "\"logo\":\"https://x/logo.png\",\"mjh_master\":\"https://i.mjh.nz/.r/10-shake.m3u8\",\"name\":\"10 Shake\","
                + "\"network\":\"Ten\",\"programs\":[[1796553960,\"Show\"]]}}";
        JsonChannels.Result r = JsonChannels.parse(json, "");
        assertEquals(1, r.items.size());
        JsonChannels.Item it = r.items.get(0);
        assertEquals("https://i.mjh.nz/.r/10-shake.m3u8", it.url);
        assertEquals("Ten", it.group);
        assertEquals("mjh-10-shake", it.tvgId);
        assertEquals("otg/1.5.1", it.headers.get("user-agent"));
        assertFalse("a blank referer isn't sent", it.headers.containsKey("referer"));
    }

    @Test
    public void textListsAreLookedInside() throws IOException {
        Site s = new Site();
        s.pages.put("http://host.test/", index("readme.txt", "cn.txt", "notes2.txt", "tv3.m3u", "tv3.txt"));
        s.textLists.add("http://host.test/cn.txt");
        List<String[]> rows = WebFolders.crawl("http://host.test/", s);
        List<String> paths = new ArrayList<>();
        for (String[] r : rows) paths.add(r[2]);
        assertTrue(paths.toString(), paths.contains("cn.txt"));
        assertTrue(paths.contains("tv3.m3u"));
        assertFalse("not a list inside", paths.contains("notes2.txt"));
        assertFalse("readme isn't even downloaded", s.asked.contains("http://host.test/readme.txt"));
        assertFalse("a playlist's hints file isn't downloaded", s.asked.contains("http://host.test/tv3.txt"));
        assertEquals(2, rows.size());
    }
}
