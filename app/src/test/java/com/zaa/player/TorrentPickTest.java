package com.zaa.player;

import static org.junit.Assert.assertEquals;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

public class TorrentPickTest {
    private static TorrentPick pick(String about, long size) {
        return new TorrentPick(new Channel(about, "magnet:?" + about.hashCode(), "", "", null,
                Collections.<String, String>emptyMap()), about, size);
    }

    @Test
    public void readsWhatAddonsWrite() {
        TorrentPick p = pick("Torrentio\n1080p\nThe.Film.1999.1080p.x265\n👤 886 💾 1.86 GB ⚙️ YTS", 0);
        assertEquals(886, p.sharers);
        assertEquals(1_860_000_000L, p.size);
        assertEquals(1080, p.height);
        p = pick("[P2P] Meteor\n2160p\n📄 The.Film.mkv\n💾 54.28 GiB   👥 20 seeders", 7);
        assertEquals(20, p.sharers);
        assertEquals(7, p.size);
        assertEquals(2160, p.height);
        assertEquals(41, pick("Film 720p 41 seeds", 0).sharers);
        assertEquals(2160, pick("Peerflix 4K", 0).height);
        p = pick("Comet The Film 1999", 0);
        assertEquals(-1, p.sharers);
        assertEquals(0, p.size);
        assertEquals(0, p.height);
    }

    @Test
    public void mostSharedThatSuitsTheDeviceComesFirst() {
        TorrentPick.Fit fit = new TorrentPick.Fit();
        fit.av1 = false;
        fit.freeBytes = 20_000_000_000L;
        List<TorrentPick> all = new ArrayList<>();
        for (String s : new String[]{"4K 👤 900 💾 15 GB", "1080p AV1 👤 800 💾 2 GB", "1080p 👤 5 💾 2 GB",
                "2160p 👤 999 💾 50 GB", "1080p 👤 300 💾 2 GB", "720p CAM 👤 950 💾 1 GB", "1080p unknown"}) all.add(pick(s, 0));
        StringBuilder order = new StringBuilder();
        for (Channel c : TorrentPick.order(all, fit)) order.append(c.name.replaceAll(" 💾.*", "")).append(" | ");
        assertEquals("1080p 👤 300 | 1080p 👤 5 | 1080p unknown | 4K 👤 900 | 720p CAM 👤 950 | 1080p AV1 👤 800 | 2160p 👤 999 | ",
                order.toString());
    }

    @Test
    public void tenBitNeedsADecoderForIt() {
        TorrentPick.Fit fit = new TorrentPick.Fit();
        fit.hevc10 = false;
        assertEquals(2, pick("1080p x265 10bit 👤 9", 0).tier(fit));
        assertEquals(2, pick("1080p HEVC 10-bit 👤 9", 0).tier(fit));
        assertEquals(2, pick("1080p HDR10 👤 9", 0).tier(fit));
        assertEquals(2, pick("1080p DV 👤 9", 0).tier(fit));
        assertEquals(0, pick("1080p x265 👤 9", 0).tier(fit));
        assertEquals(0, pick("1080p x264 DVDRip HDRip 👤 9", 0).tier(fit));
        assertEquals(0, pick("1080p x265 10bit 👤 9", 0).tier(new TorrentPick.Fit()));
    }

    @Test
    public void sharersAreWeighedAgainstTheSize() {
        List<TorrentPick> all = new ArrayList<>();
        for (String s : new String[]{"720p 👤 900 💾 1 GB", "1080p A 👤 100 💾 4.5 GB", "1080p B 👤 90 💾 2 GB",
                "1080p C 👤 300 💾 2 GB"}) all.add(pick(s, 0));
        StringBuilder order = new StringBuilder();
        for (Channel c : TorrentPick.order(all, new TorrentPick.Fit())) order.append(c.name, 0, 7).append('|');
        assertEquals("1080p C|720p 👤|1080p B|1080p A|", order.toString());
    }

    @Test
    public void slowerTorrentsLoadFurtherAheadFirst() {
        assertEquals(8, TorrentPick.secondsAhead(1500, 1000, false));
        assertEquals(15, TorrentPick.secondsAhead(1000, 1000, false));
        assertEquals(40, TorrentPick.secondsAhead(400, 1000, false));
        assertEquals(16, TorrentPick.secondsAhead(9000, 1000, true));
    }
}
