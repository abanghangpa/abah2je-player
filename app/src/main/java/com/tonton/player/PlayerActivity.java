package com.tonton.player;

import android.app.Activity;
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
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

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
        player = new ExoPlayer.Builder(this).build();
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
        if (player != null) {
            player.release();
            player = null;
        }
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
        MediaSource media = new DefaultMediaSourceFactory(dataSource).createMediaSource(item.build());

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
        String key = currentKey();
        if (key != null) Store.markOffline(this, key);
        showError("Can't play this channel (moved to Offline)\n" + e.getErrorCodeName()
                + "\n\nPress ▲/▼ or swipe to change channel");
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
        info.setText(text);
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
