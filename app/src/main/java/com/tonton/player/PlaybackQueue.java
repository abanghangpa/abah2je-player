package com.tonton.player;

import java.util.List;
import java.util.Map;

/** Hands the current channel list to the player without stuffing it into an Intent. */
public final class PlaybackQueue {
    public static List<Channel> list;
    public static int index;
    /** Which playlist each channel came from (for its headers, favourites and offline status). */
    public static Map<Channel, Source> sourceOf;

    public static Source sourceFor(Channel c) {
        return sourceOf != null ? sourceOf.get(c) : null;
    }
    /** Every channel of the playlist, for finding other versions of a channel. */
    public static List<Channel> allChannels;

    private PlaybackQueue() {}
}
