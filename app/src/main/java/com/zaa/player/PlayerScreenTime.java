package com.zaa.player;

import android.app.AlertDialog;
import android.os.Build;
import android.widget.Toast;

import androidx.media3.common.Player;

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
 * Player screen: screen-time limits and the parent PIN prompt.
 * Part of {@link PlayerActivity}, split into layers to keep each file small: PlayerBase -> PlayerDataMeter -> PlayerTheatre -> PlayerRecovery -> PlayerTracks -> PlayerScreenTime -> PlayerYouTube -> PlayerControls -> PlayerEngine -> PlayerActivity.
 */
abstract class PlayerScreenTime extends PlayerTracks {

    /** Adds the time watched since the last tick to today's screen time. */
    void accountScreenTime() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (player != null && player.isPlaying()) {
            ScreenTime.addUsed(this, Math.min(now - lastScreenTick, 30_000L));
        }
        lastScreenTick = now;
    }

    /** Today's screen time is used up: stop, and only a parent's PIN lets watching go on. */
    void lockForScreenTime() {
        if (player != null) player.setPlayWhenReady(false);
        if (Build.VERSION.SDK_INT >= 24 && isInPictureInPictureMode()) {
            finish(); // a dialog can't show in the small window
            return;
        }
        if (screenLockDialog != null && screenLockDialog.isShowing()) return;
        AppLog.i("screentime", "limit reached (" + ScreenTime.label(ScreenTime.limitMinutes(this)) + ")");
        screenLockDialog = new TvDialog(this)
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

    void askParentPin() {
        if (Store.pinHash(this) == null) { // no PIN was ever set: nothing to check
            offerMoreTime();
            return;
        }
        final android.widget.EditText e = new android.widget.EditText(this);
        e.setInputType(android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        e.setHint("PIN");
        e.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(8)});
        screenLockDialog = new TvDialog(this)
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
        Keys.submitOnDone(e, screenLockDialog);
        e.requestFocus();
    }

    /** Forgotten PIN at the lock: the recovery code also lets a parent allow more time. */
    void askRecoveryCode() {
        if (Store.recoveryHash(this) == null) {
            screenLockDialog = new TvDialog(this)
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
        screenLockDialog = new TvDialog(this)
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
        Keys.submitOnDone(code, screenLockDialog);
        code.requestFocus();
    }

    void offerMoreTime() {
        final long[] add = {15 * 60_000L, 30 * 60_000L, 60 * 60_000L, -1};
        String[] items = {"+15 minutes", "+30 minutes", "+1 hour", "No limit for the rest of today"};
        screenLockDialog = new TvDialog(this)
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
}
