package com.zaa.player;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Which torrent to start with: one this device can play, of a size that plays without stopping, that the
 * most people share. Reads what add-ons write about a torrent ("👤 378 💾 1.86 GB", "👥 20 seeders", x265…).
 * Pure Java so the rules can be unit-tested.
 */
final class TorrentPick {
    /** What this device can do. */
    static final class Fit {
        /** The tallest picture worth fetching, in lines. */
        int maxHeight = 1080;
        boolean hevc = true, av1 = true;
        /** HEVC with 10 bits a colour, which HDR needs too. */
        boolean hevc10 = true;
        long freeBytes = Long.MAX_VALUE;
        /** Can a film that's bigger than that be played in sections? */
        boolean sections;
    }

    /** Bigger files need a faster connection than many homes, and many sharers, have. */
    private static final long EASY_BYTES = 5_000_000_000L;
    private static final int ENOUGH_PER_GB = 60;
    private static final long SPARE_BYTES = 300L << 20;

    private static final Pattern SHARERS = Pattern.compile("(?:👤|👥|🌱|seed(?:er)?s?\\s*:)\\s*(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern SHARERS_AFTER = Pattern.compile("(\\d+)\\s*seed(?:er)?s?\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern SIZE = Pattern.compile("(?:💾|📦)\\s*([\\d.]+)\\s*([GM])i?B", Pattern.CASE_INSENSITIVE);
    private static final Pattern HEIGHT = Pattern.compile("\\b(2160|1440|1080|720|576|480)[pi]\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern UHD = Pattern.compile("\\b(4k|uhd)", Pattern.CASE_INSENSITIVE);
    private static final Pattern HEVC = Pattern.compile("\\b(x\\.?265|h\\.?265|hevc)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern TEN_BIT = Pattern.compile("\\b(10.?bits?|hdr(10)?|dv|dolby.?vision)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern AV1 = Pattern.compile("\\bav1\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern POOR = Pattern.compile("\\b(cam|camrip|hdcam|telesync|hdts|telecine|3d|hi10p)\\b", Pattern.CASE_INSENSITIVE);

    final Channel link;
    /** How many share it, or -1 when the add-on didn't say. */
    final int sharers;
    final long size;
    final int height;
    private final boolean hevc, hevc10, av1, poor;

    /** @param size the file's size when the add-on gave it, else 0 */
    TorrentPick(Channel link, String about, long size) {
        this.link = link;
        Matcher m = SHARERS.matcher(about);
        if (!m.find()) m = SHARERS_AFTER.matcher(about);
        sharers = m.reset().find() ? number(m.group(1)) : -1;
        long said = 0;
        Matcher s = SIZE.matcher(about);
        if (size <= 0 && s.find()) {
            try {
                said = (long) (Double.parseDouble(s.group(1)) * (s.group(2).equalsIgnoreCase("G") ? 1e9 : 1e6));
            } catch (NumberFormatException ignored) {
            }
        }
        this.size = size > 0 ? size : said;
        Matcher h = HEIGHT.matcher(about);
        height = h.find() ? number(h.group(1)) : UHD.matcher(about).find() ? 2160 : 0;
        hevc = HEVC.matcher(about).find();
        av1 = AV1.matcher(about).find();
        hevc10 = !av1 && TEN_BIT.matcher(about).find();
        poor = POOR.matcher(about).find();
    }

    private static int number(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return Integer.MAX_VALUE;
        }
    }

    /** 0 suits the device, 1 may stop or look poor, 2 can't play here. */
    int tier(Fit fit) {
        if ((hevc || hevc10) && !fit.hevc || hevc10 && !fit.hevc10 || av1 && !fit.av1 || !fit.sections && size > 0 && size + SPARE_BYTES > fit.freeBytes) return 2;
        return poor || height > fit.maxHeight || size > EASY_BYTES ? 1 : 0;
    }

    /**
     * How well the sharers can keep up with the film: how many there are for each GB of it. Past a point more
     * don't help, and the better picture wins.
     */
    private long supply() {
        if (sharers < 0) return -1;
        double gb = size > 0 ? Math.max(0.3, size / 1e9) : 2;
        return Math.round(Math.min(ENOUGH_PER_GB, sharers / gb));
    }

    /** Best first; those that are equal stay in the add-on's order. */
    static List<Channel> order(List<TorrentPick> all, Fit fit) {
        List<TorrentPick> sorted = new ArrayList<>(all);
        java.util.Collections.sort(sorted, (a, b) -> {
            int t = Integer.compare(a.tier(fit), b.tier(fit));
            if (t == 0) t = Long.compare(b.supply(), a.supply());
            if (t == 0) t = Integer.compare(b.height, a.height);
            return t != 0 ? t : Integer.compare(b.sharers, a.sharers);
        });
        List<Channel> out = new ArrayList<>();
        for (TorrentPick p : sorted) out.add(p.link);
        return out;
    }

    /**
     * Seconds of film to have here before playing starts, so that it doesn't stop again soon.
     *
     * @param rate bytes a second arriving now
     * @param perSecond bytes a second the film uses
     * @param again it has already stopped once
     */
    static int secondsAhead(long rate, long perSecond, boolean again) {
        int s = rate * 2 >= perSecond * 3 ? 8 : rate >= perSecond ? 15 : 40;
        return again ? s * 2 : s;
    }
}
