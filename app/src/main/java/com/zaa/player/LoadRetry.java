package com.zaa.player;

import java.io.IOException;

/**
 * When a playlist download fails, try again a few times before giving up: a TV box often starts
 * the app before its Wi-Fi is fully up, and servers drop the odd request. Pure Java so the rules
 * can be unit-tested.
 */
final class LoadRetry {

    /** Wait before the 2nd, 3rd and 4th try. */
    static final long[] DELAYS_MS = {3_000, 10_000, 30_000};

    /** After those, while there's nothing to show: how often it's tried again. */
    static final long STEADY_MS = 60_000;

    private LoadRetry() {}

    /** Like {@link #delayBefore(int)}, but a playlist with nothing to show ({@code empty}) is never given up on. */
    static long delayBefore(int triesSoFar, boolean empty) {
        return empty && triesSoFar > DELAYS_MS.length ? STEADY_MS : delayBefore(triesSoFar);
    }

    /** Waiting {@link #DELAYS_MS}[tries] before try {@code tries + 1}, or -1: no more tries. */
    static long delayBefore(int triesSoFar) {
        return triesSoFar >= 1 && triesSoFar <= DELAYS_MS.length ? DELAYS_MS[triesSoFar - 1] : -1;
    }

    /**
     * Only network trouble is worth another try. A refused access code, a missing playlist (HTTP 4xx)
     * or a list with no channels will say the same again.
     */
    static boolean worthRetrying(Throwable e) {
        if (e == null || !(e instanceof IOException)) return false;
        if (e.getClass().getSimpleName().equals("AccessDenied")) return false;
        if (e instanceof Http.HttpError) {
            int code = ((Http.HttpError) e).code;
            return code == 408 || code == 429 || code >= 500;
        }
        String m = e.getMessage() == null ? "" : e.getMessage();
        return !(m.startsWith("No channels found") || m.startsWith("No lists picked")
                || m.contains("doesn't return JSON"));
    }
}
