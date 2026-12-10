package com.zaa.player;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ShowMatchTest {

    private static void same(String a, String b) {
        assertTrue(a + " / " + b, ShowMatch.sameShow(a, b));
    }

    private static void apart(String a, String b) {
        assertTrue(a + " / " + b, !ShowMatch.sameShow(a, b));
    }

    @Test
    public void sameChannelUnderTwoNames() {
        same("TV2", "TV2 (Malaysia) (1080p)");
        same("TV OKEY", "Okey (1080p)");
        same("ABC News Australia", "ABC News (Australia) (720p)");
        same("DidikTv KPM", "https://linearjitp-playback.astro.com.my/dash-wv/linear/707/default_primary.mpd");
    }

    @Test
    public void differentChannelsOnOneLink() {
        apart("TVRI KALIMANTAN TENGAH", "TVRI KALIMANTAN TIMUR");
        apart("CNBC World", "CNBC UK (1080p)");
    }

    @Test
    public void sameMatchFromTwoLists() {
        same("[Snooker] Snooker Shoot-Out (FAWA)", "Snooker Shoot-Out [3:00 PM ET]");
        same("[English Championship] Derby County vs Bristol City (FAWA)", "Derby County vs Bristol City - CH 1 [3:45 PM ET]");
        same("[UEFA Champions League] PSV vs Atlético Madrid | ESPN 5 | OP2 (TVF90)",
                "[UEFA Champions League] PSV vs Atlético Madrid | ESPN 5 | OP3 (TVF90)");
        same("[Football] Arsenal vs. Real Madrid 2 (SPRTSBITE)", "[Football] Arsenal vs. Real Madrid 5 (SPRTSBITE)");
        same("[Spanish Liga F Women] Sevilla FC W vs Granada CF W (FAWA)", "Sevilla FC W vs Granada CF W [3:00 PM ET]");
    }

    @Test
    public void placeholderLinkForSeveralEvents() {
        apart("The Show Before the Show - Dec 10 (2:00 PM EST) EST", "FURY vs JOSHUA - Dec 11 (12:30 PM EST) EST");
        apart("FURY vs JOSHUA - Dec 11 (12:30 PM EST) EST", "PFL MENA 12: Al Khobar - Dec 12 (10:00 AM EST) EST");
        apart("New York Knicks vs Charlotte Hornets - Dec 10 (7:00 PM EST) EST",
                "Chicago Bulls vs Orlando Magic - Dec 10 (7:00 PM EST) EST");
    }

    @Test
    public void oneFeedShowingDifferentMatches() {
        apart("[Champions League] Arsenal vs Real Madrid | ESPN (STRMXHD)",
                "[Champions League] Real Betis vs Como | ESPN (STRMXHD)");
    }
}
