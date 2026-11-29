package com.tonton.player;

import java.util.List;

/** Hands the current channel list to the player without stuffing it into an Intent. */
public final class PlaybackQueue {
    public static List<Channel> list;
    public static int index;
    public static String sourceUserAgent;
    public static String sourceId;

    private PlaybackQueue() {}
}
