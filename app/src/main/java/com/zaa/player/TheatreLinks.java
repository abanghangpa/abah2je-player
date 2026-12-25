package com.zaa.player;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * The links an add-on gave for one film or episode, best first, and which one to play. Home Theatre's own rules:
 * nothing here is shared with how live TV swaps between a channel's links. Pure Java so they can be unit-tested.
 */
final class TheatreLinks {
    /** Torrents given up on because nobody answered; the next one is waited for, however long it takes. */
    private static final int MAX_TORRENTS_LEFT = 2;

    final List<Channel> all;
    private final Set<Channel> failed = Collections.newSetFromMap(new IdentityHashMap<>());
    private Channel current;
    private boolean picked;
    private int torrentsLeft;

    TheatreLinks(List<Channel> all) {
        this.all = Collections.unmodifiableList(new ArrayList<>(all));
        current = all.get(0);
    }

    synchronized Channel current() {
        return current;
    }

    synchronized int position() {
        for (int i = 0; i < all.size(); i++) if (all.get(i) == current) return i;
        return 0;
    }

    synchronized boolean hasFailed(Channel link) {
        return failed.contains(link);
    }

    /** The viewer chose this one: it's never swapped for another. */
    synchronized void pick(Channel link) {
        current = link;
        picked = true;
        failed.remove(link);
    }

    /**
     * The one playing can't be played. Returns the link to go on with, or null to stay and say so: the viewer
     * picked it, it had already been playing, switching is off, or there's no other.
     */
    synchronized Channel failed(boolean maySwitch, boolean hadPlayed) {
        failed.add(current);
        Channel next = next();
        if (!maySwitch || picked || hadPlayed || next == null) return null;
        if (TorrentLink.is(current.url)) torrentsLeft++;
        current = next;
        return next;
    }

    /** Should this one be waited for, rather than given up when nobody answers? */
    synchronized boolean patient(boolean maySwitch, boolean hadPlayed) {
        return !maySwitch || picked || hadPlayed || torrentsLeft >= MAX_TORRENTS_LEFT || next() == null;
    }

    /** The best one that hasn't failed. */
    private Channel next() {
        for (Channel c : all) if (c != current && !failed.contains(c)) return c;
        return null;
    }
}
