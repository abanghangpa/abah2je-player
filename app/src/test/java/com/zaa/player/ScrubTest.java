package com.zaa.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ScrubTest {
    private static final long HOUR = 3_600_000;

    @Test
    public void pressesAddUpFromWhereItStarted() {
        Scrub s = new Scrub();
        assertEquals(70_000, s.step(1, 0, 60_000, HOUR));
        // the film played on meanwhile: that doesn't count twice
        assertEquals(80_000, s.step(1, 0, 61_000, HOUR));
        assertEquals(70_000, s.step(-1, 0, 62_000, HOUR));
        assertEquals(70_000, s.take());
        assertFalse(s.active());
        assertEquals(-1, s.take());
    }

    @Test
    public void holdingGoesFaster() {
        Scrub s = new Scrub();
        for (int i = 0; i <= Scrub.FAST_AFTER; i++) s.step(1, i, 0, HOUR);
        long slow = s.target();
        assertEquals((Scrub.FAST_AFTER + 1) * Scrub.STEP_MS, slow);
        assertEquals(slow + Scrub.FAST_STEP_MS, s.step(1, Scrub.FAST_AFTER + 1, 0, HOUR));
    }

    @Test
    public void staysInsideTheFilm() {
        Scrub s = new Scrub();
        assertEquals(0, s.step(-1, 0, 4_000, HOUR));
        assertTrue(s.active());
        assertEquals(HOUR - 5_000, s.to(HOUR + 1, HOUR));
        assertEquals(0, s.to(10, 1_000));
    }

    @Test
    public void timeLeftFollowsTheSpeed() {
        assertEquals(HOUR, Scrub.realTimeLeft(HOUR, 2 * HOUR, 1f));
        assertEquals(HOUR / 2, Scrub.realTimeLeft(HOUR, 2 * HOUR, 2f));
        assertEquals(0, Scrub.realTimeLeft(3 * HOUR, 2 * HOUR, 1f));
    }
}
