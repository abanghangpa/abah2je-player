package com.zaa.player;

import java.util.List;
import java.util.Map;

/** Hands the current channel list to the player without stuffing it into an Intent. */
public final class PlaybackQueue {
    public static List<Channel> list;
    public static int index;
    /** Stable channel numbers (playlist number or playlist order), shared with the main screen. */
    public static Map<Channel, Integer> numbers;
    /** Every channel of every playlist, for finding copies/other versions. */
    public static List<Channel> allChannels;
    /** Which playlist each channel came from (shared with the main screen, not copied). */
    public static Map<Channel, String> sourceIdOf;
    public static Map<String, Source> sourcesById;
    /** Ready-made lookups so the player finds copies and versions instantly. */
    public static Map<String, List<Channel>> copiesIndex;
    public static Map<String, List<Channel>> versionsIndex;

    private PlaybackQueue() {}

    public static Source sourceFor(Channel c) {
        if (sourceIdOf == null || sourcesById == null) return null;
        String id = sourceIdOf.get(c);
        return id != null ? sourcesById.get(id) : null;
    }
}
