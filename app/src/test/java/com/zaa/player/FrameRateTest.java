package com.zaa.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class FrameRateTest {

    // ── snap ──

    @Test
    public void snapToNearestStandard() {
        assertEquals(25f, FrameRate.snap(25.03f), 0f);
        assertEquals(29.97f, FrameRate.snap(29.95f), 0f);
        assertEquals(23.976f, FrameRate.snap(23.98f), 0f);
        assertEquals(50f, FrameRate.snap(50.03f), 0f);
        // 59.94 is checked before 60 and already within 1.5% of 60.1
        assertEquals(59.94f, FrameRate.snap(60.1f), 0f);
    }

    @Test
    public void snapLeavesNonStandardRatesAlone() {
        assertEquals(42f, FrameRate.snap(42f), 0f);
        assertEquals(144f, FrameRate.snap(144f), 0f);
    }

    // ── Estimator ──

    @Test
    public void estimatorFindsFrameRateFromSteadyTimestamps() {
        FrameRate.Estimator e = new FrameRate.Estimator();
        // 40000 us between frames = 25 fps; result appears after 40 deltas (41 adds)
        for (int i = 0; i < 40; i++) {
            assertFalse("no result yet at frame " + i, e.add(i * 40_000L));
        }
        assertTrue(e.add(40 * 40_000L));
        assertEquals(25f, e.result(), 0f);
    }

    @Test
    public void estimatorIgnoresBigJumps() {
        FrameRate.Estimator e = new FrameRate.Estimator();
        for (int i = 0; i < 20; i++) {
            e.add(i * 40_000L);
        }
        // a 10 s stall is not a frame delta
        e.add(20 * 40_000L + 10_000_000L);
        for (int i = 21; i <= 41; i++) {
            e.add(10_000_000L + i * 40_000L);
        }
        assertTrue(e.result() > 0);
        assertEquals(25f, e.result(), 0f);
    }

    @Test
    public void estimatorKeepsResultOnceFound() {
        FrameRate.Estimator e = new FrameRate.Estimator();
        for (int i = 0; i <= 40; i++) {
            e.add(i * 40_000L);
        }
        assertEquals(25f, e.result(), 0f);
        // later frames cannot change it
        assertTrue(e.add(1_000_000_000L));
        assertEquals(25f, e.result(), 0f);
    }

    // ── isMultiple ──

    @Test
    public void isMultipleMatchesIntegerRatios() {
        assertTrue(FrameRate.isMultiple(60f, 30f, 5));
        assertTrue(FrameRate.isMultiple(120f, 30f, 5));
        assertTrue(FrameRate.isMultiple(59.94f, 29.97f, 5));
        assertTrue(FrameRate.isMultiple(24f, 24f, 5));
    }

    @Test
    public void isMultipleRejectsNonMultiplesAndBadInput() {
        assertFalse(FrameRate.isMultiple(60f, 24f, 5));   // 2.5x
        assertFalse(FrameRate.isMultiple(50f, 59.94f, 5)); // below 1x
        assertFalse(FrameRate.isMultiple(0f, 30f, 5));
        assertFalse(FrameRate.isMultiple(60f, 0f, 5));
        assertFalse(FrameRate.isMultiple(240f, 30f, 5));   // k=8 > maxK=5
    }

    // ── pickMode ──

    private static final int[][] MODES = {
            {1, 1920, 1080, 24_000},  // 24 Hz
            {2, 1920, 1080, 50_000},  // 50 Hz
            {3, 1920, 1080, 60_000},  // 60 Hz
            {4, 3840, 2160, 24_000},  // 4K 24 Hz
    };

    @Test
    public void pickModeReturnsMinusOneWhenAlreadySmooth() {
        // 30 fps is already a clean multiple of 60 Hz
        assertEquals(-1, FrameRate.pickMode(30f, MODES, 1920, 1080, 60f));
    }

    @Test
    public void pickModeFindsMatchingRefreshRate() {
        // 24 fps on 60 Hz judders; the 24 Hz mode is the only exact match
        assertEquals(1, FrameRate.pickMode(24f, MODES, 1920, 1080, 60f));
    }

    @Test
    public void pickModePrefersComfyRefreshOverLow() {
        // 25 fps matches both 25-ish (none here) and 50 Hz; 50 Hz is preferred
        assertEquals(2, FrameRate.pickMode(25f, MODES, 1920, 1080, 60f));
    }

    @Test
    public void pickModeIgnoresOtherResolutions() {
        // only a 4K mode can do 24 Hz, but the current mode is 1080p: no switch
        int[][] fourKOnly = {{4, 3840, 2160, 24_000}};
        assertEquals(-1, FrameRate.pickMode(24f, fourKOnly, 1920, 1080, 30f));
    }

    @Test
    public void pickModeRejectsBadFrameRates() {
        assertEquals(-1, FrameRate.pickMode(0f, MODES, 1920, 1080, 60f));
        assertEquals(-1, FrameRate.pickMode(-24f, MODES, 1920, 1080, 60f));
    }
}
