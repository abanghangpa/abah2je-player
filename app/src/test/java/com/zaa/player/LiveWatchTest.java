package com.zaa.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class LiveWatchTest {

    @Test
    public void dropsAreCountedOverTenMinutes() {
        LiveWatch w = new LiveWatch();
        assertEquals(1, w.addDrop(0));
        assertEquals(2, w.addDrop(4 * 60_000));     // a cut every few minutes: second drop, switch link
        assertEquals(3, w.addDrop(9 * 60_000));
        // the first drop is now more than 10 minutes old
        assertEquals(3, w.addDrop(11 * 60_000));
        w.clear();
        assertEquals(1, w.addDrop(12 * 60_000));
        assertEquals(2, LiveWatch.DROPS_BEFORE_SWITCH);
    }

    @Test
    public void reconnectBacksOffUpToTenSeconds() {
        assertEquals(1_000, LiveWatch.reconnectDelayMs(0));
        assertEquals(1_000, LiveWatch.reconnectDelayMs(1));
        assertEquals(2_000, LiveWatch.reconnectDelayMs(2));
        assertEquals(4_000, LiveWatch.reconnectDelayMs(3));
        assertEquals(8_000, LiveWatch.reconnectDelayMs(4));
        assertEquals(10_000, LiveWatch.reconnectDelayMs(5));
        assertEquals(10_000, LiveWatch.reconnectDelayMs(50));
    }

    @Test
    public void frozenOnlyAfterEightSecondsOfPlayingWithoutAFrame() {
        assertFalse(LiveWatch.isFrozen(10_000, 0, 0));          // not playing
        assertFalse(LiveWatch.isFrozen(10_000, 5_000, 1_000));  // a frame 5 s ago
        assertTrue(LiveWatch.isFrozen(10_000, 1_000, 1_000));   // 9 s without a frame
        // a pause or buffering resets the clock even if the last frame is old
        assertFalse(LiveWatch.isFrozen(10_000, 1_000, 6_000));
        assertTrue(LiveWatch.isFrozen(14_000, 1_000, 6_000));
    }

    @Test
    public void bufferMemoryFitsTheDevice() {
        int mb = 1024 * 1024;
        assertEquals(16 * mb, LiveWatch.targetBufferBytes(48));   // tiny heap: floor
        assertEquals(32 * mb, LiveWatch.targetBufferBytes(128));  // 1 GB stick
        assertEquals(64 * mb, LiveWatch.targetBufferBytes(256));
        assertEquals(128 * mb, LiveWatch.targetBufferBytes(1024)); // never above the usual 128 MB
        assertFalse(LiveWatch.timeOverSize(256));
        assertTrue(LiveWatch.timeOverSize(512));
    }
}
