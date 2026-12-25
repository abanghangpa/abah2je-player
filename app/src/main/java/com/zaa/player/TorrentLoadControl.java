package com.zaa.player;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.Timeline;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.upstream.DefaultAllocator;

/** The player's usual buffering, but a torrent only starts once enough of it is on the device (see {@link TorrentEngine#enough}). */
@OptIn(markerClass = UnstableApi.class)
final class TorrentLoadControl extends DefaultLoadControl {
    private final Object owner;

    TorrentLoadControl(Object owner, int bufferMode, int targetBytes, boolean timeOverSize) {
        super(new DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE), BufferMode.minBufferMs(bufferMode),
                BufferMode.maxBufferMs(bufferMode), BufferMode.playbackMs(bufferMode), BufferMode.rebufferMs(bufferMode),
                targetBytes, timeOverSize, DEFAULT_BACK_BUFFER_DURATION_MS, DEFAULT_RETAIN_BACK_BUFFER_FROM_KEYFRAME);
        this.owner = owner;
    }

    @Override
    public boolean shouldStartPlayback(Parameters p) {
        return super.shouldStartPlayback(p)
                && TorrentEngine.enough(owner, durationMs(p), p.bufferedDurationUs / 1000, p.rebuffering);
    }

    private static long durationMs(Parameters p) {
        if (p.timeline.isEmpty()) return 0;
        long us = p.timeline.getWindow(0, new Timeline.Window()).durationUs;
        return us == C.TIME_UNSET ? 0 : us / 1000;
    }
}
