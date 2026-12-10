package com.zaa.player;

import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.GestureDetector;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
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
import androidx.media3.ui.SubtitleView;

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
 * Remote: ▲/▼ = channel, OK = info (OK again = pause), ◀/▶ = rewind/forward (or menu/aspect when the
 *         channel can't rewind), MENU = player menu, CC = captions.
 */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class) // uses Media3 APIs marked unstable on purpose
public class PlayerActivity extends PlayerControls {
    static final long ZAP_DELAY_MS = 350;      // wait for rapid ▲▲▲ presses to settle
    static final long SEEK_STEP_MS = 10_000;
    final Runnable screenTick = new Runnable() {
        @Override
        public void run() {
            accountScreenTime();
            if (ScreenTime.isUp(PlayerActivity.this)) {
                lockForScreenTime();
                // keep checking: a reconnect must not start playing behind the lock
                handler.postDelayed(this, 5_000);
                return;
            }
            if (ScreenTime.shouldWarn(PlayerActivity.this)) {
                Toast.makeText(PlayerActivity.this, "Screen time: about "
                        + ScreenTime.formatMs(ScreenTime.remainingMs(PlayerActivity.this)) + " left today",
                        Toast.LENGTH_LONG).show();
            }
            if (ScreenTime.enabled(PlayerActivity.this)) handler.postDelayed(this, 10_000);
        }
    };

    final Runnable playbackTick = new Runnable() {
        @Override
        public void run() {
            updateAdBreak();
            updateSkip();
            updateSponsorSkip();
            handler.postDelayed(this, 500);
        }
    };
    /** Bumped on every attempt so a previous attempt's loads can't report into this one. */
    volatile int sniffAttempt;          // backup decoder after a decoder failure
    volatile FrameRate.Estimator fpsEstimator;

    // watching
    final Runnable startPending = () -> startChannel(false);
    boolean hasBeenReady;
    long startRequestedAt;
    boolean hasBeenReadyLogged;
    /** The channel whose picture is on screen now (set at its first frame), for Continue watching. */
    String frameKey;
    boolean frameProtected;

    Channel originalOf(Channel c) {
        Channel o = originals.get(c);
        return o != null ? o : c;
    }
    final Runnable meterTick = new Runnable() {
        @Override
        public void run() {
            sampleMeter();
            handler.postDelayed(this, 5000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (PlaybackQueue.list == null || PlaybackQueue.list.isEmpty()) {
            finish();
            return;
        }
        list = new ArrayList<>(PlaybackQueue.list); // own copy: backup versions may be inserted
        index = Math.max(0, Math.min(PlaybackQueue.index, list.size() - 1));
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_player);
        playerView = findViewById(R.id.player);
        info = findViewById(R.id.info);
        error = findViewById(R.id.error);
        adDim = findViewById(R.id.adDim);
        adBadge = findViewById(R.id.adBadge);
        skipButton = findViewById(R.id.skipButton);
        skipButton.setOnClickListener(v -> doSkip());
        setUpControls();
        handler.post(playbackTick);

        final GestureDetector gestures = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                if (controls.getVisibility() == View.VISIBLE) {
                    handler.removeCallbacks(hideInfo);
                    controls.setVisibility(View.GONE);
                    info.setVisibility(View.GONE);
                } else {
                    showInfo();
                }
                return true;
            }

            @Override
            public void onLongPress(MotionEvent e) {
                showPlayerMenu();
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                float third = playerView.getWidth() / 3f;
                if (e.getX() < third && canSeek()) seekBy(-SEEK_STEP_MS);
                else if (e.getX() > 2 * third && canSeek()) seekBy(SEEK_STEP_MS);
                else cycleResize();
                return true;
            }

            @Override
            public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
                if (e1 == null || e2 == null) return false;
                float dy = e2.getY() - e1.getY();
                if (Math.abs(dy) > 120 && Math.abs(vy) > Math.abs(vx)) {
                    switchChannel(dy < 0 ? 1 : -1);
                    return true;
                }
                return false;
            }
        });
        playerView.setOnTouchListener((v, ev) -> gestures.onTouchEvent(ev));
    }

    /** Another channel was picked while the player was open (e.g. in picture-in-picture). */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (PlaybackQueue.list == null || PlaybackQueue.list.isEmpty()) return;
        list = new ArrayList<>(PlaybackQueue.list);
        originals.clear();
        if (player != null) playNow(Math.max(0, Math.min(PlaybackQueue.index, list.size() - 1)));
        else index = Math.max(0, Math.min(PlaybackQueue.index, list.size() - 1));
    }

    // ---------- picture-in-picture (phones) ----------

    boolean isTv() {
        return getPackageManager().hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK);
    }

    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        if (Build.VERSION.SDK_INT >= 26 && !isTv() && Store.pipEnabled(this)
                && player != null && player.getPlayWhenReady()) {
            try {
                android.util.Rational ratio = new android.util.Rational(16, 9);
                VideoSize vs = player.getVideoSize();
                if (vs.width > 0 && vs.height > 0) {
                    float r = (float) vs.width / vs.height;
                    if (r > 0.42f && r < 2.38f) ratio = new android.util.Rational(vs.width, vs.height);
                }
                enterPictureInPictureMode(new android.app.PictureInPictureParams.Builder()
                        .setAspectRatio(ratio).build());
            } catch (Exception ignored) {
                // some phones turn picture-in-picture off for apps
            }
        }
    }

    @Override
    public void onPictureInPictureModeChanged(boolean inPip, android.content.res.Configuration newConfig) {
        super.onPictureInPictureModeChanged(inPip, newConfig);
        if (inPip) {
            info.setVisibility(View.GONE);
            error.setVisibility(View.GONE);
            controls.setVisibility(View.GONE);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (list == null) return;
        bufferMode = Store.bufferMode(this);
        qualityCap = Store.qualityCap(this);
        captionsOn = Store.captionsOn(this);
        SubtitleView subs = playerView.getSubtitleView();
        if (subs != null) {
            subs.setUserDefaultStyle();       // phone's caption style
            subs.setUserDefaultTextSize();
        }
        registerNetworkCallback();
        createPlayer();
        if (!list.isEmpty() && CastController.isPlaying(list.get(index))) showCasting(); // already on the TV
        else startChannel(false);
        showInfo();
        handler.removeCallbacks(meterTick);
        handler.postDelayed(meterTick, 5000);
        lastScreenTick = android.os.SystemClock.elapsedRealtime();
        handler.removeCallbacks(screenTick);
        if (ScreenTime.enabled(this)) handler.post(screenTick);
    }

    @Override
    protected void onPause() {
        super.onPause();
        captureFrame(); // leaving the player (or going to picture-in-picture): keep a still for Continue watching
    }

    /**
     * Saves the picture on screen as this channel's Continue watching tile. Protected (DRM) video
     * can't be copied, so those channels keep their logo tile.
     */
    void captureFrame() {
        final String key = frameKey;
        if (key == null || !firstFrameSeen || frameProtected || player == null) return;
        View surface = playerView.getVideoSurfaceView();
        try {
            if (surface instanceof android.view.TextureView) {
                Bitmap b = ((android.view.TextureView) surface).getBitmap(640, 360);
                FrameStore.save(this, key, b);
            } else if (surface instanceof android.view.SurfaceView && Build.VERSION.SDK_INT >= 24) {
                android.view.SurfaceView sv = (android.view.SurfaceView) surface;
                if (sv.getWidth() <= 0 || sv.getHeight() <= 0 || !sv.getHolder().getSurface().isValid()) return;
                final Bitmap b = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888);
                android.view.PixelCopy.request(sv, b, result -> {
                    if (result == android.view.PixelCopy.SUCCESS) FrameStore.save(this, key, b);
                    else b.recycle();
                }, handler);
            }
        } catch (Throwable e) {
            AppLog.w("frame", "couldn't save a still: " + e.getClass().getSimpleName());
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        accountScreenTime();
        if (screenLockDialog != null) {
            screenLockDialog.dismiss();
            screenLockDialog = null;
        }
        handler.removeCallbacksAndMessages(null);
        unregisterNetworkCallback();
        waitingForNetwork = false;
        netCheckToken++;
        releasePlayer();
        restoreDisplayMode();
        saveMobileBytes();
        if (bytesTotal.get() > 0) AppLog.i("data", "player closed: " + formatBytes(bytesTotal.get()) + " used this session");
        final StatusStore st = StatusStore.get(this);
        netExec.execute(st::save);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        handler.removeCallbacks(playbackTick);
        netExec.shutdownNow();
    }

    // =====================================================================================
    // Player setup
    // =====================================================================================

    void createPlayer() {
        DefaultLoadControl loadControl = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(BufferMode.minBufferMs(bufferMode), BufferMode.maxBufferMs(bufferMode),
                        BufferMode.playbackMs(bufferMode), BufferMode.rebufferMs(bufferMode))
                .setPrioritizeTimeOverSizeThresholds(true)
                .build();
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
        DefaultRenderersFactory renderers = new DefaultRenderersFactory(this)
                .setEnableDecoderFallback(true)
                // FFmpeg audio (Dolby AC3/E-AC3, DTS…) is used only when the box can't play it itself
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON);
        if (softwareDecoders) renderers.setMediaCodecSelector(SOFTWARE_FIRST);

        player = new ExoPlayer.Builder(this, renderers)
                .setLoadControl(loadControl)
                .setTrackSelector(selector)
                .setBandwidthMeter(meter)
                .build();

        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                .setMaxVideoSize(Integer.MAX_VALUE, effectiveMaxHeight())
                .build());
        String audioLang = Store.audioLanguage(this);
        if (audioLang != null) {
            player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                    .setPreferredAudioLanguages(audioLang).build());
        }
        applyCaptionPreference();
        setupLeveller();

        playerView.setPlayer(player);
        playerView.setResizeMode(RESIZE_MODES[resizeIdx]);
        player.addListener(playerListener);
        player.addAnalyticsListener(analytics);
        player.setVideoFrameMetadataListener((presentationTimeUs, releaseTimeNs, format, mediaFormat) -> {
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

    /** Prefer software (CPU) decoders: slower but they play streams some hardware decoders reject. */
    static final MediaCodecSelector SOFTWARE_FIRST = (mimeType, secure, tunneling) -> {
        List<MediaCodecInfo> infos = new ArrayList<>(
                MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, secure, tunneling));
        Collections.sort(infos, (a, b) -> Boolean.compare(b.softwareOnly, a.softwareOnly));
        return infos;
    };

    final Player.Listener playerListener = new Player.Listener() {
        @Override
        public void onPlaybackStateChanged(int state) {
            if (state == Player.STATE_READY) {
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
                StatusStore.get(PlayerActivity.this).setOnline(playing);
                Channel orig = originalOf(playing);
                Store.addRecent(PlayerActivity.this, keyOf(orig));
                // remember which link worked, so next time we start with it
                Store.rememberCopy(PlayerActivity.this, keyOf(orig), playing == orig ? null : playing.url);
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
            } else if (state == Player.STATE_IDLE) {
                AppLog.i("play", "player idle");
            }
        }

        @Override
        public void onIsPlayingChanged(boolean isPlaying) {
            AppLog.i("play", isPlaying ? "playing" : "not playing (paused or held back)");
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
            if (info.getVisibility() == View.VISIBLE) updateInfoText();
        }

        @Override
        public void onVideoSizeChanged(VideoSize size) {
            if (size.height <= 0) return;
            String key = keyOf(list.get(index));
            if (key != null) Store.saveMeasuredHeight(PlayerActivity.this, key, size.height);
            if (info.getVisibility() == View.VISIBLE) updateInfoText();
        }
    };

    // #2 The device itself can't keep up (dropped frames): step quality down.
    final AnalyticsListener analytics = new AnalyticsListener() {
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

    void startChannel(boolean asHls) {
        if (player == null) return;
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
        DataSource.Factory dataSource = StreamKeys.wrap(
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

        player.setMediaSource(media);
        player.prepare();
        player.setPlayWhenReady(true);
        firstFrameSeen = false;
        scheduleNoVideoWatchdog(); // if nothing ever shows up, say what the player was doing
    }

    String currentKey() {
        return keyOf(list.get(index));
    }

    // =====================================================================================
    // #7 Faster channel switching
    // =====================================================================================

    void switchChannel(int delta) {
        captureFrame();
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

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        }
    }

    // =====================================================================================
    // Remote / keyboard
    // =====================================================================================

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN && list != null) {
            int code = event.getKeyCode();
            if (code >= KeyEvent.KEYCODE_0 && code <= KeyEvent.KEYCODE_9) {
                typeDigit(code - KeyEvent.KEYCODE_0);
                return true;
            }
            if (code >= KeyEvent.KEYCODE_NUMPAD_0 && code <= KeyEvent.KEYCODE_NUMPAD_9) {
                typeDigit(code - KeyEvent.KEYCODE_NUMPAD_0);
                return true;
            }
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_UP:
                case KeyEvent.KEYCODE_CHANNEL_UP:
                case KeyEvent.KEYCODE_PAGE_UP:
                    switchChannel(1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                case KeyEvent.KEYCODE_CHANNEL_DOWN:
                case KeyEvent.KEYCODE_PAGE_DOWN:
                    switchChannel(-1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                    if (event.getRepeatCount() > 0) return true;
                    if (skipButton.getVisibility() == View.VISIBLE && controls.getVisibility() != View.VISIBLE) {
                        doSkip(); // "Skip intro" / "Skip credits" is on screen: OK presses it
                        return true;
                    }
                    if (controls.getVisibility() == View.VISIBLE) togglePause();
                    else showInfo();
                    return true;
                case KeyEvent.KEYCODE_INFO:
                    showInfo();
                    return true;
                case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                case KeyEvent.KEYCODE_SPACE:
                    togglePause();
                    return true;
                case KeyEvent.KEYCODE_MEDIA_PAUSE:
                    if (player != null && player.getPlayWhenReady()) togglePause();
                    return true;
                case KeyEvent.KEYCODE_MEDIA_PLAY:
                    if (player != null && !player.getPlayWhenReady()) togglePause();
                    return true;
                case KeyEvent.KEYCODE_MEDIA_REWIND:
                    seekBy(-SEEK_STEP_MS);
                    return true;
                case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                    seekBy(SEEK_STEP_MS);
                    return true;
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    if (canSeek()) seekBy(-SEEK_STEP_MS);
                    else showPlayerMenu();
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    if (canSeek()) seekBy(SEEK_STEP_MS);
                    else cycleResize();
                    return true;
                case KeyEvent.KEYCODE_CAPTIONS:
                    showCaptionMenu();
                    return true;
                case KeyEvent.KEYCODE_MENU:
                    showPlayerMenu();
                    return true;
                default:
                    break;
            }
        }
        return super.dispatchKeyEvent(event);
    }
}
