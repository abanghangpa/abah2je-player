package com.zaa.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

import org.junit.Test;

public class LoadRetryTest {

    @Test
    public void triesThreeMoreTimesWithGrowingWaits() {
        assertEquals(3_000, LoadRetry.delayBefore(1));
        assertEquals(10_000, LoadRetry.delayBefore(2));
        assertEquals(30_000, LoadRetry.delayBefore(3));
        assertEquals(-1, LoadRetry.delayBefore(4));
        assertEquals(-1, LoadRetry.delayBefore(0));
    }

    @Test
    public void networkTroubleIsRetried() {
        assertTrue(LoadRetry.worthRetrying(new UnknownHostException("raw.githubusercontent.com")));
        assertTrue(LoadRetry.worthRetrying(new SocketTimeoutException("timeout")));
        assertTrue(LoadRetry.worthRetrying(new IOException("Couldn't download the picked lists")));
        assertTrue(LoadRetry.worthRetrying(new Http.HttpError(503, null)));
        assertTrue(LoadRetry.worthRetrying(new Http.HttpError(429, null)));
    }

    @Test
    public void answersThatWontChangeAreNotRetried() {
        assertFalse(LoadRetry.worthRetrying(null));
        assertFalse(LoadRetry.worthRetrying(new IllegalStateException("bug")));
        assertFalse(LoadRetry.worthRetrying(new IOException("No channels found in this playlist")));
        assertFalse(LoadRetry.worthRetrying(new IOException("That link doesn't return JSON")));
        assertFalse(LoadRetry.worthRetrying(new Http.HttpError(404, null)));
        assertFalse(LoadRetry.worthRetrying(new Http.HttpError(403, null)));
    }
}
