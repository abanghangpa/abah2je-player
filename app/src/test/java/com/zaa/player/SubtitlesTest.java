package com.zaa.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.util.List;

public class SubtitlesTest {
    @Test
    public void asksByImdbNumberOnly() {
        String base = "https://addon.example/private-setup";
        assertEquals("https://opensubtitles-v3.strem.io/subtitles/movie/tt1375666.json",
                Subtitles.listUrl(Stremio.streamRef(base, "movie", "tt1375666")));
        assertEquals("https://opensubtitles-v3.strem.io/subtitles/series/tt0944947%3A1%3A2.json",
                Subtitles.listUrl(Stremio.streamRef(base, "series", "tt0944947:1:2")));
        assertNull(Subtitles.listUrl(Stremio.streamRef(base, "movie", "kitsu:12")));
        assertNull(Subtitles.listUrl(Stremio.streamRef(base, "tv", "tt1")));
        assertNull(Subtitles.listUrl("https://tv.example/stream/movie/tt1375666.json")); // a live channel
    }

    @Test
    public void readsSubRip() {
        List<Subtitles.Line> l = Subtitles.parse("\uFEFF1\r\n00:00:01,000 --> 00:00:02,500\r\n<i>Hello</i>\r\nthere\r\n\r\n"
                + "2\r\n00:00:02,000 --> 00:00:04,000 X1:1\r\n{\\an8}Up &amp; away\r\n\r\n"
                + "3\r\n01:00:00,5 --> 01:00:01,000\r\n5 < 6\r\n");
        assertEquals(3, l.size());
        assertEquals("", Subtitles.at(l, 999));
        assertEquals("Hello\nthere", Subtitles.at(l, 1000));
        assertEquals("Hello\nthere\nUp & away", Subtitles.at(l, 2200));
        assertEquals("Up & away", Subtitles.at(l, 2500));
        assertEquals("", Subtitles.at(l, 4000));
        assertEquals("5 < 6", Subtitles.at(l, 3_600_500));
        assertEquals("", Subtitles.at(l, -5));
    }

    @Test
    public void readsWebVttAndRefusesTheRest() {
        assertEquals("Hi", Subtitles.at(Subtitles.parse("WEBVTT\n\n00:01.000 --> 00:02.000 align:start\nHi"), 1500));
        assertTrue(Subtitles.parse("<html><body>Not found</body></html>").isEmpty());
        assertTrue(Subtitles.parse("").isEmpty());
    }

    @Test
    public void likeliestVersionFirst() throws Exception {
        List<Subtitles.Sub> all = Subtitles.parseList(new JSONObject("{\"subtitles\":["
                + sub("eng", "Film.2020.HDCAM.x264-ONE", "ONE") + "," + sub("eng", "Film.2020.EXTENDED.1080p.BluRay-TWO", "TWO") + ","
                + sub("eng", "Film.2020.1080p.BluRay.x264-SIX", "SIX") + "," + sub("eng", "Film.2020.720p.WEB-DL-SIX", "SIX") + ","
                + sub("may", "Film.2020.1080p.BluRay-SIX", "SIX") + ",{\"lang\":\"eng\",\"url\":\"http://plain.example/1\"}]}"));
        assertEquals(5, all.size());
        assertEquals("Film.2020.1080p.BluRay.x264-SIX", Subtitles.ranked(all, "en", "Film 2020 1080p BluRay x265-SIX").get(0).release);
        assertEquals("Film.2020.720p.WEB-DL-SIX", Subtitles.ranked(all, "en", "Film.2020.2160p.AMZN.WEBRip-ABC").get(0).release);
        assertEquals("Film.2020.EXTENDED.1080p.BluRay-TWO", Subtitles.ranked(all, "en", "Film Extended BDRip").get(0).release);
        assertEquals("nothing to go by: the service's own order", "Film.2020.HDCAM.x264-ONE", Subtitles.ranked(all, "en", "").get(0).release);
        assertEquals(1, Subtitles.ranked(all, "ms", "").size());
        assertEquals("Malay", Subtitles.languageName("ms"));
    }

    private static String sub(String lang, String release, String group) {
        return "{\"lang\":\"" + lang + "\",\"url\":\"https://s.example/" + release + "\",\"movieReleaseName\":\"" + release
                + "\",\"releaseGroup\":\"" + group + "\",\"subtitleFileName\":\"" + release + ".srt\"}";
    }
}
