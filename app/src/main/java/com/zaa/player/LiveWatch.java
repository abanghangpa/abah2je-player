package com.zaa.player;

import java.util.ArrayDeque;

/**
 * Keeps a live channel going when its stream drops or its picture freezes.
 *
 * A plain live .ts link is one endless download: when the server closes it (a shared link
 * whose MAC is taken over by another viewer, a server restart) the player sees "the end" and
 * would sit on the last frame. And some streams keep "playing" while no new frame arrives.
 * Both count as a drop: reconnect quickly, and after a second drop within 10 minutes move to another
 * link of the same channel. Pure Java so the rules can be unit-tested.
 */
final class LiveWatch {

    /** Drops are counted over this window: a link that cuts every few minutes is a bad link. */
    static final long WINDOW_MS = 10 * 60_000;
    /** This many drops inside the window: move to another link of the channel. */
    static final int DROPS_BEFORE_SWITCH = 2;
    /** No new video frame for this long while playing = frozen picture. */
    static final long FROZEN_MS = 8_000;
    /** How often the frozen-picture check runs. */
    static final long CHECK_EVERY_MS = 2_000;

    private final ArrayDeque<Long> drops = new ArrayDeque<>();

    /** Records a drop at {@code now} (elapsed ms) and returns the drops in the last 10 minutes. */
    int addDrop(long now) {
        drops.addLast(now);
        while (!drops.isEmpty() && now - drops.peekFirst() > WINDOW_MS) drops.removeFirst();
        return drops.size();
    }

    void clear() {
        drops.clear();
    }

    /** 1 s for the first drop, then 2 s, 4 s, 8 s, never more than 10 s. */
    static long reconnectDelayMs(int dropsInWindow) {
        int n = Math.max(1, Math.min(dropsInWindow, 5));
        return Math.min(10_000L, 1_000L << (n - 1));
    }

    /**
     * Frozen when no frame has been shown for {@link #FROZEN_MS}, counting only time spent
     * playing (a pause or a buffering spinner resets {@code playingSince}).
     */
    static boolean isFrozen(long now, long lastFrameAt, long playingSince) {
        return playingSince > 0 && now - Math.max(lastFrameAt, playingSince) >= FROZEN_MS;
    }

    /**
     * Buffer memory limit for this device: a quarter of the app's memory allowance, at most the
     * player's usual 128 MB and at least 16 MB. Long buffers of HD video on a 1 GB stick
     * otherwise fill its memory and freeze playback.
     */
    static int targetBufferBytes(int heapMb) {
        long bytes = (long) Math.max(heapMb, 64) * 1024 * 1024 / 4;
        return (int) Math.max(16L * 1024 * 1024, Math.min(128L * 1024 * 1024, bytes));
    }

    /** Only devices with plenty of memory may keep the full time buffer whatever its size. */
    static boolean timeOverSize(int heapMb) {
        return heapMb >= 384;
    }
}
