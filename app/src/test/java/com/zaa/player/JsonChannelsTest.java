package com.zaa.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** JSON channel lists with link patterns. */
public class JsonChannelsTest {

    @Test
    public void regionsWithChannelsKeyedById() {
        String json = "{\"regions\":{"
                + "\"us\":{\"name\":\"United States\",\"channels\":{"
                + "\"US100\":{\"name\":\"News One\",\"logo\":\"https://img.example/n1.png\",\"chno\":101,\"group\":\"News\"},"
                + "\"US200\":{\"name\":\"Movies \\u00c9\",\"logo\":\"https://img.example/m.png\",\"chno\":102.0}}},"
                + "\"gb\":{\"name\":\"United Kingdom\",\"channels\":{"
                + "\"GB1\":{\"name\":\"Brit TV\",\"license_url\":\"https://lic.example/wv\"}}}}}";
        JsonChannels.Result r = JsonChannels.parse(json, "https://tv.example/{parent}/{key}.m3u8");
        assertEquals(3, r.items.size());
        assertEquals(0, r.skipped);
        JsonChannels.Item a = r.items.get(0);
        assertEquals("News One", a.name);
        assertEquals("https://tv.example/us/US100.m3u8", a.url);
        assertEquals("News", a.group);              // its own group field
        assertEquals(101, a.chno);
        assertEquals("https://img.example/n1.png", a.logo);
        JsonChannels.Item b = r.items.get(1);
        assertEquals("Movies \u00c9", b.name);
        assertEquals("United States", b.group);     // no group: the region's name
        assertEquals(102, b.chno);
        JsonChannels.Item c = r.items.get(2);
        assertEquals("https://tv.example/gb/GB1.m3u8", c.url);
        assertTrue(c.drm);
        assertEquals("widevine", c.drmType);
        assertEquals("https://lic.example/wv", c.licence);
    }

    @Test
    public void arrayWithOwnLinksAndNestedFields() {
        String json = "[{\"title\":\"A\",\"stream\":{\"id\":\"a1\"},\"slug\":\"aa\",\"url\":\"https://own.example/a.m3u8\","
                + "\"categories\":[\"Kids\",\"Fun\"],\"headers\":{\"Referer\":\"https://own.example/\"}},"
                + "{\"title\":\"B\",\"stream\":{\"id\":\"b1\"},\"slug\":\"bb\"}]";
        // no pattern: only channels with their own link
        JsonChannels.Result own = JsonChannels.parse(json, "");
        assertEquals(1, own.items.size());
        assertEquals(1, own.skipped);
        assertEquals("Kids", own.items.get(0).group);
        assertEquals("https://own.example/", own.items.get(0).headers.get("Referer"));
        // pattern with a nested field
        JsonChannels.Result p = JsonChannels.parse(json, "https://cdn.example/live/{stream.id}/{slug}.m3u8");
        assertEquals(2, p.items.size());
        assertEquals("https://cdn.example/live/b1/bb.m3u8", p.items.get(1).url);
    }

    @Test
    public void missingPlaceholderIsReported() {
        JsonChannels.Result r = JsonChannels.parse("{\"channels\":[{\"name\":\"X\"},{\"name\":\"Y\",\"id\":7}]}",
                "https://h.example/{id}");
        assertEquals(1, r.items.size());
        assertEquals("https://h.example/7", r.items.get(0).url);
        assertEquals(1, r.skipped);
        assertEquals("{id}", JsonChannels.missingText(r));
        assertTrue(JsonChannels.looksLikeJson("\uFEFF  {\"a\":1}"));
        assertFalse(JsonChannels.looksLikeJson("#EXTM3U"));
    }

    @Test(expected = IllegalArgumentException.class)
    public void brokenJsonIsAnError() {
        JsonChannels.parse("{\"channels\": [", "");
    }

    @Test
    public void idLikePlaceholderFallsBackToTheKey() {
        JsonChannels.Result r = JsonChannels.parse("{\"channels\":{\"abc-tv\":{\"name\":\"ABC\"}}}",
                "https://play.example.net/{slug}");
        assertEquals(1, r.items.size());
        assertEquals("https://play.example.net/abc-tv", r.items.get(0).url);
        JsonChannels.Result none = JsonChannels.parse("{\"channels\":{\"abc-tv\":{\"name\":\"ABC\"}}}",
                "https://play.example.net/{token}");
        assertEquals(0, none.items.size());
        assertEquals("{token}", JsonChannels.missingText(none));
    }
}
