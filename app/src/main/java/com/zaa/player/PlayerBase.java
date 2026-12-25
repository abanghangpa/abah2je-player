package com.zaa.player;

import android.app.Activity;
import android.app.AlertDialog;
import android.media.audiofx.DynamicsProcessing;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.TextView;

import androidx.media3.common.Format;
import androidx.media3.datasource.DataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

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
 * Player screen: shared state (fields, constants, player listeners) and small helpers.
 * Part of {@link PlayerActivity}, split into layers to keep each file small: PlayerBase -> PlayerDataMeter -> PlayerTheatre -> PlayerRecovery -> PlayerTracks -> PlayerScreenTime -> PlayerYouTube -> PlayerControls -> PlayerEngine -> PlayerActivity.
 */
abstract class PlayerBase extends Activity {
    static final int[] RESIZE_MODES = {
            AspectRatioFrameLayout.RESIZE_MODE_FIT,
            AspectRatioFrameLayout.RESIZE_MODE_FILL,
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM};
    static final String[] RESIZE_NAMES = {"Fit", "Stretch", "Zoom"};

    /** One shared connection pool for all channels: reused connections = faster starts and switches. */
    static okhttp3.OkHttpClient httpClient;

    static synchronized okhttp3.OkHttpClient httpClient() {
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

    final Handler handler = new Handler(Looper.getMainLooper());

    // ---------- screen-time limit ----------
    long lastScreenTick;
    AlertDialog screenLockDialog;
    PlayerView playerView;
    TextView info, error;
    View controls;

    // ---------- ad breaks (SCTE-35 cues) and skip intro / credits ----------
    View adDim;
    TextView adBadge, skipButton;
    boolean inAdBreak;
    /** Show this episode belongs to (for intro/credits marks), or null when it isn't an episode. */
    String showKey;
    IntroSkip.Marks marks = new IntroSkip.Marks();
    // ---------- YouTube ----------
    int ytToken;
    YouTube.Resolved ytNow;
    /** Where to continue after reloading a YouTube video at another quality. */
    long pendingSeekMs;
    String ytTitle;   // title to show (DeArrow's when it has one), null when not YouTube
    String ytLine = "";
    List<YtExtras.Segment> ytSegments = new ArrayList<>();
    final java.util.Set<Integer> ytSkipped = new java.util.HashSet<>();

    ExoPlayer player;
    /**
     * The remote is moving around the on-screen buttons (opened with OK). Otherwise the controls only
     * show as a banner, e.g. after changing channel, and up/down keep changing channel.
     */
    boolean remoteNav;
    final Runnable hideInfo = () -> {
        // a menu opened from the controls is on top: keep the controls for when it closes
        if (remoteNav && !hasWindowFocus()) {
            handler.postDelayed(this.hideInfo, 2000);
            return;
        }
        if (info != null && (player == null || player.getPlayWhenReady())) {
            info.setVisibility(View.GONE);
            if (controls != null) controls.setVisibility(View.GONE);
            remoteNav = false;
        }
    };
    List<Channel> list;
    int index;
    int retries;
    boolean triedHls;
    /** Tried once as a plain stream after its "playlist" turned out not to be one. */
    boolean triedPlain;
    boolean asPlain;
    boolean usingHls;
    /** MIME type forced after the server's bytes showed a DASH / Smooth Streaming manifest (link had no .mpd/.ism). */
    String forcedMime;
    boolean triedSniffedType;
    /** What the first response of the current attempt turned out to be ({@link StreamSniff} kind) and its Content-Type. */
    volatile int firstSniff = StreamSniff.NOT_SEEN;
    volatile String firstSniffType;
    volatile String firstSniffBytes;
    /** User-Agent tried instead of the default after the server refused it (see StreamHeaders.FALLBACK_UAS). */
    String uaOverride;
    int uaTry;
    int resizeIdx;
    int bufferMode;
    int qualityCap;
    boolean captionsOn;

    // picture
    boolean softwareDecoders;
    float measuredFps;
    final List<Long> dropEvents = new ArrayList<>();
    boolean dropWarned;

    // sound
    DynamicsProcessing leveller;
    final List<Long> rebufferTimes = new ArrayList<>();
    boolean backupOffered;
    /** Links already tried for the current channel (other copies of the same channel). */
    final java.util.Set<String> triedLinks = new java.util.HashSet<>();
    boolean keepTried;
    /** The viewer chose this link: never swap it for another. */
    volatile boolean pickedByHand;
    /** Torrents given up on for the current film; after two the next one is kept. */
    volatile int torrentSwitches;
    boolean firstFrameSeen;
    Runnable noVideoWatchdog;
    /** When a channel was swapped for another copy: copy -> the channel you originally picked. */
    final Map<Channel, Channel> originals = new java.util.IdentityHashMap<>(); // warn above ~1.5 GB/hour on mobile data
    final java.util.concurrent.atomic.AtomicLong bytesTotal = new java.util.concurrent.atomic.AtomicLong();
    final androidx.media3.datasource.TransferListener meter = new androidx.media3.datasource.TransferListener() {
        @Override public void onTransferInitializing(DataSource source, androidx.media3.datasource.DataSpec spec, boolean isNetwork) {}
        @Override public void onTransferStart(DataSource source, androidx.media3.datasource.DataSpec spec, boolean isNetwork) {}
        @Override public void onTransferEnd(DataSource source, androidx.media3.datasource.DataSpec spec, boolean isNetwork) {}

        @Override
        public void onBytesTransferred(DataSource source, androidx.media3.datasource.DataSpec spec, boolean isNetwork, int bytes) {
            if (isNetwork) bytesTotal.addAndGet(bytes);
        }
    };

    // device connection
    final ExecutorService netExec = Executors.newSingleThreadExecutor();
    boolean waitingForNetwork;
    int netCheckToken;
    final Runnable networkPoll = new Runnable() {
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

    // =====================================================================================
    // Log helpers: what the player is actually doing, in one line each
    // =====================================================================================

    /** "1280x720 h264 [avc1...]" or "none" — what the decoder got, for the log. */
    static String formatBrief(Format f) {
        if (f == null) return "none";
        StringBuilder b = new StringBuilder();
        if (f.width > 0) b.append(f.width).append('x').append(f.height).append(' ');
        String mime = f.sampleMimeType;
        b.append(mime != null ? mime.replace("video/", "").replace("audio/", "") : "?");
        if (f.codecs != null) b.append(" [").append(f.codecs).append(']');
        return b.toString();
    }

    static String formatBytes(long b) {
        if (b >= 1_000_000_000L) return String.format(Locale.US, "%.1f GB", b / 1e9);
        if (b >= 1_000_000L) return String.format(Locale.US, "%.0f MB", b / 1e6);
        return String.format(Locale.US, "%.0f KB", b / 1e3);
    }

    static String keyOf(Channel c) {
        if (c.key != null) return c.key;
        Source s = PlaybackQueue.sourceFor(c);
        return s == null ? null : Store.channelKey(s.id, c);
    }

    static String sourceUa(Channel c) {
        Source s = PlaybackQueue.sourceFor(c);
        return s != null ? s.userAgent : null;
    }

    /** The HTTP status the stream's server answered with, or 0. */
    /** Times the YouTube engine was asked for another client after a 403, for this video. */
    int engineRecoveries;

    /** Different YouTube videos that failed lately (url -> time): several at once means YouTube changed something. */
    static final Map<String, Long> ytFailures = new java.util.HashMap<>();

    static final String YOUTUBE_BROKEN_TEXT = "▶ YouTube isn't playing any videos here right now\n\n"
            + "Several different videos failed in a row. That usually means YouTube changed something, and "
            + "the app needs an update of its YouTube part (it's already the newest available).\n\n"
            + "Meanwhile, open videos in another app (NewPipe, SmartTube, YouTube).";

    /** Remembers a failed video; true when 3+ different videos failed as "not available" within 15 minutes. */
    static synchronized boolean noteYouTubeFailure(String url, Exception e) {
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

    static String clock(long ms) {
        long t = Math.max(0, ms / 1000);
        return t >= 3600 ? String.format(Locale.US, "%d:%02d:%02d", t / 3600, (t / 60) % 60, t % 60)
                : String.format(Locale.US, "%d:%02d", t / 60, t % 60);
    }

    // Defined in the layers above; declared here so every layer can call them.
    abstract Channel originalOf(Channel c);
    abstract boolean isTv();
    abstract void createPlayer();
    abstract void releasePlayer();
    abstract void startChannel(boolean asHls);
    abstract void showError(String msg);
    abstract void playNow(int newIndex);
    abstract void resumeAfterNetwork();
    abstract void updateInfoText();
    abstract void showInfo();

    /** How to open the full player menu, in the words of this device: remote on a TV, touch on a phone. */
    String menuHint() {
        return isTv() ? "Hold OK (or ⋯ in the controls)" : "Hold the screen (or MENU)";
    }
    abstract void updateControls();
    abstract int nextEpisodeIndex();
}
