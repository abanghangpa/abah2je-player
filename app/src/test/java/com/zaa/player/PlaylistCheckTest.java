package com.zaa.player;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;

import org.junit.Test;

/** Telling playlists from zips and other binary files. */
public class PlaylistCheckTest {

    private static String check(byte[] b) {
        return PlaylistCheck.notAPlaylist(b, b.length);
    }

    @Test
    public void zipAndBinaryRefusedPlaylistsAccepted() {
        String zip = check(new byte[]{'P', 'K', 3, 4, 20, 0, 0, 0, 8, 0});
        assertNotNull(zip);
        assertTrue(zip.contains("Kodi"));
        assertNotNull(check(new byte[]{0, 1, 2, 3, 0, 0, 5, 6, 7, 0, 'a'}));
        assertNull(check("#EXTM3U\n#EXTINF:-1,Café TV ✓\nhttp://h/a.m3u8\n".getBytes(StandardCharsets.UTF_8)));
        assertNull(check("\uFEFF#EXTM3U\r\n".getBytes(StandardCharsets.UTF_8))); // BOM + CRLF
        assertNull(check(new byte[0]));
        byte[] gz = {(byte) 0x1F, (byte) 0x8B, 8, 0, 0, 0, 0, 0, 0, 3};
        assertNull(check(gz));
        assertTrue(PlaylistCheck.isGzip(gz, gz.length));
    }

    @Test
    public void xmlAndWebPagesRefused() {
        String addon = check(("<?xml version=\"1.0\"?>\n<addon id=\"repository.x\" version=\"1\">\n"
                + "<info>https://x.example/addons.xml</info></addon>").getBytes(StandardCharsets.UTF_8));
        assertNotNull(addon);
        assertTrue(addon.contains("Kodi"));
        assertTrue(check("<!DOCTYPE html><html><body>Not found</body></html>".getBytes(StandardCharsets.UTF_8)).contains("web page"));
        assertTrue(check("<?xml version=\"1.0\"?><tv><programme/></tv>".getBytes(StandardCharsets.UTF_8)).contains("guide"));
        assertNull(check("#EXTM3U\n#EXTINF:-1,<b>Bold</b> TV\nhttp://h/a\n".getBytes(StandardCharsets.UTF_8)));
    }
}
