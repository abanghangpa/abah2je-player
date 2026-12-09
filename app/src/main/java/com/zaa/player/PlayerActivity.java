package com.zaa.player;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.media.AudioManager;
import android.media.MediaFormat;
import android.media.audiofx.DynamicsProcessing;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Display;
import android.view.GestureDetector;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;
import android.widget.Toast;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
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
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;
import androidx.media3.ui.SubtitleView;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import com.zaa.player.CastController.TvTarget;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Full-screen live player.
 * Phone: swipe up/down = channel, tap = info, double-tap left/right = -10s/+10s, double-tap middle = aspect,
 *        hold = player menu.
 * Remote: ▲/▼ = channel, OK = info (OK again = pause), ◀/▶ = rewind/forward (or menu/aspect when the
 *         channel can't rewind), MENU = player menu, CC = captions.
 */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class) // uses Media3 APIs marked unstable on purpose
public class PlayerActivity extends Activity {

    private static final int MAX_RETRIES = 3;
    private static final long ZAP_DELAY_MS = 350;      // wait for rapid ▲▲▲ presses to settle
    private static final long SEEK_STEP_MS = 10_000;
    private static final int[] RESIZE_MODES = {
            AspectRatioFrameLayout.RESIZE_MODE_FIT,
            AspectRatioFrameLayout.RESIZE_MODE_FILL,
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM};
    private static final String[] RESIZE_NAMES = {"Fit", "Stretch", "Zoom"};

    /** One shared connection pool for all channels: reused connections = faster starts and switches. */
    private static okhttp3.OkHttpClient httpClient;

    private static synchronized okhttp3.OkHttpClient httpClient() {
        if (httpClient == null) {
            httpClient = new okhttp3.OkHttpClient.Builder()
                    .dns(SafeDns.INSTANCE) // gets past Wi-Fi/ISP DNS blocking (e.g. of *.workers.dev)
                    .addInterceptor(SafeDns.RETRY)
                    .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
                    .followRedirects(true)
                    .followSslRedirects(true)
                    .retryOnConnectionFailure(true)
                    .connectionPool(new okhttp3.ConnectionPool(10, 5, java.util.concurrent.TimeUnit.MINUTES))
                    .build();
        }
        return httpClient;
    }

    private final Handler handler = new Handler(Looper.getMainLooper());

    // ---------- screen-time limit ----------
    private long lastScreenTick;
    private AlertDialog screenLockDialog;
    private final Runnable screenTick = new Runnable() {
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
    private PlayerView playerView;
    private TextView info, error;
    private View controls;
    private TextView ctlName, ctlSub, ctlTile, ctlScreen, ctlQuality, ctlBehind;
    private android.widget.ProgressBar ctlProgress;
    private android.widget.ImageButton ctlPause;
    private View ctlRewind, ctlLive;
    private LogoView ctlLogo;

    // ---------- ad breaks (SCTE-35 cues) and skip intro / credits ----------
    private View adDim;
    private TextView adBadge, skipButton;
    private List<long[]> adBreaks = new ArrayList<>();
    private boolean inAdBreak;
    /** The viewer unmuted the current break: leave breaks alone until this wall-clock time. */
    private long unmutedUntilMs;
    /** Show this episode belongs to (for intro/credits marks), or null when it isn't an episode. */
    private String showKey;
    private IntroSkip.Marks marks = new IntroSkip.Marks();
    private int skipOffer = IntroSkip.NONE;
    private boolean introAutoSkipped;
    // ---------- YouTube ----------
    private int ytToken;
    private YouTube.Resolved ytNow;
    /** Quality chosen in the player for this session (overrides the Settings cap); -1 = use Settings. */
    private int sessionMaxHeight = -1;
    /** Where to continue after reloading a YouTube video at another quality. */
    private long pendingSeekMs;
    private String ytTitle;   // title to show (DeArrow's when it has one), null when not YouTube
    private String ytLine = "";
    private List<YtExtras.Segment> ytSegments = new ArrayList<>();
    private final java.util.Set<Integer> ytSkipped = new java.util.HashSet<>();

    private final Runnable playbackTick = new Runnable() {
        @Override
        public void run() {
            updateAdBreak();
            updateSkip();
            updateSponsorSkip();
            handler.postDelayed(this, 500);
        }
    };
    private final Runnable controlsTick = new Runnable() {
        @Override
        public void run() {
            if (controls == null || controls.getVisibility() != View.VISIBLE) return;
            updateControls();
            handler.postDelayed(this, 1000);
        }
    };

    private ExoPlayer player;
    private final Runnable hideInfo = () -> {
        if (info != null && (player == null || player.getPlayWhenReady())) {
            info.setVisibility(View.GONE);
            if (controls != null) controls.setVisibility(View.GONE);
        }
    };
    private List<Channel> list;
    private int index;
    private int retries;
    private boolean triedHls;
    /** Tried once as a plain stream after its "playlist" turned out not to be one. */
    private boolean triedPlain;
    private boolean asPlain;
    private boolean usingHls;
    /** MIME type forced after the server's bytes showed a DASH / Smooth Streaming manifest (link had no .mpd/.ism). */
    private String forcedMime;
    private boolean triedSniffedType;
    /** What the first response of the current attempt turned out to be ({@link StreamSniff} kind) and its Content-Type. */
    private volatile int firstSniff = StreamSniff.NOT_SEEN;
    private volatile String firstSniffType;
    private volatile String firstSniffBytes;
    /** User-Agent tried instead of the default after the server refused it (see StreamHeaders.FALLBACK_UAS). */
    private String uaOverride;
    private int uaTry;
    /** Bumped on every attempt so a previous attempt's loads can't report into this one. */
    private volatile int sniffAttempt;
    private int resizeIdx;
    private int bufferMode;
    private int qualityCap;
    private boolean captionsOn;
    private boolean manualCaption;

    // picture
    private boolean softwareDecoders;          // backup decoder after a decoder failure
    private volatile FrameRate.Estimator fpsEstimator;
    private float measuredFps;
    private int originalModeId = -1;
    private final List<Long> dropEvents = new ArrayList<>();
    private boolean dropWarned;

    // sound
    private DynamicsProcessing leveller;
    private int audioSessionId = C.AUDIO_SESSION_ID_UNSET;

    // watching
    private final Runnable startPending = () -> startChannel(false);
    private final List<Long> rebufferTimes = new ArrayList<>();
    private boolean hasBeenReady;
    private boolean backupOffered;
    /** Links already tried for the current channel (other copies of the same channel). */
    private final java.util.Set<String> triedLinks = new java.util.HashSet<>();
    private final java.util.Set<String> refreshTried = new java.util.HashSet<>();
    private final java.util.Set<String> upstreamTried = new java.util.HashSet<>();
    private boolean keepTried;
    private long startRequestedAt;
    private boolean hasBeenReadyLogged;
    private boolean firstFrameSeen;
    /** The channel whose picture is on screen now (set at its first frame), for Continue watching. */
    private String frameKey;
    private boolean frameProtected;
    private Runnable noVideoWatchdog;
    /** When a channel was swapped for another copy: copy -> the channel you originally picked. */
    private final Map<Channel, Channel> originals = new java.util.IdentityHashMap<>();

    private Channel originalOf(Channel c) {
        Channel o = originals.get(c);
        return o != null ? o : c;
    }

    // number entry: 1-2-3 on the remote jumps to channel 123
    private final StringBuilder numberTyped = new StringBuilder();
    private final Runnable commitNumber = this::goToTypedNumber;

    // ----- data meter -----
    private static final long HEAVY_BYTES_PER_HOUR = 1_500_000_000L; // warn above ~1.5 GB/hour on mobile data
    private final java.util.concurrent.atomic.AtomicLong bytesTotal = new java.util.concurrent.atomic.AtomicLong();
    private final long[] rateBytes = new long[13];   // samples every 5s -> last 60s
    private final long[] rateTimes = new long[13];
    private int rateIdx;
    private long lastSavedBytes;
    private boolean metered;
    private final java.util.Set<String> warnedChannels = new java.util.HashSet<>();
    private final androidx.media3.datasource.TransferListener meter = new androidx.media3.datasource.TransferListener() {
        @Override public void onTransferInitializing(DataSource source, androidx.media3.datasource.DataSpec spec, boolean isNetwork) {}
        @Override public void onTransferStart(DataSource source, androidx.media3.datasource.DataSpec spec, boolean isNetwork) {}
        @Override public void onTransferEnd(DataSource source, androidx.media3.datasource.DataSpec spec, boolean isNetwork) {}

        @Override
        public void onBytesTransferred(DataSource source, androidx.media3.datasource.DataSpec spec, boolean isNetwork, int bytes) {
            if (isNetwork) bytesTotal.addAndGet(bytes);
        }
    };
    private final Runnable meterTick = new Runnable() {
        @Override
        public void run() {
            sampleMeter();
            handler.postDelayed(this, 5000);
        }
    };

    // device connection
    private final ExecutorService netExec = Executors.newSingleThreadExecutor();
    private boolean waitingForNetwork;
    private int netCheckToken;
    private ConnectivityManager.NetworkCallback netCallback;
    private final Runnable networkPoll = new Runnable() {
        @Override
        public void run() {
            if (!waitingForNetwork) return;
            final int token = netCheckToken;
            netExec.execute(() -> {
                final boolean online = NetCheck.hasInternet(getApplicationContext());
                handler.post(() -> {
                    if (token != netCheckToken || !waitingForNetwork) return;
                    if (online) resumeAfterNetwork();
                    else handler.postDelayed(networkPoll, 5000);
                });
            });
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

    private boolean isTv() {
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

    // ---------- number entry ----------

    private void typeDigit(int d) {
        if (numberTyped.length() >= 5) numberTyped.setLength(0);
        numberTyped.append(d);
        info.setText("Go to channel  " + numberTyped + "_");
        info.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideInfo);
        handler.removeCallbacks(commitNumber);
        handler.postDelayed(commitNumber, 1500);
    }

    private void goToTypedNumber() {
        if (numberTyped.length() == 0) return;
        int n;
        try {
            n = Integer.parseInt(numberTyped.toString());
        } catch (NumberFormatException e) {
            n = -1;
        }
        numberTyped.setLength(0);
        int at = -1;
        for (int i = 0; i < list.size() && n >= 1; i++) {
            if (channelNumber(i) == n) {
                at = i;
                break;
            }
        }
        if (at >= 0) {
            playNow(at);
        } else {
            Toast.makeText(this, "No channel " + n + " in this list", Toast.LENGTH_SHORT).show();
            showInfo();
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
    private void captureFrame() {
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

    private void createPlayer() {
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

    private void releasePlayer() {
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
    private static final MediaCodecSelector SOFTWARE_FIRST = (mimeType, secure, tunneling) -> {
        List<MediaCodecInfo> infos = new ArrayList<>(
                MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, secure, tunneling));
        Collections.sort(infos, (a, b) -> Boolean.compare(b.softwareOnly, a.softwareOnly));
        return infos;
    };

    private final Player.Listener playerListener = new Player.Listener() {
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
    private final AnalyticsListener analytics = new AnalyticsListener() {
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

    // =====================================================================================
    // Log helpers: what the player is actually doing, in one line each
    // =====================================================================================

    /** "1280x720 h264 [avc1...]" or "none" — what the decoder got, for the log. */
    private static String formatBrief(Format f) {
        if (f == null) return "none";
        StringBuilder b = new StringBuilder();
        if (f.width > 0) b.append(f.width).append('x').append(f.height).append(' ');
        String mime = f.sampleMimeType;
        b.append(mime != null ? mime.replace("video/", "").replace("audio/", "") : "?");
        if (f.codecs != null) b.append(" [").append(f.codecs).append(']');
        return b.toString();
    }

    private static String dataTypeName(int type) {
        switch (type) {
            case C.DATA_TYPE_MANIFEST: return "playlist";
            case C.DATA_TYPE_MEDIA: return "media";
            case C.DATA_TYPE_MEDIA_INITIALIZATION: return "init segment";
            case C.DATA_TYPE_DRM: return "drm";
            default: return "type " + type;
        }
    }

    /** First 120 characters of an error page, one line, links replaced. */
    private static String bodyPreview(byte[] body) {
        if (body == null || body.length == 0) return "";
        String t = new String(body, 0, Math.min(body.length, 400), java.nio.charset.StandardCharsets.UTF_8)
                .replaceAll("https?://\\S+", "[link]").replaceAll("\\s+", " ").trim();
        return t.length() > 120 ? t.substring(0, 117) + "..." : t;
    }

    /** " · server sent a web page (HTML) (text/html)" for the log, once the first answer was looked at. */
    private String sniffNote() {
        int k = firstSniff;
        if (k == StreamSniff.NOT_SEEN) return "";
        String t = firstSniffType;
        String bytes = firstSniffBytes;
        return " · server sent " + StreamSniff.name(k) + (t != null ? " (" + t + ")" : "")
                + (bytes != null && !bytes.isEmpty() ? " · first bytes " + bytes : "");
    }

    /** "Exception: message > Cause: message" a few levels deep, links stripped. */
    private static String causeChain(Throwable e, int max) {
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

    /** "It connects but nothing shows": report what the player is doing if no frame ever renders. */
    private void scheduleNoVideoWatchdog() {
        cancelNoVideoWatchdog();
        final int forIndex = index;
        noVideoWatchdog = () -> {
            noVideoWatchdog = null;
            if (player == null || firstFrameSeen || forIndex != index) return;
            VideoSize s = player.getVideoSize();
            AppLog.w("play", "no picture after 10 s: state " + stateName(player.getPlaybackState())
                    + " · playing=" + player.isPlaying()
                    + " · playWhenReady=" + player.getPlayWhenReady()
                    + " · video " + formatBrief(player.getVideoFormat())
                    + " · audio " + formatBrief(player.getAudioFormat())
                    + " · frame " + s.width + "x" + s.height
                    + " · buffered " + Math.round(player.getTotalBufferedDuration() / 1000f) + "s");
        };
        handler.postDelayed(noVideoWatchdog, 10_000L);
    }

    private void cancelNoVideoWatchdog() {
        if (noVideoWatchdog != null) {
            handler.removeCallbacks(noVideoWatchdog);
            noVideoWatchdog = null;
        }
    }

    private static String stateName(int state) {
        switch (state) {
            case Player.STATE_IDLE: return "idle";
            case Player.STATE_BUFFERING: return "buffering";
            case Player.STATE_READY: return "ready";
            case Player.STATE_ENDED: return "ended";
            default: return "?";
        }
    }

    private static String drmName(java.util.UUID scheme) {
        if (C.WIDEVINE_UUID.equals(scheme)) return "widevine";
        if (C.PLAYREADY_UUID.equals(scheme)) return "playready";
        if (C.CLEARKEY_UUID.equals(scheme)) return "clearkey";
        return String.valueOf(scheme);
    }

    // =====================================================================================
    // Playback
    // =====================================================================================

    private void startChannel(boolean asHls) {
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

    private static boolean looksHls(String url) {
        String u = url.toLowerCase(Locale.ROOT);
        return u.contains(".m3u8") || u.contains("output=hls") || u.contains("/hls/");
    }

    private boolean isKnownProtected(Channel c) {
        if (!Store.drmBlock(this)) return false; // blocking toggled off: never stop playback here
        if (MainActivity.hasLicence(c, PlaybackQueue.sourceFor(c))) return false; // licensed: play it
        if (c.drm) return true;
        StatusStore.Entry e = c.key == null ? null : StatusStore.get(this).entry(c.key);
        return e != null && e.state == StatusStore.PROTECTED && e.urlHash == c.url.hashCode();
    }

    // ---------- data meter ----------

    @SuppressWarnings("deprecation")
    private boolean isMetered() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            return cm != null && cm.isActiveNetworkMetered();
        } catch (Exception e) {
            return false;
        }
    }

    private void sampleMeter() {
        metered = isMetered();
        rateIdx = (rateIdx + 1) % rateBytes.length;
        rateBytes[rateIdx] = bytesTotal.get();
        rateTimes[rateIdx] = System.currentTimeMillis();
        saveMobileBytes();
        if (info.getVisibility() == View.VISIBLE) updateInfoText();
        // warn once per channel when it's heavy on mobile data
        long perHour = bytesPerHour();
        Channel c = list.get(index);
        if (metered && perHour > HEAVY_BYTES_PER_HOUR && warnedChannels.add(c.url)) {
            Toast.makeText(this, "⚠ On mobile data: \"" + c.name + "\" uses about " + formatBytes(perHour)
                    + " per hour.\nHold the screen (or MENU) → Other versions for a lighter copy.", Toast.LENGTH_LONG).show();
        }
    }

    /** Download rate over the last minute, as bytes per hour (0 until there's enough data). */
    private long bytesPerHour() {
        int oldest = (rateIdx + 1) % rateBytes.length;
        long t0 = rateTimes[oldest], t1 = rateTimes[rateIdx];
        if (t0 == 0) { // fewer than 13 samples yet: use the first one we have
            for (int i = 0; i < rateTimes.length; i++) {
                int k = (oldest + i) % rateTimes.length;
                if (rateTimes[k] != 0) {
                    oldest = k;
                    t0 = rateTimes[k];
                    break;
                }
            }
        }
        long dt = t1 - t0;
        if (dt < 15_000) return 0;
        long db = rateBytes[rateIdx] - rateBytes[oldest];
        return db * 3_600_000L / dt;
    }

    private void saveMobileBytes() {
        long now = bytesTotal.get();
        long delta = now - lastSavedBytes;
        lastSavedBytes = now;
        if (metered) Store.addMobileBytes(this, delta);
    }

    static String formatBytes(long b) {
        if (b >= 1_000_000_000L) return String.format(Locale.US, "%.1f GB", b / 1e9);
        if (b >= 1_000_000L) return String.format(Locale.US, "%.0f MB", b / 1e6);
        return String.format(Locale.US, "%.0f KB", b / 1e3);
    }

    private String dataLine() {
        StringBuilder b = new StringBuilder("Data: ").append(formatBytes(bytesTotal.get())).append(" this session");
        long ph = bytesPerHour();
        if (ph > 0) b.append(" · ~").append(formatBytes(ph)).append("/hour");
        if (metered) b.append("\n📶 Mobile data today: ").append(formatBytes(Store.mobileBytesToday(this)));
        return b.toString();
    }

    private void showDrmMessage(Channel c) {
        if (tryKeyedAlternative()) return; // a version with keys may exist in another playlist
        if (tryUpstreamKeys(c)) return;    // or the list reveals where its keys come from
        showError("🔒 \"" + c.name + "\" is encrypted (DRM)\n\n"
                + "It can only be played in the broadcaster's own app, so abah2jer can't play it.\n"
                + "This isn't a problem with your internet or the app.\n\nPress ▲/▼ or swipe to change channel");
        offerBackup("is encrypted", false); // maybe another version isn't
    }

    /**
     * DRM session manager: ClearKey answered from the playlist's own key when one is written
     * there, otherwise the usual licence-server session manager.
     */
    private androidx.media3.exoplayer.drm.DrmSessionManagerProvider drmSessionManagerProvider(
            Channel c, DataSource.Factory http) {
        InlineKey inline = c.inlineKey();
        if (inline != null) {
            androidx.media3.exoplayer.drm.DrmSessionManager local =
                    new androidx.media3.exoplayer.drm.DefaultDrmSessionManager.Builder()
                            .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID,
                                    androidx.media3.exoplayer.drm.FrameworkMediaDrm.DEFAULT_PROVIDER)
                            .build(new InlineClearKeyCallback(inline));
            return item -> local;
        }
        androidx.media3.exoplayer.drm.DefaultDrmSessionManagerProvider provider =
                new androidx.media3.exoplayer.drm.DefaultDrmSessionManagerProvider();
        provider.setDrmHttpDataSourceFactory(http);
        return provider;
    }

    /** Licence settings for a channel: from the playlist line, else from the playlist's settings. */
    private MediaItem.DrmConfiguration drmConfigFor(Channel c) {
        if (c.inlineKey() != null) {
            // Key written straight into the playlist: ClearKey, answered locally (no server)
            return new MediaItem.DrmConfiguration.Builder(C.CLEARKEY_UUID).build();
        }
        String server = c.licenseServer();
        String type = c.drmType;
        Map<String, String> headers = c.licenseHeaders();
        if (server == null) {
            Source s = PlaybackQueue.sourceFor(c);
            if (s == null || s.drmLicenseUrl == null || !s.drmLicenseUrl.trim().startsWith("http")) return null;
            server = s.drmLicenseUrl.trim();
            type = s.drmType;
        }
        java.util.UUID scheme = "playready".equals(type) ? C.PLAYREADY_UUID
                : "clearkey".equals(type) ? C.CLEARKEY_UUID : C.WIDEVINE_UUID;
        MediaItem.DrmConfiguration.Builder b = new MediaItem.DrmConfiguration.Builder(scheme).setLicenseUri(server);
        if (!headers.isEmpty()) b.setLicenseRequestHeaders(headers);
        return b.build();
    }

    private static boolean isDrmError(PlaybackException e) {
        return e.errorCode >= 6000 && e.errorCode < 7000; // ERROR_CODE_DRM_*
    }

    private static boolean isDecoderError(PlaybackException e) {
        int code = e.errorCode;
        return code == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
                || code == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED
                || code == PlaybackException.ERROR_CODE_DECODING_FAILED
                || code == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES
                || code == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED;
    }

    private void handleError(PlaybackException e) {
        if (player == null) return;
        if (e.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            player.seekToDefaultPosition();
            player.prepare();
            return;
        }
        if (waitingForNetwork) return;
        if (isDrmError(e)) {
            Channel c = list.get(index);
            if (MainActivity.hasLicence(c, PlaybackQueue.sourceFor(c))) {
                if (tryKeyedAlternative()) return;   // another playlist may have fresher keys
                if (refreshSourceAndRetry(c)) return; // or the keys rotated: re-download and retry
                showError("🔒 Couldn't decrypt this channel\n" + e.getErrorCodeName()
                        + "\n\nCheck the licence details or key from your provider (playlist settings), "
                        + "or that your subscription covers this channel.\n\nPress ▲/▼ to change channel");
                return;
            }
            StatusStore.get(this).setProtected(c);
            showDrmMessage(c);
            return;
        }
        if (isNetworkError(e) && !NetCheck.hasNetwork(this)) {
            waitForNetwork();
            return;
        }
        // #3 decoder trouble: rebuild the player with software decoders and try again
        if (isDecoderError(e) && !softwareDecoders) {
            softwareDecoders = true;
            AppLog.w("play", "switching to backup decoder");
            Toast.makeText(this, "Switching to backup video decoder…", Toast.LENGTH_SHORT).show();
            releasePlayer();
            createPlayer();
            startChannel(usingHls);
            return;
        }
        Channel c = list.get(index);
        final int sniffed = firstSniff;
        // the link has no .mpd / .ism, but the server's bytes are a DASH / Smooth Streaming manifest
        if (!triedSniffedType && forcedMime == null
                && (sniffed == StreamSniff.DASH || sniffed == StreamSniff.SMOOTH)
                && (e.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
                || e.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED)) {
            triedSniffedType = true;
            forcedMime = sniffed == StreamSniff.DASH ? MimeTypes.APPLICATION_MPD : MimeTypes.APPLICATION_SS;
            AppLog.w("play", "the link is " + StreamSniff.name(sniffed) + ": retrying as that");
            startChannel(false);
            return;
        }
        // a web page / JSON instead of the stream: usually an expired or signed link that ran out.
        // A fresh copy of the playlist may carry a new one.
        if (e.errorCode == PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE && refreshExpiredLink(c, e)) {
            return;
        }
        // still a web page or nothing: many IPTV panels only serve the players they know
        if (e.errorCode == PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE && tryOtherUserAgent(c)) {
            return;
        }
        if (!triedPlain && (usingHls || looksHls(c.url)) && !YouTube.isPlayable(c.url)
                && sniffed != StreamSniff.HLS // a real playlist that's broken won't play as a plain stream either
                && e.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED) {
            // the link says playlist but the server sent something else (often a plain video stream)
            triedPlain = true;
            asPlain = true;
            AppLog.w("play", "not a playlist (" + e.getMessage() + "): retrying as a plain stream");
            startChannel(false);
            return;
        }
        if (!triedHls && !usingHls && !looksHls(c.url) && !YouTube.isPlayable(c.url)
                && e.errorCode != PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
                && e.errorCode != PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE
                // only when the answer could be HLS: not for a web page, a DASH manifest or real video
                && (sniffed == StreamSniff.NOT_SEEN || sniffed == StreamSniff.UNKNOWN
                || sniffed == StreamSniff.HLS || sniffed == StreamSniff.TEXT)) {
            triedHls = true;
            AppLog.w("play", "retrying as HLS");
            startChannel(true);
            return;
        }
        // YouTube engine: a refused (403) video gets another YouTube client, from the same spot
        if (ytNow != null && ytNow.engine != null && httpStatus(e) == 403 && engineRecoveries < 2
                && YouTube.isPlayable(c.url)) {
            engineRecoveries++;
            final String vid = ytNow.videoId;
            final long at = player != null ? player.getCurrentPosition() : 0;
            AppLog.w("play", c.name + ": YouTube refused the video (403), trying another YouTube client ("
                    + engineRecoveries + "/2)");
            showError("YouTube refused this stream, trying another way… (" + engineRecoveries + "/2)");
            final int forIndex = index;
            netExec.execute(() -> {
                try {
                    YtEngine.markRefused(vid);
                } catch (Throwable t) {
                    AppLog.w("youtube", "engine: couldn't mark the refusal: " + t.getClass().getSimpleName());
                }
                handler.post(() -> {
                    if (player == null || forIndex != index) return;
                    pendingSeekMs = at;
                    startChannel(false);
                });
            });
            return;
        }
        if (retries < MAX_RETRIES && (retryWontHelp(e) || c.isGeoBlocked())) {
            // reconnecting can't fix this: go straight to the answer
            AppLog.w("play", c.name + ": not retrying (" + e.getErrorCodeName()
                    + (httpStatus(e) > 0 ? ", HTTP " + httpStatus(e) : "") + (c.isGeoBlocked() ? ", geo-blocked" : "") + ")");
            retries = MAX_RETRIES;
        }
        if (retries < MAX_RETRIES) {
            retries++;
            AppLog.w("play", "reconnecting " + retries + "/" + MAX_RETRIES);
            showError("Reconnecting… (" + retries + "/" + MAX_RETRIES + ")");
            final boolean hls = usingHls;
            final int forIndex = index;
            handler.postDelayed(() -> {
                if (forIndex == index) startChannel(hls);
            }, 2000L * retries);
            return;
        }
        if (YouTube.isPlayable(c.url)) {
            showError("Can't play this YouTube video\n" + e.getErrorCodeName()
                    + "\n\nIf every YouTube video fails, YouTube has changed something and the app needs an update."
                    + "\n\nPress ▲/▼ or swipe to change channel");
            return;
        }
        showError("Checking your connection…");
        final int forIndex = index;
        final int token = ++netCheckToken;
        final String codeName = e.getErrorCodeName() + failureHint(list.get(index), e);
        final Channel failing = list.get(index);
        netExec.execute(() -> {
            final boolean online = NetCheck.hasInternet(getApplicationContext());
            // look inside the stream: encrypted channels answer normally but can't play here
            final int probe = online ? StreamProbe.check(failing.url,
                    StreamHeaders.forChannel(failing, sourceUa(failing))) : StreamProbe.OFFLINE;
            handler.post(() -> {
                if (player == null || token != netCheckToken || forIndex != index) return;
                if (!online) {
                    waitForNetwork();
                    return;
                }
                if (probe == StreamProbe.PROTECTED) {
                    if (MainActivity.hasLicence(failing, PlaybackQueue.sourceFor(failing))) {
                        if (tryKeyedAlternative()) return;
                        showError("🔒 Couldn't get a licence for this channel\n\nCheck the licence details "
                                + "from your provider, or that your subscription covers it.\n\nPress ▲/▼ to change channel");
                        return;
                    }
                    StatusStore.get(this).setProtected(failing);
                    showDrmMessage(failing);
                    return;
                }
                if (PlaybackQueue.sourceFor(list.get(index)) == null) {
                    // a link played on its own: nothing to move to Offline
                    AppLog.e("play", list.get(index).name + ": this link can't be played (" + codeName + ")");
                    showError("Can't play this link\n" + codeName
                            + "\n\nIf it's a web page or a playlist rather than a video stream, add it as a "
                            + "playlist instead (paste it into search, then Add as playlist).");
                    return;
                }
                StatusStore.get(this).setOffline(list.get(index));
                AppLog.e("play", list.get(index).name + ": marked offline (internet OK, channel failing)");
                if (Store.autoSwitchLinks(this) && tryAnotherCopy()) return; // same channel, another link
                showError("Can't play this channel (moved to Offline)\n" + codeName
                        + "\nYour internet is working, so the problem is on the channel's side."
                        + "\n\nPress ▲/▼ or swipe to change channel");
                offerBackup("isn't working", false); // #9
            });
        });
    }

    private static boolean isNetworkError(PlaybackException e) {
        int code = e.errorCode;
        return code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
                || code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
                || code == PlaybackException.ERROR_CODE_IO_UNSPECIFIED
                || code == PlaybackException.ERROR_CODE_TIMEOUT;
    }

    private String currentKey() {
        return keyOf(list.get(index));
    }

    private static String keyOf(Channel c) {
        if (c.key != null) return c.key;
        Source s = PlaybackQueue.sourceFor(c);
        return s == null ? null : Store.channelKey(s.id, c);
    }

    private static String sourceUa(Channel c) {
        Source s = PlaybackQueue.sourceFor(c);
        return s != null ? s.userAgent : null;
    }

    // ---------- casting to a TV ----------

    /** Finds TVs on the Wi-Fi (Google Cast and DLNA) and casts the current channel to the one picked. */
    private void showCastPicker() {
        final List<TvTarget> tvs = new ArrayList<>();
        final List<String> rows = new ArrayList<>();
        final android.widget.ArrayAdapter<String> adapter = new android.widget.ArrayAdapter<>(this,
                android.R.layout.simple_list_item_1, rows);
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("📺 Cast to TV: searching your Wi-Fi…")
                .setAdapter(adapter, (d, which) -> {
                    if (which < tvs.size()) castCurrentTo(tvs.get(which));
                })
                .setNegativeButton("Cancel", null)
                .create();
        final Runnable stopLooking = CastController.discover(this, tv -> {
            for (TvTarget t : tvs) if (t.id().equals(tv.id())) return;
            tvs.add(tv);
            rows.add(tv.name() + "\n" + tv.kind());
            adapter.notifyDataSetChanged();
            dlg.setTitle("📺 Cast to TV (" + tvs.size() + " found)");
        });
        dlg.setOnDismissListener(d -> stopLooking.run());
        dlg.show();
        handler.postDelayed(() -> {
            if (dlg.isShowing() && tvs.isEmpty()) {
                dlg.setTitle("📺 No TV found yet");
                rows.add("Make sure the TV is on and on the same Wi-Fi as this phone. Still searching…");
                adapter.notifyDataSetChanged();
            }
        }, 9000);
    }

    private void castCurrentTo(final TvTarget tv) {
        if (tv == null || list.isEmpty()) return;
        final Channel c = list.get(index);
        final int forIndex = index;
        if (player != null) player.stop();
        if (noVideoWatchdog != null) handler.removeCallbacks(noVideoWatchdog); // nothing plays here now
        noVideoWatchdog = null;
        showError("📺 Sending " + c.name + " to " + tv.name() + "…");
        CastController.cast(this, tv, c, PlaybackQueue.sourceFor(c), err -> {
            if (isFinishing() || forIndex != index) return;
            if (err == null) {
                showCasting();
                return;
            }
            boolean wasCasting = CastController.isCasting();
            new AlertDialog.Builder(this)
                    .setTitle("Couldn't cast to " + tv.name())
                    .setMessage(err + (wasCasting ? "" : "\n\nPlaying it here instead."))
                    .setPositiveButton("OK", null)
                    .show();
            if (!wasCasting) startChannel(false);
        });
    }

    private void tvSeekBy(final long deltaMs) {
        CastController.position(p -> {
            if (p == null) {
                Toast.makeText(this, "The TV didn't say where it is: try Seek…", Toast.LENGTH_SHORT).show();
                return;
            }
            long to = p[0] + deltaMs;
            if (p[1] > 0) to = Math.min(to, p[1] - 1000);
            final long target = Math.max(0, to);
            CastController.seek(target, err -> Toast.makeText(this,
                    err != null ? "Couldn't seek: " + err : "⏩ " + clock(target), Toast.LENGTH_SHORT).show());
        });
    }

    /** A slider to drag through the video on the TV, with ±10 s and ±30 s buttons. */
    private void showTvSeek() {
        final TvTarget tv = CastController.current();
        if (tv == null) return;
        final android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        final int px = (int) (getResources().getDisplayMetrics().density * 4);
        box.setPadding(px * 5, px * 3, px * 5, px);
        final TextView time = new TextView(this);
        time.setTextSize(18);
        time.setGravity(android.view.Gravity.CENTER);
        time.setText("Asking " + tv.name() + "…");
        final android.widget.SeekBar bar = new android.widget.SeekBar(this);
        bar.setEnabled(false);
        android.widget.LinearLayout row = new android.widget.LinearLayout(this);
        row.setGravity(android.view.Gravity.CENTER);
        box.addView(time);
        box.addView(bar);
        box.addView(row);
        final long[] dur = {-1};
        final boolean[] dragging = {false};
        for (final long d : new long[]{-30_000, -10_000, 10_000, 30_000}) {
            android.widget.Button b = new android.widget.Button(this);
            b.setText((d < 0 ? "−" : "+") + Math.abs(d / 1000) + "s");
            b.setAllCaps(false);
            b.setOnClickListener(v -> {
                long to = Math.max(0, bar.getProgress() * 1000L + d);
                if (dur[0] > 0) to = Math.min(to, dur[0] - 1000);
                bar.setProgress((int) (to / 1000));
                final long target = to;
                CastController.seek(target, err -> {
                    if (err != null) Toast.makeText(this, "Couldn't seek: " + err, Toast.LENGTH_SHORT).show();
                });
            });
            row.addView(b);
        }
        bar.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(android.widget.SeekBar s, int p, boolean fromUser) {
                time.setText(clock(p * 1000L) + (dur[0] > 0 ? " / " + clock(dur[0]) : ""));
            }

            @Override
            public void onStartTrackingTouch(android.widget.SeekBar s) {
                dragging[0] = true;
            }

            @Override
            public void onStopTrackingTouch(android.widget.SeekBar s) {
                dragging[0] = false;
                CastController.seek(s.getProgress() * 1000L, err -> {
                    if (err != null) Toast.makeText(PlayerActivity.this, "Couldn't seek: " + err, Toast.LENGTH_SHORT).show();
                });
            }
        });
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle("⏩ " + (CastController.nowTitle() != null ? CastController.nowTitle() : tv.name()))
                .setView(box)
                .setPositiveButton("Done", null)
                .create();
        final Runnable[] poll = new Runnable[1];
        poll[0] = () -> {
            if (!dlg.isShowing()) return;
            CastController.position(p -> {
                if (!dlg.isShowing()) return;
                if (p == null || p[1] <= 0) {
                    bar.setEnabled(false);
                    time.setText(p == null ? "The TV didn't say where it is yet…" : "🔴 Live on " + tv.name()
                            + "\n(live channels can't be dragged)");
                } else if (!dragging[0]) {
                    dur[0] = p[1];
                    bar.setEnabled(true);
                    bar.setMax((int) (p[1] / 1000));
                    bar.setProgress((int) (p[0] / 1000));
                }
            });
            handler.postDelayed(poll[0], 1000);
        };
        dlg.setOnShowListener(d -> handler.post(poll[0]));
        dlg.show();
    }

    /** What the phone shows while the TV plays. */
    private void showCasting() {
        TvTarget tv = CastController.current();
        if (tv == null) return;
        showError("📺 Playing on " + tv.name() + (CastController.isPaused() ? " (paused)" : "")
                + "\n" + (CastController.nowTitle() != null ? CastController.nowTitle() : "")
                + "\n\n▲/▼ or swipe to change channel on the TV\nMenu → Stop casting to watch here");
        showInfo();
    }

    private void stopCasting() {
        CastController.stop(this);
        error.setVisibility(View.GONE);
        startChannel(false);
    }

    private void showError(String msg) {
        error.setText(msg);
        error.setVisibility(View.VISIBLE);
    }

    // =====================================================================================
    // #7 Faster channel switching
    // =====================================================================================

    private void switchChannel(int delta) {
        captureFrame();
        int size = list.size();
        index = ((index + delta) % size + size) % size;
        resetForNewChannel();
        hasBeenReadyLogged = false;
        showInfo(); // name appears instantly...
        handler.removeCallbacks(startPending);
        handler.postDelayed(startPending, ZAP_DELAY_MS); // ...stream starts once you stop pressing
    }

    private void playNow(int newIndex) {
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

    /** The HTTP status the stream's server answered with, or 0. */
    /** Times the YouTube engine was asked for another client after a 403, for this video. */
    private int engineRecoveries;

    private static int httpStatus(PlaybackException e) {
        for (Throwable t = e.getCause(); t != null; t = t.getCause()) {
            if (t instanceof androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
                return ((androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) t).responseCode;
            }
        }
        return 0;
    }

    /** Errors that trying again won't fix: a broken/unexpected playlist, a refused or missing stream. */
    private static boolean retryWontHelp(PlaybackException e) {
        int code = e.errorCode;
        if (code == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED
                || code == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED
                || code == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
                || code == PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE) return true;
        int http = httpStatus(e);
        return http == 401 || http == 403 || http == 404 || http == 410 || http == 451;
    }

    /** Why it failed, in plain words, when we can tell. */
    private static String failureHint(Channel c, PlaybackException e) {
        int http = httpStatus(e);
        if (c.isGeoBlocked() || http == 451) {
            return "\n🌐 Geo-blocked: this channel only plays in its home country.";
        }
        if (http == 403 || http == 401) {
            return "\nThe server refused (HTTP " + http + "): often a country block or an expired link.";
        }
        if (http == 404 || http == 410) return "\nThe stream isn't there any more (HTTP " + http + ").";
        if (e.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED) {
            return "\nThe server sent something that isn't a working stream (often a block page or a broken link).";
        }
        if (e.errorCode == PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE) {
            return "\nThe server sent a web page instead of video: usually an expired link, "
                    + "a login or captcha page, or a block page.";
        }
        if (e.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED) {
            return "\nThe server's answer isn't a video format this player can read.";
        }
        return "";
    }

    private void resetForNewChannel() {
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
    private void warmUpNeighbours() {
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

    // =====================================================================================
    // #8 Pause / rewind live
    // =====================================================================================

    private boolean canSeek() {
        return player != null && player.isCurrentMediaItemSeekable() && player.getDuration() != C.TIME_UNSET
                && player.getDuration() > 30_000;
    }

    private void togglePause() {
        if (player == null) return;
        boolean play = !player.getPlayWhenReady();
        player.setPlayWhenReady(play);
        if (play && player.getPlaybackState() == Player.STATE_IDLE) player.prepare();
        showInfo();
    }

    private void seekBy(long ms) {
        if (!canSeek()) {
            Toast.makeText(this, "This channel can't be rewound", Toast.LENGTH_SHORT).show();
            return;
        }
        long target = Math.max(0, Math.min(player.getDuration(), player.getCurrentPosition() + ms));
        player.seekTo(target);
        Toast.makeText(this, ms < 0 ? "⏪ " + (-ms / 1000) + "s" : "⏩ " + (ms / 1000) + "s", Toast.LENGTH_SHORT).show();
        showInfo();
    }

    private void goLive() {
        if (player == null) return;
        player.seekToDefaultPosition();
        player.setPlayWhenReady(true);
        Toast.makeText(this, "🔴 Live", Toast.LENGTH_SHORT).show();
        showInfo();
    }

    private String liveLine() {
        if (player == null) return "";
        String s = player.getPlayWhenReady() ? "" : "⏸ Paused · ";
        if (player.isCurrentMediaItemLive()) {
            long behind = player.getCurrentLiveOffset();
            int target = BufferMode.liveOffsetMs(bufferMode);
            if (behind != C.TIME_UNSET && behind > Math.max(target, 0) + 15_000) {
                long sec = behind / 1000;
                s += String.format(Locale.US, "⏪ %d:%02d behind live", sec / 60, sec % 60);
            } else {
                s += "🔴 Live";
            }
            if (canSeek()) s += " · ◀/▶ rewind";
        }
        return s;
    }

    // =====================================================================================
    // #9 Same channel in another quality
    // =====================================================================================

    private void onRebuffer() {
        long now = System.currentTimeMillis();
        rebufferTimes.add(now);
        while (!rebufferTimes.isEmpty() && now - rebufferTimes.get(0) > 60_000) rebufferTimes.remove(0);
        if (rebufferTimes.size() >= 3) offerBackup("keeps stalling", false);
    }

    private void offerBackup(String reason, boolean fromMenu) {
        if (!fromMenu && backupOffered) return;
        backupOffered = true;
        final Channel cur = list.get(index);
        List<Channel> pool = PlaybackQueue.versionsIndex != null
                ? PlaybackQueue.versionsIndex.get(cur.baseName())
                : (PlaybackQueue.allChannels != null ? PlaybackQueue.allChannels : list);
        final List<Channel> alts = ChannelMatch.alternatives(cur, pool);
        if (alts.isEmpty()) {
            if (fromMenu) Toast.makeText(this, "No other version of this channel found", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] labels = new String[alts.size()];
        for (int i = 0; i < alts.size(); i++) {
            Channel a = alts.get(i);
            String tier = Quality.fromName(a.name);
            labels[i] = a.name + (tier != null ? "  ·  " + tier : "") + "  ·  " + a.group;
        }
        new AlertDialog.Builder(this)
                .setTitle(fromMenu ? "Other versions of " + cur.name : cur.name + " " + reason + ". Try another version?")
                .setItems(labels, (d, which) -> playAlternative(alts.get(which)))
                .setNegativeButton(fromMenu ? "Close" : "Keep watching", null)
                .show();
    }

    /**
     * The channel's links (Link 1, Link 2, …) to pick from, and whether a failing link switches to the
     * next one by itself.
     */
    private void showLinks() {
        final Channel cur = list.get(index);
        final Channel first = originalOf(cur);
        final List<Channel> links = new ArrayList<>();
        links.add(first);
        for (Channel x : Dedupe.copiesOf(first, PlaybackQueue.copiesIndex, PlaybackQueue.allChannels)) {
            if (!Dedupe.urlKey(x).equals(Dedupe.urlKey(first))) links.add(x);
        }
        if (!links.contains(cur)) {
            boolean listed = false;
            for (Channel x : links) if (Dedupe.urlKey(x).equals(Dedupe.urlKey(cur))) listed = true;
            if (!listed) links.add(cur);
        }
        StatusStore status = StatusStore.get(this);
        String[] labels = new String[links.size()];
        for (int i = 0; i < links.size(); i++) {
            Channel x = links.get(i);
            String state = Dedupe.urlKey(x).equals(Dedupe.urlKey(cur)) ? "Playing"
                    : status.isOffline(x) ? "Offline" : status.isOnline(x) ? "Online" : "";
            labels[i] = "Link " + (i + 1) + (state.isEmpty() ? "" : "  ·  " + state);
        }
        final boolean[] auto = {Store.autoSwitchLinks(this)};
        new AlertDialog.Builder(this)
                .setTitle(cur.name + " · " + links.size() + " links")
                .setItems(labels, (d, which) -> {
                    Channel pick = links.get(which);
                    if (Dedupe.urlKey(pick).equals(Dedupe.urlKey(cur))) return;
                    AppLog.i("play", "link " + (which + 1) + " picked: " + AppLog.safe(pick.url));
                    if (pick != first) originals.put(pick, first);
                    else originals.remove(pick);
                    list.set(index, pick);
                    playNow(index);
                })
                .setPositiveButton(auto[0] ? "Auto-switch: on" : "Auto-switch: off", (d, w) -> {
                    Store.setAutoSwitchLinks(this, !auto[0]);
                    Toast.makeText(this, !auto[0] ? "A failing link now switches to the next one"
                            : "A failing link no longer switches by itself", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    /** Silently switches to another link for the same channel name, if one hasn't been tried yet. */
    private boolean tryAnotherCopy() {
        Channel cur = list.get(index);
        triedLinks.add(Dedupe.urlKey(cur));
        for (Channel copy : Dedupe.copiesOf(cur, PlaybackQueue.copiesIndex,
                PlaybackQueue.allChannels != null ? PlaybackQueue.allChannels : list)) {
            if (triedLinks.contains(Dedupe.urlKey(copy))) continue;
            triedLinks.add(Dedupe.urlKey(copy));
            Source s = PlaybackQueue.sourceFor(copy);
            AppLog.w("play", "switching to another copy" + (s != null ? " from " + s.name : "") + ": " + AppLog.safe(copy.url));
            Toast.makeText(this, "This link isn't working, trying another copy"
                    + (s != null && !s.name.isEmpty() ? " from " + s.name : "") + "…", Toast.LENGTH_SHORT).show();
            originals.put(copy, originalOf(cur));
            list.set(index, copy);
            keepTried = true;
            playNow(index);
            return true;
        }
        return false;
    }

    /**
     * The list stripped the keys but its companion file (Name/URL/Source) reveals the upstream
     * playlist the channel came from: fetch that list and take over its keys — automatically.
     */
    private boolean tryUpstreamKeys(Channel c) {
        final Source s = PlaybackQueue.sourceFor(c);
        if (s == null || !upstreamTried.add(c.url)) return false;
        showError("🔒 \"" + c.name + "\" is encrypted and this list carries no keys.\n\n"
                + "Fetching keys from the upstream list…");
        netExec.execute(() -> {
            final boolean got = ChannelLoader.harvestKeys(getApplicationContext(), s, c);
            handler.post(() -> {
                if (player == null || index >= list.size() || !list.get(index).url.equals(c.url)) return;
                if (got) {
                    startChannel(usingHls);
                } else {
                    showError("🔒 \"" + c.name + "\" is encrypted (DRM)\n\n"
                            + "It can only be played in the broadcaster's own app, so abah2jer can't play it.\n"
                            + "This isn't a problem with your internet or the app.\n\n"
                            + "Press ▲/▼ or swipe to change channel");
                    offerBackup("is encrypted", false);
                }
            });
        });
        return true;
    }

    /** Silently switches to a version of this channel that has key material (another playlist). */
    private boolean tryKeyedAlternative() {
        Channel cur = list.get(index);
        List<Channel> pool = PlaybackQueue.versionsIndex != null
                ? PlaybackQueue.versionsIndex.get(cur.baseName())
                : (PlaybackQueue.allChannels != null ? PlaybackQueue.allChannels : list);
        for (Channel alt : ChannelMatch.alternatives(cur, pool)) {
            if (triedLinks.contains(Dedupe.urlKey(alt))) continue;
            if (!MainActivity.hasLicence(alt, PlaybackQueue.sourceFor(alt))) continue;
            Source s = PlaybackQueue.sourceFor(alt);
            Toast.makeText(this, "Trying the version with keys"
                    + (s != null && !s.name.isEmpty() ? " from " + s.name : "") + "…",
                    Toast.LENGTH_SHORT).show();
            triedLinks.add(Dedupe.urlKey(cur));
            triedLinks.add(Dedupe.urlKey(alt));
            keepTried = true;
            originals.put(alt, originalOf(cur));
            playAlternative(alt);
            return true;
        }
        return false;
    }

    /**
     * The keys may have rotated: re-download the channel's playlist (fresh keys land in the
     * cache too), swap in the re-parsed channel and try again — once per link per session.
     */
    private boolean refreshSourceAndRetry(Channel c) {
        final Source s = PlaybackQueue.sourceFor(c);
        if (s == null || !refreshTried.add(c.url)) return false;
        showError("🔒 Couldn't decrypt \"" + c.name + "\" — the keys may have changed.\n\n"
                + "Updating the playlist and retrying…");
        netExec.execute(() -> {
            Channel updated = null;
            try {
                for (Channel x : ChannelLoader.load(getApplicationContext(), s, true)) {
                    if (x.url.equals(c.url)) {
                        updated = x;
                        break;
                    }
                }
            } catch (Exception ignored) {
            }
            final Channel fresh = updated;
            handler.post(() -> {
                if (player == null || index >= list.size()) return;
                if (!list.get(index).url.equals(c.url)) return; // user moved on
                if (fresh == null) {
                    showError("🔒 Couldn't decrypt \"" + c.name + "\"\n\nCouldn't update the playlist "
                            + "to check for new keys — use Refresh in the channel list.\n\n"
                            + "Press ▲/▼ to change channel");
                    return;
                }
                originals.put(fresh, originalOf(c));
                list.set(index, fresh);
                startChannel(usingHls);
            });
        });
        return true;
    }

    /**
     * The server sent a web page instead of the stream, which usually means the link expired (signed
     * links, tokens). Loads the playlist again and plays the channel's new link. When there's no
     * newer link, carries on with the usual failure handling.
     */
    private boolean refreshExpiredLink(Channel c, PlaybackException e) {
        final Source s = PlaybackQueue.sourceFor(c);
        if (s == null || !refreshTried.add(c.url)) return false;
        AppLog.w("play", c.name + ": web page instead of the stream (expired link?): reloading the playlist");
        showError("\"" + c.name + "\": the link may have expired.\n\nUpdating the playlist and retrying…");
        final String key = keyOf(c);
        netExec.execute(() -> {
            Channel updated = null;
            try {
                for (Channel x : ChannelLoader.load(getApplicationContext(), s, true)) {
                    // the link itself changes when it's renewed, so match by channel, not by link
                    String xKey = x.key != null ? x.key : Store.channelKey(s.id, x);
                    boolean same = (key != null && key.equals(xKey))
                            || (x.name.equals(c.name) && java.util.Objects.equals(x.group, c.group));
                    if (same) {
                        updated = x;
                        break;
                    }
                }
            } catch (Exception ignored) {
            }
            final Channel fresh = updated;
            handler.post(() -> {
                if (player == null || index >= list.size()) return;
                if (!list.get(index).url.equals(c.url)) return; // user moved on
                if (fresh == null || fresh.url.equals(c.url)) {
                    AppLog.w("play", c.name + ": the playlist has no newer link for it");
                    handleError(e); // the link is in refreshTried now: goes on to the usual checks
                    return;
                }
                AppLog.i("play", c.name + ": the playlist has a new link, retrying");
                originals.put(fresh, originalOf(c));
                list.set(index, fresh);
                startChannel(usingHls);
            });
        });
        return true;
    }

    /**
     * Plays the channel again with the next User-Agent from {@link StreamHeaders#FALLBACK_UAS}.
     * Only when neither the channel nor its playlist chose one: a chosen User-Agent is kept.
     */
    private boolean tryOtherUserAgent(Channel c) {
        if (c.headers.containsKey(Channel.UA)) return false;
        String playlistUa = sourceUa(c);
        if (playlistUa != null && !playlistUa.trim().isEmpty()) return false;
        String usual = StreamHeaders.forChannel(c, null).get(Channel.UA);
        while (uaTry < StreamHeaders.FALLBACK_UAS.length) {
            String next = StreamHeaders.FALLBACK_UAS[uaTry++];
            if (next.equals(usual) || next.equals(uaOverride)) continue;
            uaOverride = next;
            AppLog.w("play", c.name + ": refused with this User-Agent, trying \"" + next + "\"");
            showError("The server refused the stream, trying another way… (" + uaTry + "/"
                    + StreamHeaders.FALLBACK_UAS.length + ")");
            startChannel(usingHls);
            return true;
        }
        return false;
    }

    private void playAlternative(Channel alt) {
        int pos = list.indexOf(alt);
        if (pos < 0) {
            list.add(index + 1, alt);
            pos = index + 1;
        }
        playNow(pos);
    }

    // =====================================================================================
    // #1 Match the TV's refresh rate to the stream
    // =====================================================================================

    private void onFrameRateMeasured(float fps) {
        measuredFps = fps;
        if (info.getVisibility() == View.VISIBLE) updateInfoText();
        if (!Store.matchFrameRate(this) || Build.VERSION.SDK_INT < 23) return;
        try {
            Display display = getWindowManager().getDefaultDisplay();
            Display.Mode cur = display.getMode();
            Display.Mode[] supported = display.getSupportedModes();
            int[][] modes = new int[supported.length][];
            for (int i = 0; i < supported.length; i++) {
                Display.Mode m = supported[i];
                modes[i] = new int[]{m.getModeId(), m.getPhysicalWidth(), m.getPhysicalHeight(),
                        Math.round(m.getRefreshRate() * 1000)};
            }
            int pick = FrameRate.pickMode(fps, modes, cur.getPhysicalWidth(), cur.getPhysicalHeight(),
                    cur.getRefreshRate());
            if (pick <= 0 || pick == cur.getModeId()) return;
            if (originalModeId == -1) originalModeId = cur.getModeId();
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.preferredDisplayModeId = pick;
            getWindow().setAttributes(lp);
            AppLog.i("display", "frame rate " + fpsText(fps) + " fps: switching TV refresh rate");
            for (Display.Mode m : supported) {
                if (m.getModeId() == pick) {
                    Toast.makeText(this, String.format(Locale.US, "TV set to %.0fHz for smooth %s fps",
                            m.getRefreshRate(), fpsText(fps)), Toast.LENGTH_SHORT).show();
                }
            }
        } catch (Exception ignored) {
            // some boxes refuse mode changes; playback continues normally
        }
    }

    private void restoreDisplayMode() {
        if (originalModeId == -1 || Build.VERSION.SDK_INT < 23) return;
        try {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.preferredDisplayModeId = 0; // back to the system default
            getWindow().setAttributes(lp);
        } catch (Exception ignored) {
        }
        originalModeId = -1;
    }

    private static String fpsText(float fps) {
        return Math.abs(fps - Math.round(fps)) < 0.01f ? String.valueOf(Math.round(fps))
                : String.format(Locale.US, "%.2f", fps);
    }

    // =====================================================================================
    // #2 Device struggling (dropped frames) -> lower quality
    // =====================================================================================

    private void onHeavyFrameDrops(long when) {
        if (player == null) return;
        dropEvents.add(when);
        while (!dropEvents.isEmpty() && when - dropEvents.get(0) > 60_000) dropEvents.remove(0);
        if (dropEvents.size() < 2) return;
        dropEvents.clear();
        Format f = player.getVideoFormat();
        int curH = f != null ? f.height : 0;
        int lower = 0;
        for (Tracks.Group g : player.getCurrentTracks().getGroups()) {
            if (g.getType() != C.TRACK_TYPE_VIDEO) continue;
            for (int i = 0; i < g.length; i++) {
                int h = g.getTrackFormat(i).height;
                if (g.isTrackSupported(i) && h > 0 && h < curH && h > lower) lower = h;
            }
        }
        if (lower > 0) {
            AppLog.w("play", "device dropping frames at " + curH + "p: lowering to " + lower + "p");
            player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                    .setMaxVideoSize(Integer.MAX_VALUE, lower).build());
            Toast.makeText(this, "This device is struggling with " + curH + "p, switched to " + lower + "p",
                    Toast.LENGTH_LONG).show();
        } else if (!dropWarned) {
            dropWarned = true;
            Toast.makeText(this, "This channel is heavy for this device (dropping frames)."
                    + " Try another version from the menu.", Toast.LENGTH_LONG).show();
        }
    }

    // =====================================================================================
    // #4 Even out volume between channels
    // =====================================================================================

    private void setupLeveller() {
        if (Build.VERSION.SDK_INT < 28 || !Store.levelVolume(this)) return;
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            audioSessionId = am.generateAudioSessionId();
            player.setAudioSessionId(audioSessionId);
            DynamicsProcessing.Config config = new DynamicsProcessing.Config.Builder(
                    DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, 2,
                    false, 0, false, 0, false, 0, true).build();
            leveller = new DynamicsProcessing(0, audioSessionId, config);
            // Lift quiet channels, then hold everything under a common ceiling
            leveller.setInputGainAllChannelsTo(6f);
            leveller.setLimiterAllChannelsTo(new DynamicsProcessing.Limiter(
                    true, true, 0, 5f, 250f, 8f, -14f, 4f));
            leveller.setEnabled(true);
        } catch (Exception e) {
            leveller = null; // not supported on this device: plain audio
        }
    }

    // =====================================================================================
    // #5/#6 Audio tracks
    // =====================================================================================

    private static String audioLabel(Format f) {
        String lang = f.language != null && !f.language.isEmpty() && !"und".equals(f.language)
                ? new Locale(f.language).getDisplayLanguage(Locale.ENGLISH) : null;
        String name = f.label != null && !f.label.isEmpty() ? f.label : lang != null ? lang : "Audio";
        String mime = f.sampleMimeType == null ? "" : f.sampleMimeType;
        String codec = MimeTypes.AUDIO_AC3.equals(mime) ? "Dolby Digital"
                : MimeTypes.AUDIO_E_AC3.equals(mime) || MimeTypes.AUDIO_E_AC3_JOC.equals(mime) ? "Dolby Digital Plus"
                : MimeTypes.AUDIO_AC4.equals(mime) ? "Dolby AC-4"
                : MimeTypes.AUDIO_DTS.equals(mime) ? "DTS" : null;
        String ch = f.channelCount >= 6 ? "5.1" : f.channelCount == 2 ? "stereo" : f.channelCount == 1 ? "mono" : null;
        StringBuilder b = new StringBuilder(name);
        if (codec != null) b.append(" · ").append(codec);
        if (ch != null) b.append(" · ").append(ch);
        return b.toString();
    }

    private void showAudioMenu() {
        if (player == null) return;
        final List<String> labels = new ArrayList<>();
        final List<Runnable> actions = new ArrayList<>();
        int checked = -1;
        for (Tracks.Group g : player.getCurrentTracks().getGroups()) {
            if (g.getType() != C.TRACK_TYPE_AUDIO) continue;
            for (int i = 0; i < g.length; i++) {
                if (!g.isTrackSupported(i)) continue;
                final Format f = g.getTrackFormat(i);
                final TrackSelectionOverride choice = new TrackSelectionOverride(g.getMediaTrackGroup(), i);
                labels.add(audioLabel(f));
                if (g.isTrackSelected(i)) checked = labels.size() - 1;
                actions.add(() -> {
                    player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                            .setOverrideForType(choice).build());
                    if (f.language != null && !"und".equals(f.language)) {
                        Store.setAudioLanguage(this, f.language); // default for other channels
                        Store.rememberAudio(this, keyOf(originalOf(list.get(index))), f.language);
                    }
                });
            }
        }
        boolean level = Store.levelVolume(this);
        labels.add((level ? "✓ " : "") + "Even out volume between channels");
        actions.add(() -> {
            Store.setLevelVolume(this, !level);
            Toast.makeText(this, "Volume levelling " + (!level ? "on" : "off") + " (from next channel)",
                    Toast.LENGTH_SHORT).show();
        });
        labels.add("About lip-sync & surround sound…");
        actions.add(this::showAudioHelp);

        new AlertDialog.Builder(this)
                .setTitle(labels.size() > 2 ? "Audio" : "Audio (this channel has one track)")
                .setSingleChoiceItems(labels.toArray(new String[0]), checked, (d, which) -> {
                    d.dismiss();
                    actions.get(which).run();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private void showAudioHelp() {
        new AlertDialog.Builder(this)
                .setTitle("Lip-sync & surround")
                .setMessage("Lip-sync: abah2jer uses the delay that your Bluetooth speaker or headphones report to "
                        + "Android, so sound and picture normally line up by themselves. If they don't, the "
                        + "headset is reporting the wrong delay. Try reconnecting it, or the developer option "
                        + "'Disable Bluetooth A2DP hardware offload'.\n\n"
                        + "Surround: when the box is connected over HDMI to a soundbar or receiver that supports "
                        + "Dolby, abah2jer sends Dolby Digital / Digital Plus to it untouched. Check the TV box's "
                        + "sound settings: set the audio output to 'Auto' or 'Passthrough'.")
                .setPositiveButton("OK", null)
                .show();
    }

    // =====================================================================================
    // Captions
    // =====================================================================================

    private void applyCaptionPreference() {
        if (player == null) return;
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !captionsOn)
                .setPreferredTextLanguages("ms", "en")
                .setSelectUndeterminedTextLanguage(true)
                .build());
    }

    private static String trackLabel(Format f) {
        String lang = f.language != null && !f.language.isEmpty() && !"und".equals(f.language)
                ? new Locale(f.language).getDisplayLanguage(Locale.ENGLISH) : null;
        String mime = (f.sampleMimeType + " " + f.codecs).toLowerCase(Locale.ROOT);
        boolean cc = mime.contains("608") || mime.contains("708");
        String base = f.label != null && !f.label.isEmpty() ? f.label
                : lang != null ? lang : cc ? "Closed captions" : "Subtitles";
        if (cc && !base.toLowerCase(Locale.ROOT).contains("caption")) base += " (CC)";
        return base;
    }

    private String captionLine() {
        String state = null;
        boolean any = false;
        for (Tracks.Group g : player.getCurrentTracks().getGroups()) {
            if (g.getType() != C.TRACK_TYPE_TEXT) continue;
            for (int i = 0; i < g.length; i++) {
                if (!g.isTrackSupported(i)) continue;
                any = true;
                if (g.isTrackSelected(i)) state = trackLabel(g.getTrackFormat(i));
            }
        }
        if (!any) state = "none in this stream";
        else if (!captionsOn || state == null) state = "off";
        return "CC: " + state;
    }

    private void showCaptionMenu() {
        if (player == null) return;
        final List<String> labels = new ArrayList<>();
        final List<Runnable> actions = new ArrayList<>();
        int checked = 0;
        labels.add("Off");
        actions.add(() -> setCaptions(false, null));
        labels.add("Auto (show captions when available)");
        actions.add(() -> setCaptions(true, null));
        if (captionsOn) checked = 1;
        boolean any = false;
        for (Tracks.Group g : player.getCurrentTracks().getGroups()) {
            if (g.getType() != C.TRACK_TYPE_TEXT) continue;
            for (int i = 0; i < g.length; i++) {
                if (!g.isTrackSupported(i)) continue;
                any = true;
                final TrackSelectionOverride choice = new TrackSelectionOverride(g.getMediaTrackGroup(), i);
                labels.add(trackLabel(g.getTrackFormat(i)));
                actions.add(() -> setCaptions(true, choice));
                if (captionsOn && manualCaption && g.isTrackSelected(i)) checked = labels.size() - 1;
            }
        }
        if (!any) {
            labels.add("(This channel has no captions)");
            actions.add(() -> { });
        }
        if (Build.VERSION.SDK_INT >= 29) {
            labels.add("📱 Use phone's Live Caption (any channel)…");
            actions.add(this::openLiveCaptionHelp);
        }
        new AlertDialog.Builder(this)
                .setTitle("Captions")
                .setSingleChoiceItems(labels.toArray(new String[0]), checked, (d, which) -> {
                    d.dismiss();
                    actions.get(which).run();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private void setCaptions(boolean on, TrackSelectionOverride choice) {
        captionsOn = on;
        manualCaption = on && choice != null;
        Store.setCaptionsOn(this, on);
        applyCaptionPreference();
        if (on && choice != null && player != null) {
            player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                    .setOverrideForType(choice).build());
        }
        Toast.makeText(this, on ? "Captions on" : "Captions off", Toast.LENGTH_SHORT).show();
    }

    private void openLiveCaptionHelp() {
        new AlertDialog.Builder(this)
                .setTitle("Phone Live Caption")
                .setMessage("Android can caption any audio on this phone, including channels with no captions.\n\n"
                        + "Quick way: press a volume button, then tap the CC icon under the volume slider.\n\n"
                        + "Or: Settings → Accessibility → Live Caption.\n\n"
                        + "Available on many Android 10+ phones. Mostly English; not on most TV boxes.")
                .setPositiveButton("Open settings", (d, w) -> {
                    try {
                        startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                    } catch (Exception ignored) {
                    }
                })
                .setNegativeButton("Close", null)
                .show();
    }

    // =====================================================================================
    // Device connection
    // =====================================================================================

    private void registerNetworkCallback() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            netCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    handler.postDelayed(() -> {
                        if (waitingForNetwork) handler.post(networkPoll);
                    }, 1500);
                }
            };
            cm.registerNetworkCallback(new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), netCallback);
        } catch (Exception ignored) {
            netCallback = null;
        }
    }

    private void unregisterNetworkCallback() {
        if (netCallback == null) return;
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) cm.unregisterNetworkCallback(netCallback);
        } catch (Exception ignored) {
        }
        netCallback = null;
    }

    private void waitForNetwork() {
        AppLog.w("network", "no internet on this device: waiting");
        waitingForNetwork = true;
        netCheckToken++;
        retries = 0;
        showError("No internet connection on this device\n\n"
                + "The channel isn't the problem. Playback resumes automatically when you're back online.");
        handler.removeCallbacks(networkPoll);
        handler.postDelayed(networkPoll, 3000);
    }

    private void resumeAfterNetwork() {
        AppLog.i("network", "internet back: resuming");
        waitingForNetwork = false;
        netCheckToken++;
        retries = 0;
        error.setVisibility(View.GONE);
        startChannel(usingHls);
        showInfo();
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
    // Info overlay & menus
    // =====================================================================================

    private void updateInfoText() {
        Channel c = list.get(index);
        StringBuilder t = new StringBuilder().append(channelNumber(index)).append("   ")
                .append(ytTitle != null ? ytTitle : c.name).append('\n').append(c.group);
        if (!ytLine.isEmpty()) t.append('\n').append(ytLine);
        if (player != null) {
            Format f = player.getVideoFormat();
            if (f != null) {
                float fps = measuredFps > 0 ? measuredFps : f.frameRate;
                String q = Quality.describe(f.width, f.height, fps, f.bitrate);
                if (!q.isEmpty()) t.append('\n').append(q);
            }
            t.append('\n').append(qualityLine(f));
            t.append('\n').append(captionLine());
            t.append("\nBuffer ").append(Math.round(player.getTotalBufferedDuration() / 1000f)).append("s · ")
                    .append(BufferMode.NAMES[bufferMode]);
            if (softwareDecoders) t.append(" · backup decoder");
            t.append('\n').append(dataLine());
            String live = liveLine();
            if (!live.isEmpty()) t.append('\n').append(live);
            t.append("\nHold screen / MENU for options");
        }
        info.setText(t.toString());
    }

    private String qualityLine(Format playing) {
        int maxAvailable = 0, variants = 0;
        for (Tracks.Group g : player.getCurrentTracks().getGroups()) {
            if (g.getType() != C.TRACK_TYPE_VIDEO) continue;
            for (int i = 0; i < g.length; i++) {
                if (!g.isTrackSupported(i)) continue;
                variants++;
                int h = g.getTrackFormat(i).height;
                if (h > maxAvailable) maxAvailable = h;
            }
        }
        int playingHeight = playing != null ? playing.height : 0;
        return QualityCap.describe(qualityCap, playingHeight, maxAvailable, variants);
    }

    private void showInfo() {
        if (Build.VERSION.SDK_INT >= 24 && isInPictureInPictureMode()) return;
        updateInfoText();
        // phone: the controls say enough; TV: the stream details show with them
        info.setVisibility(isTv() ? View.VISIBLE : View.GONE);
        controls.setVisibility(View.VISIBLE);
        updateControls();
        handler.removeCallbacks(controlsTick);
        handler.postDelayed(controlsTick, 1000);
        handler.removeCallbacks(hideInfo);
        handler.postDelayed(hideInfo, 4000);
    }

    /** Stream details on request (phone menu). */
    private void showDetails() {
        updateInfoText();
        info.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideInfo);
        handler.postDelayed(hideInfo, 8000);
    }

    // ---------- on-screen controls ----------

    private static final int[] TILE_COLORS = {0xFFE4572E, 0xFF3DA9FC, 0xFFFFC94D, 0xFF4ADE80,
            0xFFF472B6, 0xFFA78BFA, 0xFFFB923C, 0xFF2DD4BF};

    private void setUpControls() {
        controls = findViewById(R.id.controls);
        ctlName = findViewById(R.id.ctlName);
        ctlSub = findViewById(R.id.ctlSub);
        ctlTile = findViewById(R.id.ctlTile);
        ctlScreen = findViewById(R.id.ctlScreen);
        ctlQuality = findViewById(R.id.ctlQuality);
        ctlQuality.setOnClickListener(v -> showQualityMenu()); // tap the quality badge to change it
        ctlBehind = findViewById(R.id.ctlBehind);
        ctlProgress = findViewById(R.id.ctlProgress);
        ctlPause = findViewById(R.id.ctlPause);
        ctlRewind = findViewById(R.id.ctlRewind);
        ctlLive = findViewById(R.id.ctlLive);
        ctlLogo = findViewById(R.id.ctlLogo);
        ctlLogo.setFallback(ctlTile);
        findViewById(R.id.ctlBack).setOnClickListener(v -> finish());
        findViewById(R.id.ctlVersions).setOnClickListener(v -> offerBackup("", true));
        findViewById(R.id.ctlAudio).setOnClickListener(v -> showAudioMenu());
        findViewById(R.id.ctlCaptions).setOnClickListener(v -> showCaptionMenu());
        findViewById(R.id.ctlResize).setOnClickListener(v -> {
            cycleResize();
            showInfo();
        });
        ctlRewind.setOnClickListener(v -> seekBy(-30_000));
        ctlPause.setOnClickListener(v -> togglePause());
        ctlLive.setOnClickListener(v -> goLive());
    }

    private android.graphics.drawable.GradientDrawable roundRect(int color, float radiusDp) {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radiusDp * getResources().getDisplayMetrics().density);
        return g;
    }

    private void updateControls() {
        if (list == null || list.isEmpty()) return;
        Channel c = list.get(index);
        ctlName.setText(ytTitle != null ? ytTitle : c.name);
        String group = c.group == null ? "" : c.group;
        ctlSub.setText("CH " + channelNumber(index) + (group.isEmpty() ? "" : " · " + group));
        String initial = "?";
        for (int i = 0; c.name != null && i < c.name.length(); i++) {
            if (Character.isLetterOrDigit(c.name.charAt(i))) {
                initial = String.valueOf(Character.toUpperCase(c.name.charAt(i)));
                break;
            }
        }
        ctlTile.setText(initial);
        int h = c.name == null ? 0 : c.name.hashCode();
        ctlTile.setTextColor(TILE_COLORS[Math.abs(h % TILE_COLORS.length)]);
        if (!java.util.Objects.equals(c.logo, ctlLogo.getTag())) LogoLoader.load(c.logo, ctlLogo);

        // quality of what's playing now
        Format f = player != null ? player.getVideoFormat() : null;
        String tier = f != null ? Quality.fromHeight(f.height) : null;
        if (tier != null) {
            int col = Quality.UHD.equals(tier) ? 0xFF7B4FD6 : Quality.FHD.equals(tier) ? 0xFF2E7D4F
                    : Quality.HD.equals(tier) ? 0xFF2D6FA3 : 0xFF3A424D;
            ctlQuality.setText(Quality.badge(tier));
            ctlQuality.setBackground(roundRect(col, 6));
            ctlQuality.setVisibility(View.VISIBLE);
        } else {
            ctlQuality.setVisibility(View.GONE);
        }

        if (ScreenTime.enabled(this)) {
            long left = ScreenTime.remainingMs(this);
            ctlScreen.setText(left == Long.MAX_VALUE ? "No limit today" : ScreenTime.formatMs(left) + " left");
            ctlScreen.setVisibility(View.VISIBLE);
        } else {
            ctlScreen.setVisibility(View.GONE);
        }

        boolean playing = player != null && player.getPlayWhenReady();
        ctlPause.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
        ctlPause.setContentDescription(playing ? "Pause" : "Play");

        // channels without a rewind window (most .ts streams): no bar, no -30 s, no Go to live; just Pause + LIVE
        boolean seek = canSeek();
        int vis = seek ? View.VISIBLE : View.GONE;
        ctlBehind.setVisibility(vis);
        ctlProgress.setVisibility(vis);
        ctlRewind.setVisibility(vis);
        ctlLive.setVisibility(vis);
        if (seek) {
            long dur = player.getDuration(), pos = player.getCurrentPosition();
            long behind = Math.max(0, dur - pos);
            ctlProgress.setProgress((int) (1000L * pos / Math.max(1, dur)));
            boolean atLive = behind < 15_000;
            ctlBehind.setText(atLive ? "Live" : formatBehind(behind) + " behind live");
            ctlLive.setEnabled(!atLive);
        }
    }

    /** The channel's stable number (same as on the main screen), else its place in this list. */
    private int channelNumber(int i) {
        if (PlaybackQueue.numbers != null && i >= 0 && i < list.size()) {
            Integer n = PlaybackQueue.numbers.get(originalOf(list.get(i)));
            if (n != null) return n;
        }
        return i + 1;
    }

    // ---------- quality picker ----------

    private int effectiveMaxHeight() {
        return sessionMaxHeight >= 0 ? sessionMaxHeight : QualityCap.maxHeight(qualityCap);
    }

    private String qualityLabel() {
        Format f = player != null ? player.getVideoFormat() : null;
        String now = f != null && f.height > 0 ? f.height + "p" : "…";
        return sessionMaxHeight < 0 ? QualityCap.NAMES[QualityCap.clamp(qualityCap)] + " · " + now
                : (sessionMaxHeight == Integer.MAX_VALUE ? "Auto · " + now : now);
    }

    /** Lists the qualities this stream really offers and switches to the chosen one. */
    private void showQualityMenu() {
        if (player == null || list == null || list.isEmpty()) return;
        // NewPipe videos reload at the chosen height; engine videos switch like any adaptive stream
        final boolean ytVideo = ytNow != null && !ytNow.live && ytNow.engine == null;
        final List<Integer> hs = new ArrayList<>();
        if (ytVideo) {
            hs.addAll(ytNow.heights);
        } else {
            for (Tracks.Group g : player.getCurrentTracks().getGroups()) {
                if (g.getType() != C.TRACK_TYPE_VIDEO) continue;
                for (int i = 0; i < g.length; i++) {
                    int h = g.getTrackFormat(i).height;
                    if (g.isTrackSupported(i) && h > 0 && !hs.contains(h)) hs.add(h);
                }
            }
            Collections.sort(hs, Collections.reverseOrder());
        }
        Format now = player.getVideoFormat();
        final int playing = now != null ? now.height : 0;
        if (hs.size() <= 1) {
            Toast.makeText(this, "This stream has only one quality" + (playing > 0 ? " (" + playing + "p)" : ""),
                    Toast.LENGTH_SHORT).show();
            return;
        }
        String[] items = new String[hs.size() + 1];
        items[0] = "Auto (best your connection can take)" + (sessionMaxHeight == Integer.MAX_VALUE ? "  ✓" : "");
        for (int i = 0; i < hs.size(); i++) {
            int h = hs.get(i);
            items[i + 1] = h + "p" + (h >= 2160 ? " (4K)" : h >= 1080 ? " (Full HD)" : h >= 720 ? " (HD)" : "")
                    + (h == playing ? "  ● playing" : "");
        }
        new AlertDialog.Builder(this)
                .setTitle("Quality")
                .setItems(items, (d, which) -> {
                    int target = which == 0 ? Integer.MAX_VALUE : hs.get(which - 1);
                    sessionMaxHeight = target;
                    AppLog.i("play", "quality chosen: " + (which == 0 ? "Auto" : target + "p"));
                    if (ytVideo) {
                        // a YouTube video is one fixed stream: load it again at the new quality, same spot
                        pendingSeekMs = Math.max(0, player.getCurrentPosition());
                        playNow(index);
                    } else {
                        applyVideoQuality(target);
                    }
                    Toast.makeText(this, "Quality: " + (which == 0 ? "Auto" : target + "p"), Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Adaptive streams (HLS/DASH, YouTube live): pick that height right away, or let it adapt (Auto). */
    private void applyVideoQuality(int height) {
        androidx.media3.common.TrackSelectionParameters.Builder b = player.getTrackSelectionParameters().buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                .setMaxVideoSize(Integer.MAX_VALUE, height);
        if (height != Integer.MAX_VALUE) {
            outer:
            for (Tracks.Group g : player.getCurrentTracks().getGroups()) {
                if (g.getType() != C.TRACK_TYPE_VIDEO) continue;
                for (int i = 0; i < g.length; i++) {
                    if (g.isTrackSupported(i) && g.getTrackFormat(i).height == height) {
                        b.setOverrideForType(new TrackSelectionOverride(g.getMediaTrackGroup(), i));
                        break outer;
                    }
                }
            }
        }
        player.setTrackSelectionParameters(b.build());
    }

    /** Keeps a link that was played on its own. */
    private void saveThisLink(boolean favourite) {
        Channel c = originalOf(list.get(index));
        String name = ytTitle != null ? ytTitle : c.name;
        String where = LinkSaver.save(this, LinkSaver.linkOf(c), name, favourite);
        Toast.makeText(this, "Saved to " + where + (favourite ? " and favourites" : "")
                + ". It shows in your list when you go back.", Toast.LENGTH_LONG).show();
    }

    private static String formatBehind(long ms) {
        long s = ms / 1000;
        if (s >= 3600) return String.format(java.util.Locale.US, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60);
        return String.format(java.util.Locale.US, "%d:%02d", s / 60, s % 60);
    }

    private void cycleResize() {
        resizeIdx = (resizeIdx + 1) % RESIZE_MODES.length;
        playerView.setResizeMode(RESIZE_MODES[resizeIdx]);
        Store.rememberResize(this, keyOf(originalOf(list.get(index))), resizeIdx);
        Toast.makeText(this, RESIZE_NAMES[resizeIdx] + " (remembered for this channel)", Toast.LENGTH_SHORT).show();
    }

    /** Adds the time watched since the last tick to today's screen time. */
    private void accountScreenTime() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (player != null && player.isPlaying()) {
            ScreenTime.addUsed(this, Math.min(now - lastScreenTick, 30_000L));
        }
        lastScreenTick = now;
    }

    /** Today's screen time is used up: stop, and only a parent's PIN lets watching go on. */
    private void lockForScreenTime() {
        if (player != null) player.setPlayWhenReady(false);
        if (Build.VERSION.SDK_INT >= 24 && isInPictureInPictureMode()) {
            finish(); // a dialog can't show in the small window
            return;
        }
        if (screenLockDialog != null && screenLockDialog.isShowing()) return;
        AppLog.i("screentime", "limit reached (" + ScreenTime.label(ScreenTime.limitMinutes(this)) + ")");
        screenLockDialog = new AlertDialog.Builder(this)
                .setTitle("Screen time is up")
                .setMessage("Today's watching time (" + ScreenTime.label(ScreenTime.limitMinutes(this))
                        + ") is used up. It starts again tomorrow.\n\nA parent can enter the PIN to allow more time.")
                .setCancelable(false)
                .setPositiveButton("Parent: enter PIN", (d, w) -> {
                    screenLockDialog = null;
                    askParentPin();
                })
                .setNegativeButton("Close", (d, w) -> {
                    screenLockDialog = null;
                    finish();
                })
                .show();
    }

    private void askParentPin() {
        if (Store.pinHash(this) == null) { // no PIN was ever set: nothing to check
            offerMoreTime();
            return;
        }
        final android.widget.EditText e = new android.widget.EditText(this);
        e.setInputType(android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        e.setHint("PIN");
        e.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(8)});
        screenLockDialog = new AlertDialog.Builder(this)
                .setTitle("Parent PIN")
                .setView(e)
                .setCancelable(false)
                .setPositiveButton("OK", (d, w) -> {
                    screenLockDialog = null;
                    if (Store.checkPin(this, e.getText().toString())) {
                        offerMoreTime();
                    } else {
                        Toast.makeText(this, "Wrong PIN", Toast.LENGTH_SHORT).show();
                        lockForScreenTime();
                    }
                })
                .setNeutralButton("Forgot PIN?", (d, w) -> {
                    screenLockDialog = null;
                    askRecoveryCode();
                })
                .setNegativeButton("Back", (d, w) -> {
                    screenLockDialog = null;
                    lockForScreenTime();
                })
                .show();
        e.requestFocus();
    }

    /** Forgotten PIN at the lock: the recovery code also lets a parent allow more time. */
    private void askRecoveryCode() {
        if (Store.recoveryHash(this) == null) {
            screenLockDialog = new AlertDialog.Builder(this)
                    .setTitle("Forgot PIN")
                    .setMessage("This PIN has no recovery code. The only way to remove it is Android Settings → "
                            + "Apps → abah2jer → Storage → Clear data, which also deletes your playlists and settings.")
                    .setCancelable(false)
                    .setPositiveButton("Back", (d, w) -> {
                        screenLockDialog = null;
                        lockForScreenTime();
                    })
                    .show();
            return;
        }
        final android.widget.EditText code = new android.widget.EditText(this);
        code.setSingleLine(true);
        code.setHint("e.g. K7M2-Q9XP");
        code.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        screenLockDialog = new AlertDialog.Builder(this)
                .setTitle("Enter your recovery code")
                .setView(code)
                .setCancelable(false)
                .setPositiveButton("OK", (d, w) -> {
                    screenLockDialog = null;
                    if (Store.checkRecovery(this, code.getText().toString())) {
                        Toast.makeText(this, "To choose a new PIN: Settings → PIN lock → Change PIN → Forgot PIN?",
                                Toast.LENGTH_LONG).show();
                        offerMoreTime();
                    } else {
                        Toast.makeText(this, "That recovery code isn't right", Toast.LENGTH_SHORT).show();
                        lockForScreenTime();
                    }
                })
                .setNegativeButton("Back", (d, w) -> {
                    screenLockDialog = null;
                    lockForScreenTime();
                })
                .show();
        code.requestFocus();
    }

    private void offerMoreTime() {
        final long[] add = {15 * 60_000L, 30 * 60_000L, 60 * 60_000L, -1};
        String[] items = {"+15 minutes", "+30 minutes", "+1 hour", "No limit for the rest of today"};
        screenLockDialog = new AlertDialog.Builder(this)
                .setTitle("Allow more time")
                .setCancelable(false)
                .setItems(items, (d, which) -> {
                    screenLockDialog = null;
                    if (add[which] < 0) ScreenTime.freeForToday(this);
                    else ScreenTime.addExtra(this, add[which]);
                    AppLog.i("screentime", "parent allowed: " + items[which]);
                    Toast.makeText(this, items[which], Toast.LENGTH_SHORT).show();
                    if (player != null) {
                        player.setPlayWhenReady(true);
                        if (player.getPlaybackState() == Player.STATE_IDLE) player.prepare();
                    }
                    lastScreenTick = android.os.SystemClock.elapsedRealtime();
                })
                .setNegativeButton("Back", (d, w) -> {
                    screenLockDialog = null;
                    lockForScreenTime();
                })
                .show();
    }

    // ---------- YouTube ----------

    private void startYouTube(final Channel c) {
        final int token = ytToken;
        final int forIndex = index;
        player.stop();
        showError("Loading from YouTube…");
        final int maxHeight = effectiveMaxHeight();
        final String categories = Store.sponsorCategories(this);
        final boolean votesOn = Store.ytVotes(this), deArrowOn = Store.ytDeArrow(this);
        netExec.execute(() -> {
            YouTube.Resolved got = null;
            Exception failure = null;
            try {
                got = YouTube.resolveAny(getApplicationContext(), c.url, maxHeight);
            } catch (Exception e) {
                failure = e;
            }
            List<YtExtras.Segment> segs = new ArrayList<>();
            long[] votes = null;
            String better = null;
            if (got != null) {
                if (!got.live) segs = YtExtras.segments(got.videoId, categories);
                if (votesOn) votes = YtExtras.votes(got.videoId);
                if (deArrowOn) better = YtExtras.betterTitle(got.videoId);
            }
            final YouTube.Resolved r = got;
            final Exception err = failure;
            final List<YtExtras.Segment> fSegs = segs;
            final long[] fVotes = votes;
            final String fBetter = better;
            handler.post(() -> {
                if (player == null || token != ytToken || forIndex != index) return; // moved on
                if (r == null) {
                    AppLog.e("youtube", c.name + ": " + (err == null ? "no result" : err.getClass().getSimpleName()
                            + " · " + err.getMessage()));
                    boolean widespread = noteYouTubeFailure(c.url, err);
                    showError(widespread ? YOUTUBE_BROKEN_TEXT : youTubeErrorText(err));
                    offerOtherApp(c.url, widespread);
                    return;
                }
                ytFailures.clear(); // a video played: YouTube works
                ytNow = r;
                ytSegments = fSegs;
                ytTitle = fBetter != null ? fBetter : (r.title != null && !r.title.isEmpty() ? r.title : null);
                StringBuilder line = new StringBuilder("▶ YouTube");
                if (r.uploader != null && !r.uploader.isEmpty()) line.append(" · ").append(r.uploader);
                line.append(" · ").append(r.quality);
                if (fVotes != null) {
                    line.append("\n👍 ").append(YtExtras.shortCount(fVotes[0]))
                            .append("   👎 ").append(YtExtras.shortCount(fVotes[1]));
                }
                if (fBetter != null) line.append("\nTitle from DeArrow");
                if (!fSegs.isEmpty()) line.append("\nSponsorBlock: ").append(fSegs.size())
                        .append(fSegs.size() == 1 ? " part" : " parts").append(" will be skipped");
                ytLine = line.toString();
                AppLog.i("youtube", "resolved " + (r.live ? "live" : r.quality)
                        + (fSegs.isEmpty() ? "" : " · " + fSegs.size() + " SponsorBlock segments"));
                try {
                    OkHttpDataSource.Factory http = new OkHttpDataSource.Factory(httpClient())
                            .setUserAgent(r.engine != null ? YtEngine.MEDIA_USER_AGENT : YtDownloader.USER_AGENT)
                            .setTransferListener(meter);
                    MediaSource media = YouTube.mediaSource(this, r, new DefaultDataSource.Factory(this, http), meter,
                            BufferMode.liveOffsetMs(bufferMode));
                    player.setMediaSource(media);
                    if (pendingSeekMs > 0 && !r.live) player.seekTo(pendingSeekMs); // same spot, new quality
                    pendingSeekMs = 0;
                    player.prepare();
                    player.setPlayWhenReady(true);
                    firstFrameSeen = false;
                    scheduleNoVideoWatchdog();
                    if (controls.getVisibility() == View.VISIBLE) updateControls();
                    if (info.getVisibility() == View.VISIBLE) updateInfoText();
                } catch (Exception e) {
                    AppLog.e("youtube", "couldn't build the player source: " + e.getMessage());
                    showError(youTubeErrorText(e));
                }
            });
        });
    }

    /** Different YouTube videos that failed lately (url -> time): several at once means YouTube changed something. */
    private static final Map<String, Long> ytFailures = new java.util.HashMap<>();

    private static final String YOUTUBE_BROKEN_TEXT = "▶ YouTube isn't playing any videos here right now\n\n"
            + "Several different videos failed in a row. That usually means YouTube changed something, and "
            + "the app needs an update of its YouTube part (it's already the newest available).\n\n"
            + "Meanwhile, open videos in another app (NewPipe, SmartTube, YouTube).";

    /** Remembers a failed video; true when 3+ different videos failed as "not available" within 15 minutes. */
    private static synchronized boolean noteYouTubeFailure(String url, Exception e) {
        long now = System.currentTimeMillis();
        String what = e == null ? "" : e.getClass().getSimpleName();
        if (!what.contains("ContentNotAvailable") && !what.contains("Extraction") && !what.contains("Parsing")) {
            return false; // private, age-restricted, region… are about that one video
        }
        java.util.Iterator<Map.Entry<String, Long>> it = ytFailures.entrySet().iterator();
        while (it.hasNext()) if (now - it.next().getValue() > 15 * 60_000L) it.remove();
        ytFailures.put(url, now);
        boolean widespread = ytFailures.size() >= 3;
        if (widespread) AppLog.w("youtube", ytFailures.size() + " different videos failed in 15 minutes: YouTube likely changed something");
        return widespread;
    }

    /** A button to hand the video to another app, instead of only telling you how. */
    private void offerOtherApp(final String url, boolean widespread) {
        if (isFinishing()) return;
        new AlertDialog.Builder(this)
                .setTitle(widespread ? "YouTube isn't working here right now" : "Couldn't play this YouTube video")
                .setMessage("Open it in another app, such as NewPipe, SmartTube or YouTube?")
                .setPositiveButton("Open in another app", (d, w) -> openInOtherApp(url))
                .setNegativeButton("Not now", null)
                .show();
    }

    private static String youTubeErrorText(Exception e) {
        String what = e == null ? "" : e.getClass().getSimpleName();
        String msg = e == null || e.getMessage() == null ? "" : e.getMessage();
        String why;
        if (what.contains("NotBot")) why = "YouTube wants to check this connection isn't a bot. Try again later.";
        else if (what.contains("AgeRestricted")) why = "This video is age-restricted and needs a YouTube sign-in.";
        else if (what.contains("Private")) why = "This video is private.";
        else if (what.contains("Geographic")) why = "This video isn't available in your country.";
        else if (what.contains("Paid") || what.contains("YoutubeMusicPremium")) why = "This video needs a paid YouTube subscription.";
        else if (msg.contains("isn't live")) why = "This channel isn't live right now.";
        else if (msg.equals(YouTube.JUST_ENDED)) {
            return "▶ This live stream has just ended\n\nYouTube is preparing the replay; try again later."
                    + "\n\nPress ▲/▼ or swipe to change channel";
        }
        else if (what.contains("ContentNotAvailable")) why = "This video isn't available.";
        else why = "YouTube may have changed something; if every video fails, the app needs an update.\n(" + what + ")";
        return "▶ Couldn't play this YouTube video\n\n" + why
                + "\n\nHold the screen (or MENU) → Open in another YouTube app, e.g. NewPipe or SmartTube"
                + "\nPress ▲/▼ or swipe to change channel";
    }

    /** Hands a YouTube link to another app (NewPipe, SmartTube, YouTube…) — e.g. while YouTube is broken here. */
    private void openInOtherApp(String url) {
        Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        try {
            Intent chooser = Intent.createChooser(view, "Open with");
            if (Build.VERSION.SDK_INT >= 24) {
                chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS,
                        new android.content.ComponentName[]{new android.content.ComponentName(this, PlayerActivity.class)});
            }
            startActivity(chooser);
        } catch (Exception e) {
            Toast.makeText(this, "No other app can open YouTube links. Install NewPipe or SmartTube.",
                    Toast.LENGTH_LONG).show();
        }
    }

    /** SponsorBlock: jump over each chosen segment once (seeking back into it later plays it). */
    private void updateSponsorSkip() {
        if (player == null || ytSegments.isEmpty() || !player.isPlaying()) return;
        long pos = player.getCurrentPosition();
        for (int i = 0; i < ytSegments.size(); i++) {
            YtExtras.Segment s = ytSegments.get(i);
            if (pos >= s.startMs && pos < s.endMs - 500 && !ytSkipped.contains(i)) {
                ytSkipped.add(i);
                player.seekTo(s.endMs);
                AppLog.i("youtube", "skipped " + s.category + " (" + ((s.endMs - s.startMs) / 1000) + "s)");
                Toast.makeText(this, "Skipped: " + YtExtras.categoryName(s.category)
                        + " (" + ((s.endMs - s.startMs) / 1000) + "s)", Toast.LENGTH_SHORT).show();
                return;
            }
        }
    }

    // ---------- ad breaks ----------

    /** Re-reads the break markers from the latest live playlist. */
    private void refreshAdBreaks() {
        List<long[]> found = new ArrayList<>();
        Object m = player != null ? player.getCurrentManifest() : null;
        if (m instanceof androidx.media3.exoplayer.hls.HlsManifest) {
            androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist p =
                    ((androidx.media3.exoplayer.hls.HlsManifest) m).mediaPlaylist;
            if (p != null && !p.hasEndTag) { // live only
                long[] starts = new long[p.segments.size()];
                for (int i = 0; i < starts.length; i++) starts[i] = p.segments.get(i).relativeStartTimeUs;
                found = AdBreaks.find(p.tags, starts, p.durationUs, p.hasProgramDateTime ? p.startTimeUs : -1);
            }
        }
        adBreaks = found;
    }

    private void updateAdBreak() {
        if (player == null) return;
        int mode = Store.adBreakMode(this);
        long[] b = null;
        if (mode != 0 && !adBreaks.isEmpty() && player.isCurrentMediaItemLive()
                && System.currentTimeMillis() >= unmutedUntilMs) {
            b = AdBreaks.at(adBreaks, player.getCurrentPosition() * 1000L);
        }
        if (b == null) {
            if (inAdBreak) endAdBreak();
            return;
        }
        if (!inAdBreak) {
            inAdBreak = true;
            AppLog.i("play", "ad break marked by the channel: " + (mode == 2 ? "muted and dimmed" : "muted"));
        }
        player.setVolume(0f);
        adDim.setVisibility(mode == 2 ? View.VISIBLE : View.GONE);
        long left = (b[1] / 1000 - player.getCurrentPosition()) / 1000;
        adBadge.setText("🔇 Ad break" + (left > 0 && left < 600 ? " · " + left + "s" : ""));
        adBadge.setVisibility(View.VISIBLE);
    }

    private void endAdBreak() {
        if (inAdBreak) AppLog.i("play", "ad break over: sound back on");
        inAdBreak = false;
        if (player != null) player.setVolume(1f);
        adDim.setVisibility(View.GONE);
        adBadge.setVisibility(View.GONE);
    }

    private void unmuteThisBreak() {
        if (player == null) return;
        long[] b = AdBreaks.at(adBreaks, player.getCurrentPosition() * 1000L);
        long left = b != null ? Math.max(0, b[1] / 1000 - player.getCurrentPosition()) : 60_000;
        unmutedUntilMs = System.currentTimeMillis() + left + 2_000;
        endAdBreak();
    }

    // ---------- skip intro / credits ----------

    private void resetBreaksAndSkip(Channel c) {
        adBreaks = new ArrayList<>();
        unmutedUntilMs = 0;
        endAdBreak();
        showKey = IntroSkip.showKey(c.name);
        marks = Store.introMarks(this, showKey);
        introAutoSkipped = false;
        hideSkip();
    }

    private void updateSkip() {
        if (player == null || showKey == null || player.isCurrentMediaItemLive()) {
            hideSkip();
            return;
        }
        long dur = player.getDuration();
        if (dur == C.TIME_UNSET) {
            hideSkip();
            return;
        }
        int o = IntroSkip.offer(marks, player.getCurrentPosition(), dur);
        if (o == IntroSkip.SKIP_INTRO && !introAutoSkipped && Store.autoSkipIntro(this)) {
            introAutoSkipped = true;
            player.seekTo(marks.introEndMs);
            Toast.makeText(this, "Skipped the intro", Toast.LENGTH_SHORT).show();
            hideSkip();
            return;
        }
        if (o == skipOffer) return;
        skipOffer = o;
        if (o == IntroSkip.NONE) {
            skipButton.setVisibility(View.GONE);
            return;
        }
        skipButton.setText(o == IntroSkip.SKIP_INTRO ? "Skip intro  ⏭"
                : nextEpisodeIndex() >= 0 ? "Next episode  ⏭" : "Skip credits  ⏭");
        skipButton.setVisibility(View.VISIBLE);
        if (controls.getVisibility() != View.VISIBLE) skipButton.requestFocus();
    }

    private void hideSkip() {
        skipOffer = IntroSkip.NONE;
        if (skipButton != null) skipButton.setVisibility(View.GONE);
    }

    private void doSkip() {
        if (player == null) return;
        int o = skipOffer;
        hideSkip();
        if (o == IntroSkip.SKIP_INTRO) {
            introAutoSkipped = true;
            player.seekTo(marks.introEndMs);
        } else if (o == IntroSkip.SKIP_CREDITS) {
            int next = nextEpisodeIndex();
            if (next >= 0) playNow(next);
            else player.seekTo(Math.max(0, player.getDuration() - 500));
        }
    }

    /** The next item in the list when it's another episode of the same show, else -1. */
    private int nextEpisodeIndex() {
        int n = index + 1;
        if (showKey == null || n >= list.size()) return -1;
        return showKey.equals(IntroSkip.showKey(list.get(n).name)) ? n : -1;
    }

    /** which: 0 intro start, 1 intro end, 2 credits start, -1 clear all. */
    private void saveMark(int which, long posMs) {
        if (showKey == null || player == null) return;
        String msg;
        if (which == -1) {
            marks = new IntroSkip.Marks();
            msg = "Intro and credits marks cleared";
        } else if (which == 0) {
            marks.introStartMs = posMs;
            msg = "Intro starts at " + clock(posMs) + (marks.introEndMs > posMs ? "" : "\nNow mark where it ends");
        } else if (which == 1) {
            if (marks.introStartMs >= posMs) marks.introStartMs = -1; // start after end: forget it
            marks.introEndMs = posMs;
            msg = "Intro ends at " + clock(posMs);
        } else {
            long dur = player.getDuration();
            if (dur == C.TIME_UNSET || posMs >= dur) return;
            marks.creditsFromEndMs = dur - posMs;
            msg = "Credits start " + clock(dur - posMs) + " before the end";
        }
        Store.setIntroMarks(this, showKey, marks);
        skipOffer = -1; // redraw the button with the new marks
        updateSkip();
        Toast.makeText(this, msg + "\nUsed for every episode of this show", Toast.LENGTH_LONG).show();
    }

    private static String clock(long ms) {
        long t = Math.max(0, ms / 1000);
        return t >= 3600 ? String.format(Locale.US, "%d:%02d:%02d", t / 3600, (t / 60) % 60, t % 60)
                : String.format(Locale.US, "%d:%02d", t / 60, t % 60);
    }

    private void showPlayerMenu() {
        if (player == null) return;
        final List<String> labels = new ArrayList<>();
        final List<Runnable> actions = new ArrayList<>();
        if (CastController.isCasting()) {
            TvTarget tv = CastController.current();
            labels.add(CastController.isPaused() ? "▶ Play on " + tv.name() : "⏸ Pause on " + tv.name());
            actions.add(() -> CastController.setPaused(!CastController.isPaused(), err -> {
                if (err != null) Toast.makeText(this, err, Toast.LENGTH_LONG).show();
                else showCasting();
            }));
            labels.add("⏩ Seek on " + tv.name() + "…");
            actions.add(this::showTvSeek);
            labels.add("⏪ Back 30s on " + tv.name());
            actions.add(() -> tvSeekBy(-30_000));
            labels.add("⏩ Forward 30s on " + tv.name());
            actions.add(() -> tvSeekBy(30_000));
            labels.add("⏹ Stop casting (watch here)");
            actions.add(this::stopCasting);
            labels.add("📺 Cast to another TV…");
            actions.add(this::showCastPicker);
        } else {
            labels.add("📺 Cast to TV…");
            actions.add(this::showCastPicker);
        }
        labels.add(player.getPlayWhenReady() ? "⏸ Pause" : "▶ Resume");
        actions.add(this::togglePause);
        if (canSeek()) {
            labels.add("⏪ Rewind 30s");
            actions.add(() -> seekBy(-30_000));
            labels.add("🔴 Go to live");
            actions.add(this::goLive);
        }
        if (YouTube.isPlayable(list.get(index).url)) {
            labels.add("▶ Open in another YouTube app…");
            actions.add(() -> openInOtherApp(list.get(index).url));
        }
        if (inAdBreak) {
            labels.add("🔊 Unmute this ad break");
            actions.add(this::unmuteThisBreak);
        }
        if (showKey != null && canSeek() && !player.isCurrentMediaItemLive()) {
            final long pos = player.getCurrentPosition();
            labels.add("⏮ Intro starts here (" + clock(pos) + ")");
            actions.add(() -> saveMark(0, pos));
            labels.add("⏭ Intro ends here (" + clock(pos) + ")");
            actions.add(() -> saveMark(1, pos));
            labels.add("🎬 Credits start here (" + clock(pos) + ")");
            actions.add(() -> saveMark(2, pos));
            if (!marks.isEmpty()) {
                labels.add("🗑 Clear intro & credits marks for this show");
                actions.add(() -> saveMark(-1, 0));
            }
        }
        labels.add("💬 Captions…");
        actions.add(this::showCaptionMenu);
        labels.add("🔊 Audio & volume…");
        actions.add(this::showAudioMenu);
        labels.add("🔁 Other versions of this channel…");
        actions.add(() -> offerBackup("", true));
        final Channel cur = list.get(index);
        final List<Channel> copies = Dedupe.copiesOf(cur, PlaybackQueue.copiesIndex, PlaybackQueue.allChannels);
        if (!copies.isEmpty()) {
            labels.add("🔗 Links for this channel (" + (copies.size() + 1) + ")");
            actions.add(this::showLinks);
            labels.add("✂ Show these as separate rows");
            actions.add(() -> {
                Store.addNeverMerge(this, Dedupe.nameKey(cur));
                triedLinks.clear();
                Toast.makeText(this, "\"" + cur.name + "\" won't be merged or swapped any more",
                        Toast.LENGTH_LONG).show();
            });
        }
        labels.add("🎞 Quality: " + qualityLabel() + " (tap to change)");
        actions.add(this::showQualityMenu);
        if (PlaybackQueue.sourceFor(list.get(index)) == null) {
            // a link played on its own (pasted into search): offer to keep it
            labels.add("＋ Save this link to a playlist");
            actions.add(() -> saveThisLink(false));
            labels.add("★ Save this link and add to favourites");
            actions.add(() -> saveThisLink(true));
        }
        labels.add("📺 Picture: " + RESIZE_NAMES[resizeIdx] + " (tap to change)");
        actions.add(this::cycleResize);
        labels.add("ℹ Stream details");
        actions.add(this::showDetails);
        new AlertDialog.Builder(this)
                .setTitle(list.get(index).name)
                .setItems(labels.toArray(new String[0]), (d, which) -> actions.get(which).run())
                .setNegativeButton("Close", null)
                .show();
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
