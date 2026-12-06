package com.zaa.player;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.Test;

/** Reading Kodi add-ons, repositories and the sources inside them. */
public class KodiImportTest {

    private static byte[] zip(String... nameThenText) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(b)) {
            for (int i = 0; i < nameThenText.length; i += 2) {
                z.putNextEntry(new ZipEntry(nameThenText[i]));
                z.write(nameThenText[i + 1].getBytes(StandardCharsets.UTF_8));
                z.closeEntry();
            }
        }
        return b.toByteArray();
    }

    @Test
    public void addonZipWithPlaylistXtreamAndStreams() throws Exception {
        byte[] z = zip(
                "plugin.video.mytv/addon.xml",
                "<?xml version=\"1.0\"?><addon id=\"plugin.video.mytv\" name=\"[COLOR gold]My[/COLOR] TV\" version=\"1.2.0\">"
                        + "<extension point=\"xbmc.python.pluginsource\" library=\"default.py\"><provides>video</provides></extension></addon>",
                "plugin.video.mytv/default.py",
                "M3U = 'https://lists.example.com/my/channels.m3u'\n"
                        + "API = \"http://srv.example:8080/player_api.php?username=me&password=pw\"\n"
                        + "s1 = 'https://cdn.example.com/live/tv3/index.m3u8'\n"
                        + "s2 = 'https://cdn.example.com/hls/TV9_HD.m3u8|User-Agent=Kodi'\n"
                        + "bad = 'http://x.example/get.php?username=' + user\n"
                        + "fmt = 'https://x.example/%s.m3u8'\n",
                "plugin.video.mytv/resources/settings.xml",
                "<settings><setting id=\"epg\" default=\"http://x.example/get.php?username=u2&amp;password=p2&amp;type=m3u_plus\"/></settings>",
                "plugin.video.mytv/icon.png", "\u0089PNG not text");
        Map<String, String> files = KodiImport.readZip(new ByteArrayInputStream(z));
        assertFalse(files.containsKey("plugin.video.mytv/icon.png"));

        KodiImport.Addon a = KodiImport.mainAddon(files);
        assertNotNull(a);
        assertEquals("plugin.video.mytv", a.id);
        assertEquals("My TV", a.display());
        assertTrue(a.video);
        assertFalse(a.isRepo());

        List<KodiImport.Found> found = KodiImport.scan(files);
        assertEquals(5, found.size());
        // Xtream logins first, then playlists, then streams
        assertEquals(KodiImport.XTREAM, found.get(0).kind);
        assertEquals(KodiImport.XTREAM, found.get(1).kind);
        assertEquals("http://srv.example:8080", found.get(0).server);
        assertEquals("me", found.get(0).user);
        assertEquals("u2", found.get(1).user);
        assertEquals("p2", found.get(1).pass);
        assertEquals(KodiImport.PLAYLIST, found.get(2).kind);
        assertEquals("https://lists.example.com/my/channels.m3u", found.get(2).url);
        assertEquals(KodiImport.STREAM, found.get(3).kind);
        assertEquals("Tv3", found.get(3).label);
        assertEquals("https://cdn.example.com/hls/TV9_HD.m3u8", found.get(4).url);
        assertEquals("TV9 HD", found.get(4).label);

        String m3u = KodiImport.toM3u(found, "My TV");
        assertTrue(m3u.startsWith("#EXTM3U\n"));
        assertTrue(m3u.contains("#EXTINF:-1 group-title=\"My TV\",Tv3\nhttps://cdn.example.com/live/tv3/index.m3u8\n"));
        assertFalse(m3u.contains("channels.m3u"));
    }

    @Test
    public void base64HiddenLinksAreFound() throws Exception {
        String hidden = "aHR0cHM6Ly9oaWRkZW4uZXhhbXBsZS5jb20vdHYubTN1"; // https://hidden.example.com/tv.m3u
        Map<String, String> files = new LinkedHashMap<>();
        files.put("a/default.py", "import base64\nURL = base64.b64decode('" + hidden + "')\nX = 'notbase64atall!!!!!!!!!!!!!!'");
        List<KodiImport.Found> found = KodiImport.scan(files);
        assertEquals(1, found.size());
        assertEquals("https://hidden.example.com/tv.m3u", found.get(0).url);
        assertNull(KodiImport.decodeBase64("AAAAAAAAAAAAAAAAAAAAAAAA")); // zeros: not text
    }

    @Test
    public void scrapingAddonHasNothing() throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("plugin.video.x/addon.py", "html = get('https://site.example.com/watch/' + slug)\nimg='https://site.example.com/a.png'");
        assertTrue(KodiImport.scan(files).isEmpty());
        assertNull(KodiImport.classify("https://github.com/o/r/blob/main/src/index.ts"));
    }

    @Test
    public void repositoryZipAndIndex() throws Exception {
        byte[] z = zip("repository.cool/addon.xml",
                "<addon id=\"repository.cool\" name=\"Cool Repo\" version=\"1.0\">"
                        + "<extension point=\"xbmc.addon.repository\" name=\"Cool\"><dir>"
                        + "<info compressed=\"false\">https://raw.githubusercontent.com/c/repo/main/zips/addons.xml</info>"
                        + "<checksum>https://raw.githubusercontent.com/c/repo/main/zips/addons.xml.md5</checksum>"
                        + "<datadir zip=\"true\">https://raw.githubusercontent.com/c/repo/main/zips/</datadir>"
                        + "</dir></extension></addon>");
        KodiImport.Addon repo = KodiImport.mainAddon(KodiImport.readZip(new ByteArrayInputStream(z)));
        assertNotNull(repo);
        assertTrue(repo.isRepo());
        assertEquals("https://raw.githubusercontent.com/c/repo/main/zips/addons.xml", repo.repoInfo);

        String index = "<?xml version=\"1.0\"?>\n<addons>\n"
                + "<addon id=\"script.module.requests\" name=\"requests\" version=\"2.0\"></addon>\n"
                + "<addon id=\"plugin.program.tools\" name=\"Tools\" version=\"3\"></addon>\n"
                + "<addon id=\"plugin.video.zed\" name=\"Zed TV\" version=\"0.9\"><extension point=\"xbmc.python.pluginsource\"/></addon>\n"
                + "<addon id=\"plugin.video.abc\" name=\"[B]ABC[/B]\" version=\"1.1\"></addon>\n"
                + "<addon id=\"repository.cool\" name=\"Cool Repo\" version=\"1.0\"><extension point=\"xbmc.addon.repository\">"
                + "<info>x</info></extension></addon>\n</addons>";
        assertTrue(KodiImport.isAddonsIndex(index));
        List<KodiImport.Addon> all = KodiImport.parseAddonsXml(index);
        assertEquals(5, all.size());
        List<KodiImport.Addon> pick = KodiImport.pickable(all);
        assertEquals(3, pick.size());
        assertEquals("ABC", pick.get(0).display());   // video add-ons first, A-Z
        assertEquals("Zed TV", pick.get(1).display());
        assertEquals("plugin.program.tools", pick.get(2).id);
        assertEquals("https://raw.githubusercontent.com/c/repo/main/zips/plugin.video.zed/plugin.video.zed-0.9.zip",
                KodiImport.zipUrl(repo.repoDataDir, pick.get(1)));
        assertEquals("https://h.example/repo/zips/", KodiImport.folderOf("https://h.example/repo/zips/addons.xml"));
    }

    @Test
    public void bareRepositoryAddonXml() {
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<addon id=\"repository.x\" name=\"X Repository\" provider-name=\"X\" version=\"0.0.9\">\n"
                + "  <extension point=\"xbmc.addon.repository\" name=\"X Repository\">\n    <dir>\n"
                + "      <info compressed=\"false\">https://x.example/.repo/repository.x/addons.xml</info>\n"
                + "      <datadir zip=\"true\">https://x.example/.repo/repository.x/</datadir>\n"
                + "    </dir>\n  </extension>\n</addon>\n";
        assertFalse(KodiImport.isAddonsIndex(xml)); // one add-on, not a repo's list
        KodiImport.Addon a = KodiImport.parseAddonXml(xml);
        assertNotNull(a);
        assertTrue(a.isRepo());
        assertEquals("https://x.example/.repo/repository.x/addons.xml", a.repoInfo);
        assertEquals("https://x.example/.repo/repository.x/", a.repoDataDir);
        assertNull(KodiImport.parseAddonXml("#EXTM3U\n#EXTINF:-1,A\nhttp://a/b.m3u8"));
    }

    @Test
    public void sourceFolderPage() {
        String html = "<html><a href=\"../\">..</a><a href=\"repository.cool-1.0.zip\">repo</a>"
                + "<a href='/other/plugin.video.x-2.zip'>x</a><a href=\"readme.txt\">r</a>"
                + "<a href=\"repository.cool-1.0.zip\">dupe</a></html>";
        List<String> z = KodiImport.zipLinks(html, "http://srv.example/kodi");
        assertEquals(2, z.size());
        assertEquals("http://srv.example/kodi/repository.cool-1.0.zip", z.get(0));
        assertEquals("http://srv.example/other/plugin.video.x-2.zip", z.get(1));
    }

    @Test
    public void githubRepoFiles() {
        List<String[]> files = java.util.Arrays.asList(
                new String[]{"README.md", "r/README.md"},
                new String[]{"zips/plugin.video.x/plugin.video.x-1.9.2.zip", "r/x192"},
                new String[]{"zips/plugin.video.x/plugin.video.x-1.10.0.zip", "r/x1100"},
                new String[]{"zips/addons.xml", "r/zipsindex"},
                new String[]{"repository.cool-2.0.zip", "r/repo"},
                new String[]{"old/sub/addons.xml.gz", "r/oldindex"},
                new String[]{"Abc.zip", "r/abc"});
        List<String[]> p = KodiImport.githubPicks(files);
        assertEquals(5, p.size());
        assertEquals("r/zipsindex", p.get(0)[1]);   // shallowest index first
        assertEquals("r/oldindex", p.get(1)[1]);
        assertEquals("r/repo", p.get(2)[1]);        // then repository zips
        assertEquals("r/abc", p.get(3)[1]);         // then add-ons A-Z
        assertEquals("r/x1100", p.get(4)[1]);       // newest version only
        assertTrue(KodiImport.compareVersions("1.10.0", "1.9.2") > 0);

        List<String> z = KodiImport.zipLinks("<a href=\"/o/r/blob/main/repository.x-1.zip\">x</a>", "https://github.com/o/r");
        assertEquals("https://raw.githubusercontent.com/o/r/main/repository.x-1.zip", z.get(0));
    }

    @Test
    public void zipAndGzipDetection() throws Exception {
        assertTrue(KodiImport.isZip(zip("a.txt", "x")));
        assertFalse(KodiImport.isZip("#EXTM3U".getBytes(StandardCharsets.UTF_8)));
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        try (GZIPOutputStream g = new GZIPOutputStream(b)) {
            g.write("<addons/>".getBytes(StandardCharsets.UTF_8));
        }
        assertEquals("<addons/>", new String(KodiImport.gunzipIfNeeded(b.toByteArray()), StandardCharsets.UTF_8));
        assertArrayEquals(new String[]{"http://s:1", "a", "b"},
                KodiImport.fromPlayerApiLink("http://s:1/player_api.php?username=a&password=b"));
    }

    @Test
    public void jsonChannelListWithLinkPattern() {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("plugin.video.free/resources/lib/constants.py",
                "DATA_URL = 'https://data.example.net/FreeTV/.channels.json.gz'\n"
                        + "PLAY_URL = 'https://play.example.net/{slug}'\n"
                        + "HLS_URL = 'https://cdn.example.net/live/{id}/{quality}.m3u8'\n"
                        + "LOGO = 'https://img.example.net/{id}.png'\n"
                        + "EPG = 'https://data.example.net/{region}/epg.xml.gz'\n"
                        + "POS = 'https://pos.example.net/{}.m3u8'\n"
                        + "HOST = 'https://{region}.example.net/a.m3u8'\n"
                        + "CFG = 'https://data.example.net/settings.json'\n");
        List<KodiImport.Found> found = KodiImport.scan(files);
        assertEquals(1, found.size());
        KodiImport.Found f = found.get(0);
        assertEquals(KodiImport.JSON, f.kind);
        assertEquals("https://data.example.net/FreeTV/.channels.json.gz", f.url);
        // .m3u8 pattern beats the extension-less one despite one more placeholder
        assertEquals("https://cdn.example.net/live/{id}/{quality}.m3u8", f.pattern);

        assertTrue(KodiImport.isStreamPattern("https://play.example.net/{slug}"));
        assertFalse(KodiImport.isStreamPattern("https://img.example.net/{id}.png"));
        assertFalse(KodiImport.isStreamPattern("https://pos.example.net/{}.m3u8"));
        assertFalse(KodiImport.isStreamPattern("https://{region}.example.net/a.m3u8"));
        assertFalse(KodiImport.isJsonList("https://data.example.net/settings.json"));
        assertTrue(KodiImport.isJsonList("https://data.example.net/nz/tv.json?x=1"));
    }
}
