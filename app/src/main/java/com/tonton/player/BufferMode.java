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
