package com.zaa.player;

/** Moving through a film with the arrows: works out where to land, so the player jumps once, not at every press. */
final class Scrub {
    static final long STEP_MS = 10_000, FAST_STEP_MS = 30_000;
    /** Held this many repeats, the steps get bigger. */
    static final int FAST_AFTER = 12;

    private long target = -1;

    boolean active() {
        return target >= 0;
    }

    long target() {
        return target;
    }

    /** One press (repeat 0) or one repeat of a held arrow. direction: -1 or 1. Returns where it would land. */
    long step(int direction, int repeat, long position, long duration) {
        return to((active() ? target : position) + direction * (repeat > FAST_AFTER ? FAST_STEP_MS : STEP_MS), duration);
    }

    /** Never past the end: the last seconds stay, so a film isn't finished by accident. */
    long to(long position, long duration) {
        target = Math.max(0, Math.min(position, Math.max(0, duration - 5_000)));
        return target;
    }

    /** Where to go, once; -1 when nothing was moved. */
    long take() {
        long t = target;
        target = -1;
        return t;
    }

    /** "ends 22:41" needs the time left as it will pass on the clock. */
    static long realTimeLeft(long position, long duration, float speed) {
        return (long) (Math.max(0, duration - position) / (speed > 0 ? speed : 1f));
    }
}
