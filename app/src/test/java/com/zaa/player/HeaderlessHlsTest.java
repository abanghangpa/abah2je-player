package com.zaa.player;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class HeaderlessHlsTest {

    @Test
    public void playlistWithoutHeaderIsSpotted() {
        assertTrue(StreamProbe.isHeaderlessHls("#EXTINF:10,\nseg1.ts\n"));
        assertTrue(StreamProbe.isHeaderlessHls("#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:10\n"));
        assertTrue(StreamProbe.isHeaderlessHls("﻿\n\n#EXT-X-STREAM-INF:BANDWIDTH=800000\nlow.m3u8\n"));
    }

    @Test
    public void normalPlaylistsAndOtherDataAreLeftAlone() {
        assertFalse(StreamProbe.isHeaderlessHls("#EXTM3U\n#EXTINF:10,\nseg1.ts\n"));
        assertFalse(StreamProbe.isHeaderlessHls("  #extm3u\n"));
        assertFalse(StreamProbe.isHeaderlessHls("<html><body>blocked</body></html>"));
        assertFalse(StreamProbe.isHeaderlessHls("G@\u0011\u0010"));
        assertFalse(StreamProbe.isHeaderlessHls(""));
    }
}
