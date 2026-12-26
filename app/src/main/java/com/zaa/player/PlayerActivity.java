package com.zaa.player;

import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.Bundle;
import android.view.GestureDetector;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Toast;

import androidx.media3.common.VideoSize;
import androidx.media3.ui.SubtitleView;

import java.util.ArrayList;

/**
 * Full-screen live player.
 * Phone: swipe up/down = channel, left/right = stream link, tap = info, double-tap left/right = -10s/+10s, double-tap middle = aspect,
 *        hold = player menu.
 * Remote: ▲/▼ = channel above/below in the list (CH+/CH− = next/previous), OK = info (OK again = pause),
 *         ◀/▶ = the channel's other links (in a movie or catch-up: -10s/+10s), ⏪/⏩ = rewind/forward,
 *         hold OK or MENU = player menu, CC = captions.
 */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class) // uses Media3 APIs marked unstable on purpose
public class PlayerActivity extends PlayerEngine {      // wait for rapid ▲▲▲ presses to settle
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
                    hideControls();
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
                float dx = e2.getX() - e1.getX();
                float dy = e2.getY() - e1.getY();
                // Horizontal swipes change stream links; vertical swipes retain channel navigation.
                if (Math.abs(dx) > 120 && Math.abs(vx) > Math.abs(vy)) {
                    switchLink(dx < 0 ? 1 : -1);
                    return true;
                }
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
        saveTheatre();
        theatrePlaying = null;
        theatreLinks = null;
        list = new ArrayList<>(PlaybackQueue.list);
        originals.clear();
        if (player != null) playNow(Math.max(0, Math.min(PlaybackQueue.index, list.size() - 1)));
        else index = Math.max(0, Math.min(PlaybackQueue.index, list.size() - 1));
    }

    // ---------- picture-in-picture (phones) ----------

    boolean isTv() {
        return Tv.is(this);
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
        online.back();
        createPlayer();
        if (!list.isEmpty() && CastController.isPlaying(list.get(index))) showCasting(); // already on the TV
        else startChannel(false);
        showInfo();
        handler.removeCallbacks(meterTick);
        handler.postDelayed(meterTick, 5000);
        handler.removeCallbacks(freezeTick);
        handler.postDelayed(freezeTick, LiveWatch.CHECK_EVERY_MS);
        lastScreenTick = android.os.SystemClock.elapsedRealtime();
        handler.removeCallbacks(screenTick);
        if (ScreenTime.enabled(this)) handler.post(screenTick);
    }

    @Override
    protected void onPause() {
        super.onPause();
        saveTheatre();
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
        saveTheatre();
        theatrePlaying = null;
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
        // also when only the Home button was pressed: Android may never tell us more. Coming back fetches it again
        TorrentEngine.release(this);
        restoreDisplayMode();
        saveMobileBytes();
        if (bytesTotal.get() > 0) AppLog.i("data", "player closed: " + formatBytes(bytesTotal.get()) + " used this session");
        final StatusStore st = StatusStore.get(this);
        netExec.execute(st::save);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        TorrentEngine.release(this);
        handler.removeCallbacks(playbackTick);
        netExec.shutdownNow();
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

    /** OK was held down long enough to open the menu: its release does nothing more. */
    boolean okHeld;
    /** OK was pressed to jump in a film: holding and releasing it does nothing more. */
    boolean okDone;

    static boolean isOk(int code) {
        return code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER
                || code == KeyEvent.KEYCODE_NUMPAD_ENTER || code == KeyEvent.KEYCODE_BUTTON_A;
    }

    static boolean isArrow(int code) {
        return code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN
                || code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT;
    }

    boolean focusInControls() {
        View f = getCurrentFocus();
        while (f != null) {
            if (f == controls) return true;
            f = f.getParent() instanceof View ? (View) f.getParent() : null;
        }
        return false;
    }

    @Override
    public void onBackPressed() {
        // remote on the buttons: Back closes them first, the next Back leaves the player
        if (movie != null && movie.moving()) {
            movie.cancel(); // moving along a film: stay where it was
            return;
        }
        if (remoteNav && controls.getVisibility() == View.VISIBLE) {
            hideControls();
            return;
        }
        super.onBackPressed();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (list != null) {
            int code = event.getKeyCode();
            boolean down = event.getAction() == KeyEvent.ACTION_DOWN;

            // a film: OK jumps to the place picked with the arrows without waiting
            if (isOk(code) && down && event.getRepeatCount() == 0 && movie.moving() && !movie.onButton()) {
                movie.commit();
                okDone = true;
                return true;
            }
            if (isOk(code) && okDone) { // the rest of that press
                if (!down) okDone = false;
                return true;
            }
            if (movie.key(event, remoteNav && controls.getVisibility() == View.VISIBLE)) return true;

            // controls opened with OK: arrows move between the buttons and OK presses the one selected
            if (remoteNav && controls.getVisibility() == View.VISIBLE && (isArrow(code) || isOk(code))) {
                if (down) keepControlsUp();
                if (!focusInControls()) {
                    if (down) focusPlay();
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }

            // OK: a press opens the controls; holding it opens the full menu (many remotes have no Menu key)
            if (isOk(code)) {
                if (down) {
                    if (event.getRepeatCount() == 0) okHeld = false;
                    else if (!okHeld && (event.isLongPress() || event.getRepeatCount() >= 3)) {
                        okHeld = true;
                        showPlayerMenu();
                    }
                    return true;
                }
                if (event.getAction() == KeyEvent.ACTION_UP) {
                    if (okHeld || event.isCanceled()) {
                        okHeld = false;
                        return true;
                    }
                    if (skipButton.getVisibility() == View.VISIBLE && !remoteNav) {
                        doSkip(); // "Skip intro" / "Skip credits" is on screen: OK presses it
                    } else {
                        openControlsForRemote();
                    }
                    return true;
                }
            }
        }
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
                // ▲/▼ follow the list as it looks on screen: ▲ = the channel above, ▼ = below
                case KeyEvent.KEYCODE_DPAD_UP:
                    switchChannel(-1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    switchChannel(1);
                    return true;
                // CH+/CH− work like a TV: CH+ = the next (higher-numbered) channel
                case KeyEvent.KEYCODE_CHANNEL_UP:
                case KeyEvent.KEYCODE_PAGE_UP:
                    switchChannel(1);
                    return true;
                case KeyEvent.KEYCODE_CHANNEL_DOWN:
                case KeyEvent.KEYCODE_PAGE_DOWN:
                    switchChannel(-1);
                    return true;
                case KeyEvent.KEYCODE_INFO:
                    showInfo();
                    if (inTheatre()) showDetails();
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
                // ◀/▶: the channel's other links; in a movie or catch-up programme, -10 s / +10 s
                // (live TV rewinds with ⏪/⏩ or the seek bar under OK)
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    if (arrowsSeek()) seekBy(-SEEK_STEP_MS);
                    else stepLink(-1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    if (arrowsSeek()) seekBy(SEEK_STEP_MS);
                    else stepLink(1);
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
