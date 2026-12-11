package com.zaa.player;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import org.junit.Test;

/** Pasted GitHub .m3u8 files that may be one stream (TV3.m3u8) rather than a channel list. */
public class StreamFileLinksTest {

    private static final String MASTER = "#EXTM3U\n#EXT-X-VERSION:4\n"
            + "#EXT-X-STREAM-INF:BANDWIDTH=1500000,CODECS=\"avc1.64002A,mp4a.40.2\"\n"
            + "http://203.0.113.5/live/1.m3u8\n";

    @Test
    public void githubM3u8LinksNeedALook() {
        assertTrue(RepoLists.isGithubM3u8("https://github.com/Streamy-sudo/Web/blob/main/TV3.m3u8"));
        assertTrue(RepoLists.isGithubM3u8("https://raw.githubusercontent.com/Streamy-sudo/Web/main/TV3.m3u8"));
        assertTrue(RepoLists.isGithubM3u8("https://raw.githubusercontent.com/a/b/main/x.M3U8?token=1"));
        assertFalse(RepoLists.isGithubM3u8("https://github.com/Streamy-sudo/Web/blob/main/Live.m3u"));
        assertFalse(RepoLists.isGithubM3u8("https://cdn.example.com/live/index.m3u8")); // a stream: played as before
        assertFalse(RepoLists.isGithubM3u8("https://github.com/Streamy-sudo/Web"));
        assertFalse(RepoLists.isGithubM3u8(null));
    }

    @Test
    public void namesComeFromTheFile() {
        assertEquals("TV3", RepoLists.streamNameFromUrl("https://raw.githubusercontent.com/Streamy-sudo/Web/main/TV3.m3u8"));
        assertEquals("Zbioskop", RepoLists.streamNameFromUrl("https://github.com/Streamy-sudo/Web/blob/main/Zbioskop.m3u8"));
        assertEquals("Astro Ria", RepoLists.streamNameFromUrl("https://raw.githubusercontent.com/a/b/main/astro_ria.m3u8?x=1"));
        assertEquals("TV 9", RepoLists.streamNameFromUrl("https://raw.githubusercontent.com/a/b/main/TV%209.m3u8"));
        assertEquals("Stream", RepoLists.streamNameFromUrl("https://raw.githubusercontent.com/a/b/main/.m3u8"));
    }

    @Test
    public void streamFilesAreToldApartFromLists() {
        assertTrue(RepoLists.isHlsStream(MASTER));
        assertFalse(RepoLists.isHlsStream("#EXTM3U\n#EXTINF:-1 group-title=\"News\",TV3\nhttp://x/1.m3u8\n"));
    }

    @Test
    public void headStopsAtTheLimitOrTheEnd() throws Exception {
        byte[] small = MASTER.getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(small, ChannelLoader.readHead(new ByteArrayInputStream(small), ChannelLoader.HEAD_BYTES));
        byte[] big = new byte[ChannelLoader.HEAD_BYTES + 500];
        assertEquals(ChannelLoader.HEAD_BYTES,
                ChannelLoader.readHead(new ByteArrayInputStream(big), ChannelLoader.HEAD_BYTES).length);
    }

    @Test
    public void pastedLinksStillGoToThePlaylistScreenWhenTheyAreLists() {
        assertEquals("https://raw.githubusercontent.com/Streamy-sudo/Web/main/TV3.m3u8",
                RepoLists.directFileUrl("https://github.com/Streamy-sudo/Web/blob/main/TV3.m3u8"));
    }
}
