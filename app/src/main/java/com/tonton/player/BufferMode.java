package com.tonton.player;

/**
 * Buffer presets. For live TV the buffer can only hold video that has already been published,
 * so "more buffer" also means watching a bit further behind live (targetOffsetMs).
 */
public final class BufferMode {

    public static final int FAST = 0;
    public static final int BALANCED = 1;
    public static final int STABLE = 2;

    public static final String[] NAMES = {"Fast start", "Balanced", "Stable (weak connection)"};
    public static final String[] DESCRIPTIONS = {
            "Starts quickest, closest to live. Best on strong Wi-Fi.",
            "Good mix of quick start and smooth playback.",
            "Keeps much more video in reserve and plays ~30s behind live, so short drops don't interrupt."};

    /** {minBufferMs, maxBufferMs, bufferForPlaybackMs, bufferAfterRebufferMs, liveTargetOffsetMs(-1 = stream default)} */
    private static final int[][] VALUES = {
            {8_000, 30_000, 1_500, 3_000, -1},
            {20_000, 60_000, 2_500, 6_000, -1},
            {45_000, 150_000, 5_000, 12_000, 30_000}};

    /** Quiet retries per video piece before an error is shown. */
    private static final int[] SEGMENT_RETRIES = {3, 6, 10};

    /** Share of measured bandwidth the player may use (lower = drops quality earlier). */
    private static final float[] BANDWIDTH_FRACTION = {0.75f, 0.7f, 0.5f};
    /** Wait this long on good bandwidth before stepping quality up. */
    private static final int[] MIN_BEFORE_UPGRADE_MS = {8_000, 10_000, 20_000};
    /** Bitrate the player assumes before it has measured anything (start low in Stable). */
    private static final long[] INITIAL_BITRATE = {4_000_000L, 2_000_000L, 800_000L};

    public static float bandwidthFraction(int m) { return BANDWIDTH_FRACTION[clamp(m)]; }
    public static int minBeforeUpgradeMs(int m) { return MIN_BEFORE_UPGRADE_MS[clamp(m)]; }
    public static long initialBitrate(int m) { return INITIAL_BITRATE[clamp(m)]; }

    private BufferMode() {}

    public static int clamp(int mode) {
        return mode < FAST || mode > STABLE ? BALANCED : mode;
    }

    public static int minBufferMs(int m) { return VALUES[clamp(m)][0]; }
    public static int maxBufferMs(int m) { return VALUES[clamp(m)][1]; }
    public static int playbackMs(int m) { return VALUES[clamp(m)][2]; }
    public static int rebufferMs(int m) { return VALUES[clamp(m)][3]; }
    public static int liveOffsetMs(int m) { return VALUES[clamp(m)][4]; }
    public static int segmentRetries(int m) { return SEGMENT_RETRIES[clamp(m)]; }
}
