package com.zaa.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.security.cert.CertificateNotYetValidException;

import javax.net.ssl.SSLHandshakeException;

import org.junit.Test;

public class WrongClockTest {

    @Test
    public void aDateBeforeTheAppWasBuiltIsWrong() {
        long year = 365L * 24 * 3600_000L;
        assertTrue(WrongClock.behind(0));
        assertTrue(WrongClock.behind(WrongClock.BUILT_AT - year));
        assertFalse(WrongClock.behind(WrongClock.BUILT_AT));
        assertFalse(WrongClock.behind(WrongClock.BUILT_AT + year));
        assertFalse(WrongClock.behind()); // built a moment ago
    }

    @Test
    public void aCertificateRefusedForItsDatesPointsAtTheClock() {
        SSLHandshakeException e = new SSLHandshakeException("Chain validation failed");
        e.initCause(new CertificateNotYetValidException());
        assertTrue(WrongClock.blamedFor(new IOException("couldn't download", e)));
        assertFalse(WrongClock.blamedFor(new SSLHandshakeException("no shared cipher")));
        assertFalse(WrongClock.blamedFor(null));
    }

    @Test
    public void anEmptyScreenIsNeverGivenUpOn() {
        assertEquals(3_000, LoadRetry.delayBefore(1, true));
        assertEquals(30_000, LoadRetry.delayBefore(3, true));
        assertEquals(LoadRetry.STEADY_MS, LoadRetry.delayBefore(4, true));
        assertEquals(LoadRetry.STEADY_MS, LoadRetry.delayBefore(400, true));
        assertEquals(-1, LoadRetry.delayBefore(4, false)); // the saved channels are on screen
    }
}
