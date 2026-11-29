package com.tonton.player;

import java.util.Locale;
import java.util.regex.Pattern;

/** Video quality tiers, from a measured resolution or guessed from the channel name. */
public final class Quality {

    public static final String UHD = "4K";
    public static final String FHD = "Full HD";
    public static final String HD = "HD";
    public static final String SD = "SD";

    /** Display order of the quality groups. */
    public static final String[] ORDER = {UHD, FHD, HD, SD};

    private static final Pattern NAME_4K = Pattern.compile("(?i)(^|[^a-z0-9])(4k|uhd|2160p?)([^a-z0-9]|$)");
    private static final Pattern NAME_FHD = Pattern.compile("(?i)(^|[^a-z0-9])(fhd|full ?hd|1080[pi]?)([^a-z0-9]|$)");
    private static final Pattern NAME_HD = Pattern.compile("(?i)(^|[^a-z0-9])(hd|720p?)([^a-z0-9]|$)");
    private static final Pattern NAME_SD = Pattern.compile("(?i)(^|[^a-z0-9])(sd|480p?|576p?|360p?)([^a-z0-9]|$)");

    private Quality() {}

    /** Tier for a measured video height in pixels, or null when unknown. */
    public static String fromHeight(int height) {
        if (height <= 0) return null;
        if (height >= 1600) return UHD;
        if (height >= 1000) return FHD;
        if (height >= 700) return HD;
        return SD;
    }

    /** Best guess from the channel name ("CNN HD", "Sky Sports 4K", "TV3 1080p"), or null. */
    public static String fromName(String name) {
        if (name == null) return null;
        if (NAME_4K.matcher(name).find()) return UHD;
        if (NAME_FHD.matcher(name).find()) return FHD;
        if (NAME_HD.matcher(name).find()) return HD;
        if (NAME_SD.matcher(name).find()) return SD;
        return null;
    }

    /** Short badge text for the channel list. */
    public static String badge(String tier) {
        if (tier == null) return "";
        switch (tier) {
            case UHD: return "4K";
            case FHD: return "FHD";
            case HD: return "HD";
            default: return "SD";
        }
    }

    /** "1920×1080 · Full HD · 50fps · 4.2 Mbps" (parts that are unknown are left out). */
    public static String describe(int width, int height, float fps, int bitrate) {
        StringBuilder b = new StringBuilder();
        if (width > 0 && height > 0) {
            b.append(width).append('×').append(height).append(" · ").append(fromHeight(height));
        }
        if (fps > 0) {
            if (b.length() > 0) b.append(" · ");
            b.append(Math.round(fps)).append("fps");
        }
        if (bitrate > 0) {
            if (b.length() > 0) b.append(" · ");
            b.append(String.format(Locale.US, "%.1f Mbps", bitrate / 1_000_000f));
        }
        return b.toString();
    }
}
