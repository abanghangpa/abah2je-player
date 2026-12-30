package com.zaa.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class RemoteTrailTest {

    private static boolean press(RemoteTrail t, String keys, String where) {
        boolean stuck = false;
        for (char k : keys.toCharArray()) stuck = t.pressed(k, where);
        return stuck;
    }

    @Test
    public void pressingEverySideWithoutMovingIsStuck() {
        assertFalse(press(new RemoteTrail(), "DDURL", "channels#0"));
        assertTrue(press(new RemoteTrail(), "DDURLD", "channels#0"));
        assertTrue(press(new RemoteTrail(), "DDURLD", "nothing"));
    }

    @Test
    public void theEndOfAListIsNotStuck() {
        assertFalse(press(new RemoteTrail(), "DDDDDDDDDDDD", "channels#40"));
        assertFalse(press(new RemoteTrail(), "DRDRDRDRDR", "channels#40"));
    }

    @Test
    public void movingOrOpeningSomethingStartsAgain() {
        RemoteTrail t = new RemoteTrail();
        press(t, "DDURL", "channels#0");
        assertFalse(t.pressed('D', "channels#1"));
        press(t, "URLD", "channels#1");
        assertFalse(t.pressed('O', "channels#1"));
        assertFalse(press(t, "UDLRU", "channels#1"));
        assertTrue(t.pressed('D', "channels#1"));
    }

    @Test
    public void onlyTheLastPressesAreKept() {
        RemoteTrail t = new RemoteTrail();
        assertEquals("no presses", t.toString());
        press(t, "UUUUUUUUUUUUUUUUUUUU", "groups#0");
        press(t, "DB", "groups#0");
        assertEquals(12, t.toString().split(", ").length);
        assertTrue(t.toString().endsWith("D groups#0, B groups#0"));
        assertEquals(22, t.total());
    }
}
