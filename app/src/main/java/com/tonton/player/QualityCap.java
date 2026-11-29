package com.tonton.player;

/** Highest video quality the player may pick when a stream offers several. */
public final class QualityCap {

    public static final int AUTO = 0;
    public static final int MAX_1080 = 1;
    public static final int MAX_720 = 2;
    public static final int DATA_SAVER = 3;

    public static final int DEFAULT = DATA_SAVER;

    public static final String[] NAMES = {"Auto", "Max 1080p", "Max 720p", "Data saver (480p)"};
    public static final String[] DESCRIPTIONS = {
            "Best quality your connection can handle.",
            "Full HD at most.",
            "HD at most. Good for phones and slower connections.",
            "Lowest data use. Single-quality streams still play at their own quality."};

    private static final int[] MAX_HEIGHT = {Integer.MAX_VALUE, 1080, 720, 480};

    private QualityCap() {}

    public static int clamp(int cap) {
        return cap < AUTO || cap > DATA_SAVER ? DEFAULT : cap;
    }

    public static int maxHeight(int cap) {
        return MAX_HEIGHT[clamp(cap)];
    }

    /**
     * Info line: "Data saver (480p) · playing 480p (up to 1080p available)" or
     * "Auto · single-quality stream (720p)".
     */
    public static String describe(int cap, int playingHeight, int maxAvailable, int variants) {
        StringBuilder b = new StringBuilder(NAMES[clamp(cap)]).append(" · ");
        if (variants <= 1) {
            b.append("single-quality stream");
            if (playingHeight > 0) b.append(" (").append(playingHeight).append("p)");
            return b.toString();
        }
        if (playingHeight > 0) b.append("playing ").append(playingHeight).append('p');
        else b.append("adaptive");
        if (maxAvailable > 0) b.append(" (up to ").append(maxAvailable).append("p available)");
        return b.toString();
    }
}
