package com.tonton.player;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Build;
import android.provider.Settings;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.GestureDetector;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;
import android.widget.Toast;

import androidx.media3.common.Format;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;
import androidx.media3.ui.SubtitleView;

import java.util.ArrayList;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Full-screen live player. Up/Down (or swipe) changes channel. */
public class PlayerActivity extends Activity {

    private static final int MAX_RETRIES = 3;
    private static final int[] RESIZE_MODES = {
            AspectRatioFrameLayout.RESIZE_MODE_FIT,
            AspectRatioFrameLayout.RESIZE_MODE_FILL,
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM};
    private static final String[] RESIZE_NAMES = {"Fit", "Stretch", "Zoom"};

    private final Handler handler = new Handler(Looper.getMainLooper());
    private PlayerView playerView;
    private TextView info, error;

    private final Runnable hideInfo = () -> {
        if (info != null) info.setVisibility(View.GONE);
    };
    private ExoPlayer player;
    private List<Channel> list;
    private int index;
    private int retries;
    private boolean triedHls;
    private boolean usingHls;
    private int resizeIdx;
    private int bufferMode;
    private int qualityCap;
    private boolean captionsOn;
    private boolean manualCaption;

    // ----- device connection handling -----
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
        list = PlaybackQueue.list;
        if (list == null || list.isEmpty()) {
            finish();
            return;
        }
        index = Math.max(0, Math.min(PlaybackQueue.index, list.size() - 1));
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_player);
        playerView = findViewById(R.id.player);
        info = findViewById(R.id.info);
        error = findViewById(R.id.error);

        final GestureDetector gestures = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                showInfo();
                return true;
            }

            @Override
            public void onLongPress(MotionEvent e) {
                showCaptionMenu();
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                cycleResize();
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

    @Override
    protected void onStart() {
        super.onStart();
        if (list == null) return;
        bufferMode = Store.bufferMode(this);
        DefaultLoadControl loadControl = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(BufferMode.minBufferMs(bufferMode), BufferMode.maxBufferMs(bufferMode),
                        BufferMode.playbackMs(bufferMode), BufferMode.rebufferMs(bufferMode))
                .setPrioritizeTimeOverSizeThresholds(true)
                .build();
        // Quality switching: how cautiously to step up/down with the connection
        qualityCap = Store.qualityCap(this);
        AdaptiveTrackSelection.Factory adaptive = new AdaptiveTrackSelection.Factory(
                BufferMode.minBeforeUpgradeMs(bufferMode),
                AdaptiveTrackSelection.DEFAULT_MAX_DURATION_FOR_QUALITY_DECREASE_MS,
                AdaptiveTrackSelection.DEFAULT_MIN_DURATION_TO_RETAIN_AFTER_DISCARD_MS,
                BufferMode.bandwidthFraction(bufferMode));
        DefaultTrackSelector selector = new DefaultTrackSelector(this, adaptive);
        DefaultBandwidthMeter meter = new DefaultBandwidthMeter.Builder(this)
                .setInitialBitrateEstimate(BufferMode.initialBitrate(bufferMode))
                .build();
        player = new ExoPlayer.Builder(this)
                .setLoadControl(loadControl)
                .setTrackSelector(selector)
                .setBandwidthMeter(meter)
                .build();
        // Quality cap; if a stream only has higher qualities it still plays (lowest available)
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                .setMaxVideoSize(Integer.MAX_VALUE, QualityCap.maxHeight(qualityCap))
                .build());
        // Captions: follow the phone's caption style (Settings > Accessibility > Caption preferences)
        captionsOn = Store.captionsOn(this);
        applyCaptionPreference();
        SubtitleView subs = playerView.getSubtitleView();
        if (subs != null) {
            subs.setUserDefaultStyle();
            subs.setUserDefaultTextSize();
        }
        registerNetworkCallback();
        playerView.setPlayer(player);
        player.addListener(new Player.Listener() {
            @Override
            public void onPlaybackStateChanged(int state) {
                if (state == Player.STATE_READY) {
                    retries = 0;
                    error.setVisibility(View.GONE);
                    String key = currentKey();
                    if (key != null) Store.markOnline(PlayerActivity.this, key);
                }
            }

            @Override
            public void onPlayerError(PlaybackException e) {
                handleError(e);
            }

            @Override
            public void onTracksChanged(Tracks tracks) {
                if (info.getVisibility() == View.VISIBLE) updateInfoText();
            }

            @Override
            public void onVideoSizeChanged(VideoSize size) {
                if (size.height <= 0) return;
                if (PlaybackQueue.sourceId != null) {
                    Store.saveMeasuredHeight(PlayerActivity.this,
                            Store.channelKey(PlaybackQueue.sourceId, list.get(index)), size.height);
                }
                if (info.getVisibility() == View.VISIBLE) updateInfoText();
            }
        });
        startChannel(false);
        showInfo();
    }

    @Override
    protected void onStop() {
        super.onStop();
        handler.removeCallbacksAndMessages(null);
        unregisterNetworkCallback();
        waitingForNetwork = false;
        netCheckToken++;
        if (player != null) {
            player.release();
            player = null;
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        netExec.shutdownNow();
    }

    // ---------- device connection ----------

    private void registerNetworkCallback() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            netCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    // give the connection a moment to settle before reconnecting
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

    /** The device lost its internet: don't blame the channel, wait and resume by itself. */
    private void waitForNetwork() {
        waitingForNetwork = true;
        netCheckToken++;
        retries = 0;
        showError("No internet connection on this device\n\n"
                + "The channel isn't the problem. Playback resumes automatically when you're back online.");
        handler.removeCallbacks(networkPoll);
        handler.postDelayed(networkPoll, 3000);
    }

    private void resumeAfterNetwork() {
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

    // ---------- playback ----------

    private void startChannel(boolean asHls) {
        if (player == null) return;
        Channel c = list.get(index);
        usingHls = asHls;

        // Every request (playlist, segments, keys) carries the stream's headers, like a browser would
        Map<String, String> headers = new HashMap<>(
                StreamHeaders.forChannel(c, PlaybackQueue.sourceUserAgent));
        String ua = headers.remove(Channel.UA);
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setUserAgent(ua)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15000)
                .setReadTimeoutMs(20000);
        if (!headers.isEmpty()) http.setDefaultRequestProperties(headers);
        DataSource.Factory dataSource = new DefaultDataSource.Factory(this, http);

        MediaItem.Builder item = new MediaItem.Builder().setUri(c.url);
        if (asHls) item.setMimeType(MimeTypes.APPLICATION_M3U8);
        int liveOffset = BufferMode.liveOffsetMs(bufferMode);
        if (liveOffset > 0) {
            // sit further behind live so there's always video in reserve
            item.setLiveConfiguration(new MediaItem.LiveConfiguration.Builder()
                    .setTargetOffsetMs(liveOffset).build());
        }
        MediaSource media = new DefaultMediaSourceFactory(dataSource)
                // quietly retry each failed piece of video several times before giving up
                .setLoadErrorHandlingPolicy(new DefaultLoadErrorHandlingPolicy(BufferMode.segmentRetries(bufferMode)))
                .createMediaSource(item.build());

        player.setMediaSource(media);
        player.prepare();
        player.setPlayWhenReady(true);
    }

    private static boolean looksHls(String url) {
        String u = url.toLowerCase(Locale.ROOT);
        return u.contains(".m3u8") || u.contains("output=hls") || u.contains("/hls/");
    }

    private void handleError(PlaybackException e) {
        if (player == null) return;
        if (e.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            player.seekToDefaultPosition();
            player.prepare();
            return;
        }
        if (waitingForNetwork) return;
        // Quick check: no network at all -> it's the device, not the channel
        if (isNetworkError(e) && !NetCheck.hasNetwork(this)) {
            waitForNetwork();
            return;
        }
        Channel c = list.get(index);
        // Many streams have no file extension; if it failed as a plain stream, try it as HLS once.
        if (!triedHls && !usingHls && !looksHls(c.url)
                && e.errorCode != PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS) {
            triedHls = true;
            startChannel(true);
            return;
        }
        if (retries < MAX_RETRIES) {
            retries++;
            showError("Reconnecting… (" + retries + "/" + MAX_RETRIES + ")");
            final boolean hls = usingHls;
            final int forIndex = index;
            handler.postDelayed(() -> {
                if (forIndex == index) startChannel(hls);
            }, 2000L * retries);
            return;
        }
        // Before blaming the channel, make sure this device can reach the internet at all
        showError("Checking your connection…");
        final int forIndex = index;
        final int token = ++netCheckToken;
        final String codeName = e.getErrorCodeName();
        netExec.execute(() -> {
            final boolean online = NetCheck.hasInternet(getApplicationContext());
            handler.post(() -> {
                if (player == null || token != netCheckToken || forIndex != index) return;
                if (!online) {
                    waitForNetwork();
                    return;
                }
                String key = currentKey();
                if (key != null) Store.markOffline(this, key);
                showError("Can't play this channel (moved to Offline)\n" + codeName
                        + "\nYour internet is working, so the problem is on the channel's side."
                        + "\n\nPress ▲/▼ or swipe to change channel");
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
        return PlaybackQueue.sourceId == null ? null
                : Store.channelKey(PlaybackQueue.sourceId, list.get(index));
    }

    private void showError(String msg) {
        error.setText(msg);
        error.setVisibility(View.VISIBLE);
    }

    private void switchChannel(int delta) {
        int size = list.size();
        index = ((index + delta) % size + size) % size;
        PlaybackQueue.index = index;
        retries = 0;
        triedHls = false;
        waitingForNetwork = false;
        netCheckToken++;
        error.setVisibility(View.GONE);
        handler.removeCallbacksAndMessages(null);
        startChannel(false);
        showInfo();
    }

    private void updateInfoText() {
        Channel c = list.get(index);
        String text = (index + 1) + "   " + c.name + "\n" + c.group;
        Format f = player != null ? player.getVideoFormat() : null;
        if (f != null) {
            String q = Quality.describe(f.width, f.height, f.frameRate, f.bitrate);
            if (!q.isEmpty()) text += "\n" + q;
        }
        if (player != null) {
            text += "\n" + qualityLine(f);
            text += "\n" + captionLine();
            text += "\nBuffer " + Math.round(player.getTotalBufferedDuration() / 1000f) + "s · "
                    + BufferMode.NAMES[bufferMode];
        }
        info.setText(text);
    }

    // ---------- captions ----------

    /** Auto mode: pick the stream's captions by itself, preferring Malay then English. */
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

    /** "CC: English" / "CC: off" / "CC: none in this stream · hold screen or ◀ for options". */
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
        return "CC: " + state + " · hold screen or ◀ for captions";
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
            TrackSelectionParameters p = player.getTrackSelectionParameters();
            player.setTrackSelectionParameters(p.buildUpon().setOverrideForType(choice).build());
        }
        Toast.makeText(this, on ? "Captions on" : "Captions off", Toast.LENGTH_SHORT).show();
    }

    private void openLiveCaptionHelp() {
        new AlertDialog.Builder(this)
                .setTitle("Phone Live Caption")
                .setMessage("Android can caption any audio on this phone, including channels with no captions.\n\n"
                        + "Quick way: press a volume button, then tap the CC icon under the volume slider.\n\n"
                        + "Or: Settings → Accessibility → Live Caption.\n\n"
                        + "Available on many Android 10+ phones (e.g. Pixel, Samsung). Mostly English; "
                        + "not available on most TV boxes.")
                .setPositiveButton("Open settings", (d, w) -> {
                    try {
                        startActivity(new Intent(Settings.ACTION_CAPTIONING_SETTINGS));
                    } catch (Exception e) {
                        try {
                            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                        } catch (Exception ignored) {
                        }
                    }
                })
                .setNegativeButton("Close", null)
                .show();
    }

    /** "Data saver (480p) · playing 480p (up to 1080p available)". */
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
        updateInfoText();
        info.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideInfo);
        handler.postDelayed(hideInfo, 4000);
    }

    private void cycleResize() {
        resizeIdx = (resizeIdx + 1) % RESIZE_MODES.length;
        playerView.setResizeMode(RESIZE_MODES[resizeIdx]);
        Toast.makeText(this, RESIZE_NAMES[resizeIdx], Toast.LENGTH_SHORT).show();
    }

    // ---------- remote / keyboard ----------

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN && list != null) {
            switch (event.getKeyCode()) {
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
                case KeyEvent.KEYCODE_INFO:
                    showInfo();
                    return true;
                case KeyEvent.KEYCODE_DPAD_LEFT:
                case KeyEvent.KEYCODE_CAPTIONS:
                    showCaptionMenu();
                    return true;
                case KeyEvent.KEYCODE_MENU:
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    cycleResize();
                    return true;
                default:
                    break;
            }
        }
        return super.dispatchKeyEvent(event);
    }
}
