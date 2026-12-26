package com.zaa.player;

import android.net.Uri;
import android.view.View;
import android.widget.Toast;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Full-screen live player.
 * Phone: swipe up/down = channel, tap = info, double-tap left/right = -10s/+10s, double-tap middle = aspect,
 *        hold = player menu.
 * Remote: ▲/▼ = channel above/below in the list (CH+/CH− = next/previous), OK = info (OK again = pause),
 *         ◀/▶ = the channel's other links (in a movie or catch-up: -10s/+10s), ⏪/⏩ = rewind/forward,
 *         hold OK or MENU = player menu, CC = captions.
 */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)

/**
 * Player screen: the playback engine: creating and releasing the player, its listeners, starting, switching and warming up channels.
 * Part of {@link PlayerActivity}, split into layers to keep each file small: PlayerBase -> PlayerDataMeter -> PlayerTheatre -> PlayerRecovery -> PlayerTracks -> PlayerScreenTime -> PlayerYouTube -> PlayerControls -> PlayerEngine -> PlayerActivity.
 */
abstract class PlayerEngine extends PlayerControls {
    static final long ZAP_DELAY_MS = 350;
    /** Bumped on every attempt so a previous attempt's loads can't report into this one. */
    volatile int sniffAttempt;          // backup decoder after a decoder failure
    volatile FrameRate.Estimator fpsEstimator;

    // watching
    final Runnable startPending = () -> startChannel(false);
    boolean hasBeenReady;
    long startRequestedAt;

    boolean hasBeenReady() {
        return hasBeenReady;
    }

    boolean hasBeenReadyLogged;
    // Live drops and frozen pictures (see LiveWatch)
    final LiveWatch liveWatch = new LiveWatch();
    /** Whether this attempt looked live at its first "ready" (a live .ts gets a length once it ends). */
    boolean liveLike;
    boolean liveLikeKnown;
    /** elapsedRealtime of the last video frame shown (written on the playback thread). */
    volatile long lastFrameAt;
    /** elapsedRealtime when playback last started moving, 0 while paused or buffering. */
    long playingSince;
    /** The channel whose picture is on screen now (set at its first frame), for Continue watching. */
    String frameKey;
    boolean frameProtected;

    Channel originalOf(Channel c) {
        Channel o = originals.get(c);
        return o != null ? o : c;
    }

    // =====================================================================================
    // Player setup
    // =====================================================================================

    void createPlayer() {
        // Keep the buffer inside this device's memory: a long HD buffer fills a 1 GB stick and freezes it
        int heapMb = ((android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE)).getLargeMemoryClass();
        DefaultLoadControl loadControl = new TorrentLoadControl(this, bufferMode, LiveWatch.targetBufferBytes(heapMb),
                LiveWatch.timeOverSize(heapMb));
        AppLog.i("play", "buffer memory limit " + LiveWatch.targetBufferBytes(heapMb) / (1024 * 1024)
                + " MB (app memory " + heapMb + " MB)");
        AdaptiveTrackSelection.Factory adaptive = new AdaptiveTrackSelection.Factory(
                BufferMode.minBeforeUpgradeMs(bufferMode),
                AdaptiveTrackSelection.DEFAULT_MAX_DURATION_FOR_QUALITY_DECREASE_MS,
                AdaptiveTrackSelection.DEFAULT_MIN_DURATION_TO_RETAIN_AFTER_DISCARD_MS,
                BufferMode.bandwidthFraction(bufferMode));
        DefaultTrackSelector selector = new DefaultTrackSelector(this, adaptive);
        DefaultBandwidthMeter meter = new DefaultBandwidthMeter.Builder(this)
                .setInitialBitrateEstimate(BufferMode.initialBitrate(bufferMode))
                .build();

        // #3 Backup decoder: if the preferred video decoder can't start, try the next one;
        // after a decoder error we rebuild with software decoders first.
        // Sound: unless "send Dolby to a soundbar" is on, Dolby/DTS is decoded here (by the box or
        // abah2jer's own decoder) and the TV gets plain stereo. TVs that claim Dolby over HDMI but
        // can't play it would otherwise stay silent.
        final boolean passthrough = Store.dolbyPassthrough(this);
        DefaultRenderersFactory renderers = new DefaultRenderersFactory(this) {
            @Override
            protected androidx.media3.exoplayer.audio.AudioSink buildAudioSink(
                    android.content.Context context, boolean enableFloatOutput, boolean enableAudioTrackPlaybackParams) {
                return sink(context, passthrough, enableFloatOutput, enableAudioTrackPlaybackParams);
            }
        }
                .setEnableDecoderFallback(true)
                // FFmpeg audio (Dolby AC3/E-AC3, DTS…) is used only when the box can't play it itself
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON);
        MediaCodecSelector decoders = softwareDecoders ? SOFTWARE_FIRST : MediaCodecSelector.DEFAULT;
        renderers.setMediaCodecSelector(inTheatre() && !passthrough ? ownDolby(decoders) : decoders);

        player = new ExoPlayer.Builder(this, renderers)
                .setLoadControl(loadControl)
                .setTrackSelector(selector)
                .setBandwidthMeter(meter)
                .build();

        androidx.media3.common.TrackSelectionParameters.Builder params = player.getTrackSelectionParameters()
                .buildUpon().setMaxVideoSize(Integer.MAX_VALUE, effectiveMaxHeight());
        // a channel with both stereo and Dolby tracks plays the stereo one, unless sending Dolby on
        if (!passthrough) params.setPreferredAudioMimeTypes(MimeTypes.AUDIO_AAC, MimeTypes.AUDIO_MPEG,
                MimeTypes.AUDIO_OPUS, MimeTypes.AUDIO_MPEG_L2);
        player.setTrackSelectionParameters(params.build());
        AppLog.i("play", passthrough ? "sound: Dolby/DTS sent to the TV or soundbar untouched"
                : "sound: stereo preferred, Dolby/DTS decoded here");
        String audioLang = Store.audioLanguage(this);
        if (audioLang != null) {
            player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                    .setPreferredAudioLanguages(audioLang).build());
        }
        applyCaptionPreference();
        setupLeveller();

        movie.applySpeed();
        playerView.setPlayer(player);
        playerView.setResizeMode(RESIZE_MODES[resizeIdx]);
        player.addListener(playerListener);
        player.addAnalyticsListener(analytics);
        player.setVideoFrameMetadataListener((presentationTimeUs, releaseTimeNs, format, mediaFormat) -> {
            lastFrameAt = android.os.SystemClock.elapsedRealtime(); // frozen-picture check
            // #1 measure the real frame rate from the first frames (playback thread)
            FrameRate.Estimator est = fpsEstimator;
            if (est != null && est.add(presentationTimeUs)) {
                fpsEstimator = null;
                final float fps = est.result();
                handler.post(() -> onFrameRateMeasured(fps));
            }
        });
    }

    void releasePlayer() {
        if (leveller != null) {
            try {
                leveller.release();
            } catch (Exception ignored) {
            }
            leveller = null;
        }
        if (player != null) {
            player.release();
            player = null;
        }
    }

    /** Where sound goes: as plain sound, unless Dolby/DTS is to be passed on to the TV or soundbar untouched. */
    static androidx.media3.exoplayer.audio.AudioSink sink(android.content.Context c, boolean passthrough,
                                                          boolean floatOutput, boolean playbackParams) {
        // given a context, it asks the TV what it takes, and ignores any capabilities set here
        return (passthrough ? new androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(c)
                : new androidx.media3.exoplayer.audio.DefaultAudioSink.Builder()
                .setAudioCapabilities(androidx.media3.exoplayer.audio.AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES))
                .setEnableFloatOutput(floatOutput)
                .setEnableAudioTrackPlaybackParams(playbackParams)
                .build();
    }

    /** Prefer software (CPU) decoders: slower but they play streams some hardware decoders reject. */
    static final MediaCodecSelector SOFTWARE_FIRST = (mimeType, secure, tunneling) -> {
        List<MediaCodecInfo> infos = new ArrayList<>(
                MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, secure, tunneling));
        Collections.sort(infos, (a, b) -> Boolean.compare(b.softwareOnly, a.softwareOnly));
        return infos;
    };

    /**
     * For films, where Dolby and DTS are common: always decoded by abah2jer. Some boxes list a decoder for them
     * that gives no sound, and the picture waits for the sound.
     */
    static MediaCodecSelector ownDolby(MediaCodecSelector others) {
        return (mimeType, secure, tunneling) -> {
            boolean own = MimeTypes.AUDIO_AC3.equals(mimeType) || MimeTypes.AUDIO_E_AC3.equals(mimeType)
                    || MimeTypes.AUDIO_E_AC3_JOC.equals(mimeType) || MimeTypes.AUDIO_TRUEHD.equals(mimeType)
                    || MimeTypes.AUDIO_DTS.equals(mimeType) || MimeTypes.AUDIO_DTS_HD.equals(mimeType);
            return own && androidx.media3.decoder.ffmpeg.FfmpegLibrary.supportsFormat(mimeType)
                    ? Collections.emptyList() : others.getDecoderInfos(mimeType, secure, tunneling);
        };
    }

    final Player.Listener playerListener = new Player.Listener() {
        @Override
        public void onPlaybackStateChanged(int state) {
            if (state == Player.STATE_READY) {
                if (!liveLikeKnown && player != null) {
                    liveLikeKnown = true;
                    liveLike = !TorrentLink.is(list.get(index).url)
                            && (player.isCurrentMediaItemLive() || player.getDuration() == C.TIME_UNSET);
                }
                retries = 0;
                hasBeenReady = true;
                error.setVisibility(View.GONE);
                Channel playing = list.get(index);
                if (!hasBeenReadyLogged) {
                    hasBeenReadyLogged = true;
                    AppLog.i("play", "ready in " + (System.currentTimeMillis() - startRequestedAt) + " ms (buffer filled)"
                            + " · video " + formatBrief(player != null ? player.getVideoFormat() : null)
                            + " · audio " + formatBrief(player != null ? player.getAudioFormat() : null));
                } else {
                    AppLog.i("play", "ready again (buffering over)");
                }
                StatusStore.get(PlayerEngine.this).setOnline(playing);
                Channel orig = originalOf(playing);
                Store.addRecent(PlayerEngine.this, keyOf(orig));
                // remember which link worked, so next time we start with it
                Store.rememberCopy(PlayerEngine.this, keyOf(orig), playing == orig ? null : playing.url);
                warmUpNeighbours();
            } else if (state == Player.STATE_BUFFERING) {
                if (hasBeenReady) {
                    AppLog.w("play", "buffering (" + Math.round(player.getTotalBufferedDuration() / 1000f) + "s left in buffer)");
                    onRebuffer();
                } else {
                    AppLog.i("play", "buffering before first ready (" + Math.round(player.getTotalBufferedDuration() / 1000f) + "s buffered)");
                }
            } else if (state == Player.STATE_ENDED) {
                AppLog.i("play", "stream ended");
                // a live stream has no end: the server dropped the connection, so reconnect
                // instead of sitting on the last frame
                if (hasBeenReady && liveLike) recoverLiveStream("stream dropped");
                else if (inTheatre()) onTheatreEnded();
            } else if (state == Player.STATE_IDLE) {
                AppLog.i("play", "player idle");
            }
        }

        @Override
        public void onIsPlayingChanged(boolean isPlaying) {
            AppLog.i("play", isPlaying ? "playing" : "not playing (paused or held back)");
            playingSince = isPlaying ? android.os.SystemClock.elapsedRealtime() : 0;
            if (info.getVisibility() == View.VISIBLE) updateInfoText();
        }

        @Override
        public void onPlaybackSuppressionReasonChanged(int reason) {
            if (reason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                AppLog.w("play", "playback held back: "
                        + (reason == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
                        ? "audio focus (another app is playing audio)" : "audio focus lost"));
            }
        }

        @Override
        public void onRenderedFirstFrame() {
            if (firstFrameSeen) return;
            firstFrameSeen = true;
            playerView.setKeepContentOnPlayerReset(false); // reconnected: normal again
            Channel shownNow = list.get(index);
            frameKey = keyOf(originalOf(shownNow));
            frameProtected = shownNow.drm || shownNow.licenseServer() != null;
            cancelNoVideoWatchdog();
            VideoSize s = player != null ? player.getVideoSize() : null;
            AppLog.i("play", "first frame in " + (System.currentTimeMillis() - startRequestedAt) + " ms"
                    + (s != null && s.height > 0 ? " · " + s.width + "x" + s.height : ""));
            if (uaOverride != null) {
                AppLog.i("play", "it played with User-Agent \"" + uaOverride
                        + "\": set that on the playlist to use it every time");
            }
        }

        @Override
        public void onPlayerError(PlaybackException e) {
            Channel c = list.get(index);
            cancelNoVideoWatchdog();
            AppLog.e("play", c.name + ": " + e.getErrorCodeName() + " · " + causeChain(e, 3) + sniffNote());
            handleError(e);
        }

        @Override
        public void onTimelineChanged(androidx.media3.common.Timeline timeline, int reason) {
            refreshAdBreaks(); // a live playlist update may add or end a break
        }

        @Override
        public void onTracksChanged(Tracks tracks) {
            online.check();
            if (info.getVisibility() == View.VISIBLE) updateInfoText();
        }

        @Override
        public void onVideoSizeChanged(VideoSize size) {
            if (size.height <= 0) return;
            String key = keyOf(list.get(index));
            if (key != null) Store.saveMeasuredHeight(PlayerEngine.this, key, size.height);
            if (info.getVisibility() == View.VISIBLE) updateInfoText();
        }
    };

    // #2 The device itself can't keep up (dropped frames): step quality down.
    /** What turns the film into picture and sound, for the log. */
    private String videoDecoder = "none", audioDecoder = "none";

    final AnalyticsListener analytics = new AnalyticsListener() {
        @Override
        public void onVideoDecoderInitialized(AnalyticsListener.EventTime eventTime, String name, long at, long took) {
            videoDecoder = name;
        }

        @Override
        public void onAudioDecoderInitialized(AnalyticsListener.EventTime eventTime, String name, long at, long took) {
            audioDecoder = name;
        }

        @Override
        public void onDroppedVideoFrames(AnalyticsListener.EventTime eventTime, int droppedFrames, long elapsedMs) {
            if (droppedFrames < 25 || elapsedMs > 20_000) return;
            final long now = System.currentTimeMillis();
            handler.post(() -> onHeavyFrameDrops(now));
        }

        @Override
        public void onDrmSessionAcquired(AnalyticsListener.EventTime eventTime) {
            AppLog.i("play", "DRM session opened");
        }

        @Override
        public void onDrmKeysLoaded(AnalyticsListener.EventTime eventTime) {
            AppLog.i("play", "DRM keys loaded");
        }

        @Override
        public void onDrmSessionManagerError(AnalyticsListener.EventTime eventTime, Exception e) {
            AppLog.e("play", "DRM session error: " + causeChain(e, 3));
        }

        @Override
        public void onDrmSessionReleased(AnalyticsListener.EventTime eventTime) {
            AppLog.i("play", "DRM session closed");
        }

        @Override
        public void onLoadError(AnalyticsListener.EventTime eventTime,
                                androidx.media3.exoplayer.source.LoadEventInfo loadEventInfo,
                                androidx.media3.exoplayer.source.MediaLoadData mediaLoadData,
                                java.io.IOException error, boolean wasCanceled) {
            if (wasCanceled) return; // retries cancel loads: don't spam
            // URL, HTTP status, Content-Type and the start of the answer: enough to tell an expired
            // link or block page from a real stream problem
            StringBuilder b = new StringBuilder("load failed (").append(dataTypeName(mediaLoadData.dataType))
                    .append("): ").append(error.getClass().getSimpleName());
            if (error.getMessage() != null) b.append(": ").append(AppLog.safe(error.getMessage()));
            b.append(" · ").append(AppLog.safe(String.valueOf(loadEventInfo.uri)));
            String type = HlsHeaderFix.header(loadEventInfo.responseHeaders, "Content-Type");
            for (Throwable t = error; t != null; t = t.getCause()) {
                if (t instanceof androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
                    androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException r =
                            (androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) t;
                    b.append(" · HTTP ").append(r.responseCode);
                    String rt = HlsHeaderFix.header(r.headerFields, "Content-Type");
                    if (rt != null) type = rt;
                    String body = bodyPreview(r.responseBody);
                    if (!body.isEmpty()) b.append(" · \"").append(body).append('"');
                    break;
                }
            }
            if (type != null) b.append(" · Content-Type ").append(type);
            AppLog.w("play", b.toString());
        }
    };

    static String dataTypeName(int type) {
        switch (type) {
            case C.DATA_TYPE_MANIFEST: return "playlist";
            case C.DATA_TYPE_MEDIA: return "media";
            case C.DATA_TYPE_MEDIA_INITIALIZATION: return "init segment";
            case C.DATA_TYPE_DRM: return "drm";
            default: return "type " + type;
        }
    }

    /** First 120 characters of an error page, one line, links replaced. */
    static String bodyPreview(byte[] body) {
        if (body == null || body.length == 0) return "";
        String t = new String(body, 0, Math.min(body.length, 400), java.nio.charset.StandardCharsets.UTF_8)
                .replaceAll("https?://\\S+", "[link]").replaceAll("\\s+", " ").trim();
        return t.length() > 120 ? t.substring(0, 117) + "..." : t;
    }

    /** "Exception: message > Cause: message" a few levels deep, links stripped. */
    static String causeChain(Throwable e, int max) {
        StringBuilder b = new StringBuilder();
        Throwable t = e;
        for (int i = 0; i < max && t != null; i++, t = t.getCause()) {
            if (i > 0) b.append(" > ");
            b.append(t.getClass().getSimpleName());
            String m = t.getMessage();
            if (m != null && !m.isEmpty()) b.append(": ").append(AppLog.safe(m));
        }
        return b.length() > 300 ? b.substring(0, 297) + "..." : b.toString();
    }

    static String drmName(java.util.UUID scheme) {
        if (C.WIDEVINE_UUID.equals(scheme)) return "widevine";
        if (C.PLAYREADY_UUID.equals(scheme)) return "playready";
        if (C.CLEARKEY_UUID.equals(scheme)) return "clearkey";
        return String.valueOf(scheme);
    }

    // =====================================================================================
    // Playback
    // =====================================================================================

    private final TorrentEngine.Rule torrentRule = new TorrentEngine.Rule() {
        @Override
        public String refusal() {
            return Torrents.refusal(getApplicationContext());
        }

        @Override
        public boolean patient() {
            TheatreLinks links = theatreLinks;
            return links == null || links.patient(TheatreStore.autoSwitch(getApplicationContext()), hasBeenReady);
        }

        @Override
        public java.io.File root() {
            return TorrentStorage.best(getApplicationContext());
        }

        @Override
        public java.io.File sectionsRoot() {
            return TorrentStorage.bestForSections(getApplicationContext());
        }

        @Override
        public boolean gaps(java.io.File dir) {
            return TorrentStorage.gaps(dir);
        }

        @Override
        public long free(java.io.File dir) {
            return TorrentStorage.free(getApplicationContext(), dir);
        }

        @Override
        public void makeRoom(java.io.File dir, long bytes) {
            TorrentStorage.makeRoom(getApplicationContext(), dir, bytes);
        }
    };

    void startChannel(boolean asHls) {
        if (player == null) return;
        movie.applySpeed();
        // (set even when nothing plays: a film's saved place must never go to another film)
        theatrePlaying = null;
        final boolean torrent = TorrentLink.is(list.get(index).url);
        if (!torrent) TorrentEngine.release(this);
        if (Stremio.isRef(list.get(index).url)) {
            startTheatre(list.get(index)); // Home Theatre: ask the add-on for links, then come back here
            return;
        }
        String no = torrent ? Torrents.refusal(this) : null;
        if (no != null) {
            player.stop();
            TorrentEngine.release(this);
            showError(no);
            return;
        }
        if (CastController.isCasting()) { // a TV is playing: the channel goes there instead
            castCurrentTo(CastController.current());
            return;
        }
        Channel c = list.get(index);
        if (!originals.containsKey(c)) {
            // this channel's own link failed before and another copy worked: start with that one
            String workedUrl = Store.rememberedCopy(this, keyOf(c));
            if (workedUrl != null && !workedUrl.equals(c.url)) {
                for (Channel x : Dedupe.copiesOf(c, PlaybackQueue.copiesIndex, PlaybackQueue.allChannels)) {
                    if (x.url.equals(workedUrl)) {
                        originals.put(x, c);
                        list.set(index, x);
                        c = x;
                        break;
                    }
                }
            }
        }
        usingHls = asHls;
        liveLikeKnown = false;
        liveLike = false;
        playingSince = 0;
        resetBreaksAndSkip(c);
        startRequestedAt = System.currentTimeMillis();
        Source src = PlaybackQueue.sourceFor(c);
        AppLog.i("play", "▶ " + c.name + (src != null && !src.name.isEmpty() ? " · " + src.name : "")
                + " · " + AppLog.safe(c.url) + (asHls ? " (as HLS)" : "")
                + (forcedMime != null ? " (as " + forcedMime + ")" : "")
                + " · buffer " + BufferMode.NAMES[bufferMode] + " · " + QualityCap.NAMES[qualityCap]);
        if (isKnownProtected(c)) {
            AppLog.w("play", c.name + ": DRM-protected, not played");
            // don't even try: it only plays in the broadcaster's own app
            player.stop();
            showDrmMessage(c);
            return;
        }
        fpsEstimator = new FrameRate.Estimator();
        measuredFps = 0;
        dropEvents.clear();
        dropWarned = false;
        // each channel starts from the user's chosen quality cap again
        String memKey = keyOf(originalOf(c));
        String lang = Store.rememberedAudio(this, memKey);
        if (lang == null) lang = Store.audioLanguage(this);
        androidx.media3.common.TrackSelectionParameters.Builder tsp = player.getTrackSelectionParameters().buildUpon()
                .setMaxVideoSize(Integer.MAX_VALUE, effectiveMaxHeight())
                .clearOverridesOfType(C.TRACK_TYPE_AUDIO);
        if (lang != null) tsp.setPreferredAudioLanguages(lang);
        player.setTrackSelectionParameters(tsp.build());
        // picture size remembered for this channel (e.g. one that needs Zoom)
        int rememberedResize = Store.rememberedResize(this, memKey);
        resizeIdx = rememberedResize >= 0 && rememberedResize < RESIZE_MODES.length ? rememberedResize : 0;
        playerView.setResizeMode(RESIZE_MODES[resizeIdx]);

        ytToken++; // forget any YouTube lookup still running for the previous item
        ytNow = null;
        ytTitle = null;
        ytLine = "";
        ytSegments = new ArrayList<>();
        ytSkipped.clear();
        if (YouTube.isPlayable(c.url)) {
            startYouTube(c);
            return;
        }

        // Every request (playlist, segments, keys) carries the stream's headers, like a browser would.
        // StreamKeys also serves data: keys and adds the channel list's #EXT-X-KEY to playlists
        Map<String, String> headers = new HashMap<>(
                StreamHeaders.forChannel(c, sourceUa(c)));
        if (uaOverride != null) headers.put(Channel.UA, uaOverride); // the default one was refused
        String ua = headers.remove(Channel.UA);
        OkHttpDataSource.Factory http = new OkHttpDataSource.Factory(httpClient()).setUserAgent(ua)
                .setTransferListener(meter); // counts every byte downloaded (data meter)
        if (!headers.isEmpty()) http.setDefaultRequestProperties(headers);
        // HlsHeaderFix: playlists sent without their #EXTM3U first line still play, and a web page /
        // JSON sent instead of the stream fails at once with a clear error (see StreamSniff)
        firstSniff = StreamSniff.NOT_SEEN;
        firstSniffType = null;
        firstSniffBytes = null;
        final int attempt = ++sniffAttempt;
        DataSource.Factory dataSource = torrent
                ? TorrentSource.factory(this, torrentRule, this.meter)
                : StreamKeys.wrap(
                HlsHeaderFix.wrap(new DefaultDataSource.Factory(this, http), (uri, kind, type, bytes) -> {
                    if (attempt != sniffAttempt || firstSniff != StreamSniff.NOT_SEEN) return;
                    firstSniffType = type;
                    firstSniffBytes = bytes;
                    firstSniff = kind;
                }), c.hlsKey);

        MediaItem.Builder item = new MediaItem.Builder().setUri(c.url);
        if (forcedMime != null) item.setMimeType(forcedMime); // the bytes said DASH / Smooth Streaming
        else if (asHls) item.setMimeType(MimeTypes.APPLICATION_M3U8);
        else if (asPlain) item.setMimeType(MimeTypes.VIDEO_MP2T); // a "playlist" link that's really a plain stream
        int liveOffset = BufferMode.liveOffsetMs(bufferMode);
        if (liveOffset > 0) {
            item.setLiveConfiguration(new MediaItem.LiveConfiguration.Builder()
                    .setTargetOffsetMs(liveOffset).build());
        }
        // Licensed DRM: the provider's licence server issues the keys (as in their own apps);
        // a key written straight into the playlist is used directly instead
        MediaItem.DrmConfiguration drmConfig = drmConfigFor(c);
        if (drmConfig != null) {
            item.setDrmConfiguration(drmConfig);
            AppLog.i("play", "DRM: " + drmName(drmConfig.scheme)
                    + (c.inlineKey() != null ? " · key written in the playlist (no licence server)"
                    : " · licence " + AppLog.safe(String.valueOf(drmConfig.licenseUri))));
        } else if (c.drm) {
            AppLog.w("play", "DRM: flagged protected but no key or licence was found");
        }
        // Plain MPEG-TS from IPTV servers often has no access-unit delimiters and few IDR frames:
        // find frames without delimiters, and start on any keyframe instead of waiting for an IDR
        androidx.media3.extractor.DefaultExtractorsFactory extractors =
                new androidx.media3.extractor.DefaultExtractorsFactory().setTsExtractorFlags(
                        androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS
                        | androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES);
        MediaSource media = new DefaultMediaSourceFactory(dataSource, extractors)
                .setDrmSessionManagerProvider(drmSessionManagerProvider(c, http))
                .setLoadErrorHandlingPolicy(new DefaultLoadErrorHandlingPolicy(BufferMode.segmentRetries(bufferMode)))
                .createMediaSource(item.build());

        if (inTheatre() && theatrePosMs > 0) player.setMediaSource(media, theatrePosMs);
        else player.setMediaSource(media);
        if (inTheatre()) theatrePlaying = originalOf(c);
        player.prepare();
        player.setPlayWhenReady(true);
        firstFrameSeen = false;
        scheduleNoVideoWatchdog(); // if nothing ever shows up, say what the player was doing
    }

    // =====================================================================================
    // Live drops and frozen pictures
    // =====================================================================================

    /** Runs every 2 s while the player screen is open: catches a picture that stopped moving. */
    final Runnable freezeTick = new Runnable() {
        @Override
        public void run() {
            checkFrozenPicture();
            checkFilmMoves();
            trackTheatre();
            handler.postDelayed(this, LiveWatch.CHECK_EVERY_MS);
        }
    };

    private long filmSince, filmAt, filmFrom;

    /** A while after a film starts: is it really moving? Says so in the log, and on screen if it isn't. */
    void checkFilmMoves() {
        if (player == null || !inTheatre() || !player.isPlaying() || CastController.isCasting()) return;
        long now = android.os.SystemClock.elapsedRealtime(), pos = player.getCurrentPosition();
        if (filmSince != playingSince) { // it has just started, or gone on
            filmSince = playingSince;
            filmAt = now;
            filmFrom = pos;
            return;
        }
        if (filmAt == 0 || now - filmAt < 8_000) return;
        long moved = pos - filmFrom;
        boolean noPicture = player.getVideoFormat() != null && LiveWatch.isFrozen(now, lastFrameAt, playingSince);
        boolean stuck = Math.abs(moved) < (now - filmAt) / 3 || noPicture;
        String how = "film moved " + moved / 1000 + " s in " + (now - filmAt) / 1000 + " s · last picture "
                + (lastFrameAt == 0 ? "never" : (now - lastFrameAt) / 1000 + " s ago") + " · video " + formatBrief(player.getVideoFormat())
                + " by " + videoDecoder + " · sound " + formatBrief(player.getAudioFormat()) + " by " + audioDecoder
                + " · volume " + player.getVolume();
        filmAt = 0; // once per start
        if (stuck) {
            AppLog.w("play", how);
            showError("This version isn't playing properly on this device. Pick another one in the menu.");
        } else {
            AppLog.i("play", how);
        }
    }

    void checkFrozenPicture() {
        if (player == null || !firstFrameSeen || !liveLike || !player.isPlaying()
                || player.getVideoFormat() == null || list.isEmpty()) return;
        if (YouTube.isPlayable(list.get(index).url)) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (!LiveWatch.isFrozen(now, lastFrameAt, playingSince)) return;
        AppLog.w("play", "picture frozen for " + (now - Math.max(lastFrameAt, playingSince)) / 1000
                + " s while playing (" + Math.round(player.getTotalBufferedDuration() / 1000f) + "s in buffer)");
        playingSince = 0; // don't fire again before the reconnect
        recoverLiveStream("picture froze");
    }

    /**
     * Reconnects a live channel that dropped or froze: quickly at first, then backing off.
     * After {@link LiveWatch#DROPS_BEFORE_SWITCH} drops in 10 minutes, moves to another link of
     * the same channel; when every link has been tried, keeps reconnecting this one.
     */
    void recoverLiveStream(String reason) {
        if (player == null || list.isEmpty() || CastController.isCasting()) return;
        Channel c = list.get(index);
        if (YouTube.isPlayable(c.url)) return;
        int drops = liveWatch.addDrop(android.os.SystemClock.elapsedRealtime());
        if (drops >= LiveWatch.DROPS_BEFORE_SWITCH && !inTheatre()) {
            AppLog.w("play", c.name + ": " + reason + " " + drops + " times in 10 minutes, trying another link");
            if (tryAnotherCopy()) return;
        }
        long delay = LiveWatch.reconnectDelayMs(drops);
        AppLog.w("play", c.name + ": " + reason + ", reconnecting in " + delay + " ms ("
                + drops + " in the last 10 minutes)");
        final boolean hls = usingHls;
        final int forIndex = index;
        // keep the last picture on screen while reconnecting, instead of a black flash
        playerView.setKeepContentOnPlayerReset(true);
        handler.postDelayed(() -> {
            if (player != null && forIndex == index) startChannel(hls);
        }, delay);
    }

    String currentKey() {
        return keyOf(list.get(index));
    }

    // =====================================================================================
    // #7 Faster channel switching
    // =====================================================================================

    void switchChannel(int delta) {
        captureFrame();
        leaveTheatreItem();
        int size = list.size();
        index = ((index + delta) % size + size) % size;
        resetForNewChannel();
        hasBeenReadyLogged = false;
        showInfo(); // name appears instantly...
        handler.removeCallbacks(startPending);
        handler.postDelayed(startPending, ZAP_DELAY_MS); // ...stream starts once you stop pressing
    }

    void playNow(int newIndex) {
        captureFrame();
        if (newIndex != index) leaveTheatreItem();
        index = newIndex;
        hasBeenReadyLogged = false;
        resetForNewChannel();
        handler.removeCallbacks(startPending);
        startChannel(false);
        showInfo();
        if (index >= 0 && index < list.size() && list.get(index).isGeoBlocked()) {
            Toast.makeText(this, "🌐 Its playlist marks this channel geo-blocked: it usually only plays "
                    + "in its home country.", Toast.LENGTH_LONG).show();
        }
    }

    void resetForNewChannel() {
        PlaybackQueue.index = index;
        retries = 0;
        engineRecoveries = 0;
        triedHls = false;
        triedPlain = false;
        asPlain = false;
        forcedMime = null;
        triedSniffedType = false;
        uaOverride = null;
        uaTry = 0;
        waitingForNetwork = false;
        hasBeenReady = false;
        backupOffered = false;
        rebufferTimes.clear();
        liveWatch.clear();
        playerView.setKeepContentOnPlayerReset(false); // another channel: don't show this one's picture
        if (!keepTried) triedLinks.clear();
        keepTried = false;
        netCheckToken++;
        error.setVisibility(View.GONE);
        handler.removeCallbacks(networkPoll);
        if (softwareDecoders && player != null) {
            // new channel: go back to the normal (hardware) decoders
            softwareDecoders = false;
            releasePlayer();
            createPlayer();
        }
    }

    /** Looks up the next/previous channels' servers in advance so switching connects faster. */
    void warmUpNeighbours() {
        final List<String> hosts = new ArrayList<>();
        for (int d : new int[]{1, -1}) {
            int i = ((index + d) % list.size() + list.size()) % list.size();
            try {
                String h = Uri.parse(list.get(i).url).getHost();
                if (h != null) hosts.add(h);
            } catch (Exception ignored) {
            }
        }
        netExec.execute(() -> {
            for (String h : hosts) {
                try {
                    InetAddress.getAllByName(h); // fills the DNS cache
                } catch (Exception ignored) {
                }
            }
        });
    }

    // Defined in the layers above; declared here so every layer can call them.
    abstract void captureFrame();
}
