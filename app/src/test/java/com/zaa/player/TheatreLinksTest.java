package com.zaa.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import org.junit.Test;

public class TheatreLinksTest {
    private static Channel link(String url) {
        return new Channel("Film", url, "", "", null, Collections.<String, String>emptyMap());
    }

    private final Channel a = link("magnet:?xt=urn:btih:a"), b = link("magnet:?xt=urn:btih:b"),
            c = link("magnet:?xt=urn:btih:c"), d = link("https://x/film.mkv");
    private final TheatreLinks links = new TheatreLinks(Arrays.asList(a, b, c, d));

    @Test
    public void movesOnOnlyFromLinksThatNeverPlayed() {
        assertSame(a, links.current());
        assertNull(links.failed(true, true));
        assertSame(a, links.current());
        assertNull(links.failed(false, false));
        assertSame(b, links.failed(true, false));
        assertEquals(1, links.position());
        assertTrue(links.hasFailed(a));
    }

    @Test
    public void whatTheViewerPicksStays() {
        links.pick(c);
        assertTrue(links.patient(true, false));
        assertNull(links.failed(true, false));
        assertSame(c, links.current());
    }

    @Test
    public void afterTwoTorrentsTheNextIsWaitedFor() {
        assertFalse(links.patient(true, false));
        links.failed(true, false);
        assertFalse(links.patient(true, false));
        assertSame(c, links.failed(true, false));
        assertTrue(links.patient(true, false));
        assertSame(d, links.failed(true, false)); // it can't be played at all: too big, no video in it…
        assertNull(links.failed(true, false));
    }
}
