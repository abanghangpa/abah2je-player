package com.tonton.player;

import java.util.Arrays;

/** Frame-rate measurement and display refresh-rate matching (pure Java). */
public final class FrameRate {

    private static final float[] STANDARD = {23.976f, 24f, 25f, 29.97f, 30f, 47.952f, 48f, 50f, 59.94f, 60f};

    private FrameRate() {}

    /** Collects frame timestamps and works out the stream's real frame rate. */
    public static final class Estimator {
        private static final int SAMPLES = 40;
        private final long[] deltas = new long[SAMPLES];
        private int count;
        private long lastUs = -1;
        private float result;

        /** @return true once a result is available */
        public synchronized boolean add(long presentationTimeUs) {
            if (result > 0) return true;
            if (lastUs >= 0) {
                long d = presentationTimeUs - lastUs;
                if (d > 4_000 && d < 200_000) deltas[count++] = d; // 5–250 fps, skip jumps
            }
            lastUs = presentationTimeUs;
            if (count >= SAMPLES) {
                long[] copy = Arrays.copyOf(deltas, count);
                Arrays.sort(copy);
                result = snap(1_000_000f / copy[count / 2]);
                return true;
            }
            return false;
        }

        public synchronized float result() {
            return result;
        }
    }

    /** 25.03 -> 25, 29.95 -> 29.97 (within 1.5%); otherwise unchanged. */
    public static float snap(float fps) {
        for (float s : STANDARD) if (Math.abs(fps - s) / s < 0.015f) return s;
        return fps;
    }

    /**
     * Picks the display mode that shows this frame rate without judder.
     *
     * @param modes each {modeId, width, height, refreshRate*1000}
     * @return mode id, or -1 when there's no better mode than the current one
     */
    public static int pickMode(float fps, int[][] modes, int curW, int curH, float curRefresh) {
        if (fps <= 0) return -1;
        if (isMultiple(curRefresh, fps, 5)) return -1; // already smooth (e.g. 30fps on 120Hz)
        int best = -1;
        float bestRefresh = 0;
        for (int[] m : modes) {
            if (m[1] != curW || m[2] != curH) continue;
            float r = m[3] / 1000f;
            if (!isMultiple(r, fps, 3)) continue;
            // prefer ~50/60Hz over 24/25Hz (less flicker) and over very high rates
            boolean comfy = r >= 47f && r <= 61f;
            boolean bestComfy = bestRefresh >= 47f && bestRefresh <= 61f;
            if (best == -1 || (comfy && !bestComfy) || (comfy == bestComfy && r < bestRefresh)) {
                best = m[0];
                bestRefresh = r;
            }
        }
        return best;
    }

    static boolean isMultiple(float refresh, float fps, int maxK) {
        if (refresh <= 0 || fps <= 0) return false;
        float ratio = refresh / fps;
        int k = Math.round(ratio);
        return k >= 1 && k <= maxK && Math.abs(ratio - k) < 0.012f * k;
    }
}
