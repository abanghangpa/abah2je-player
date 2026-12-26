package com.zaa.player;

import android.view.KeyEvent;
import android.view.View;
import android.widget.ImageButton;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;


import java.util.Date;

/**
 * The buttons under a film or an episode (Home Theatre only; live TV keeps its own): a bar to move along,
 * back / play / forward, the episodes, and subtitles, sound, links, speed and picture by name.
 */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
final class MovieControls {
    /** The film moves this long after the last press of an arrow. */
    private static final long SETTLE_MS = 700;
    private static final float[] SPEEDS = {0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f};
    private static final String[] SPEED_NAMES = {"0.75×", "Normal", "1.25×", "1.5×", "1.75×", "2×"};

    private final PlayerControls host;
    private final View bar, liveBar, liveSide, times, restart, back, forward, next;
    private final TextView at, left, links, speedButton;
    private final SeekBar seek;
    private final ImageButton play;
    private final Scrub scrub = new Scrub();
    private String scrubbed; // what was playing when the bar was moved
    private boolean dragging;
    private float speed = 1f;
    private final Runnable settle = this::commit;

    MovieControls(PlayerControls host) {
        this.host = host;
        bar = host.findViewById(R.id.movieBar);
        liveBar = host.findViewById(R.id.ctlBottom);
        liveSide = host.findViewById(R.id.ctlSide);
        times = host.findViewById(R.id.movieTimes);
        at = host.findViewById(R.id.movieAt);
        left = host.findViewById(R.id.movieLeft);
        seek = host.findViewById(R.id.movieSeek);
        restart = host.findViewById(R.id.movieRestart);
        back = host.findViewById(R.id.movieBack);
        play = host.findViewById(R.id.moviePlay);
        forward = host.findViewById(R.id.movieForward);
        next = host.findViewById(R.id.movieNext);
        links = host.findViewById(R.id.movieLinks);
        speedButton = host.findViewById(R.id.movieSpeed);

        seek.setOnClickListener(v -> host.togglePause()); // OK on the bar
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                if (!fromUser || !dragging || !host.canSeek()) return;
                scrub.to(p * 1000L, host.player.getDuration());
                host.keepControlsUp();
                update();
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
                dragging = true;
                scrubbed = playing();
                host.handler.removeCallbacks(settle);
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
                dragging = false;
                commit();
            }
        });
        restart.setOnClickListener(v -> startAgain());
        back.setOnClickListener(v -> move(-1, 0));
        forward.setOnClickListener(v -> {
            for (int i = 0; i < 3; i++) move(1, 0);
        });
        play.setOnClickListener(v -> host.togglePause());
        next.setOnClickListener(v -> {
            int n = host.nextEpisodeIndex();
            if (n >= 0) host.playNow(n);
        });
        host.findViewById(R.id.movieSubtitles).setOnClickListener(v -> host.showCaptionMenu());
        host.findViewById(R.id.movieSound).setOnClickListener(v -> host.showAudioMenu());
        links.setOnClickListener(v -> host.showTheatreLinks());
        speedButton.setOnClickListener(v -> showSpeeds());
        host.findViewById(R.id.moviePicture).setOnClickListener(v -> host.cycleResize());
        host.findViewById(R.id.movieJump).setOnClickListener(v -> host.showJumpTo());
        host.findViewById(R.id.movieMore).setOnClickListener(v -> host.showPlayerMenu());
    }

    /** Shows the film's buttons or live TV's, whichever is playing, and brings the film's up to date. */
    void update() {
        boolean film = host.inTheatre();
        bar.setVisibility(film ? View.VISIBLE : View.GONE);
        liveBar.setVisibility(film ? View.GONE : View.VISIBLE);
        liveSide.setVisibility(film ? View.GONE : View.VISIBLE);
        host.skipButton.setTranslationY(film && host.controls.getVisibility() == View.VISIBLE
                ? -80 * host.getResources().getDisplayMetrics().density : 0); // above the bar
        if (!film) return;

        boolean playing = host.player != null && host.player.getPlayWhenReady();
        play.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
        play.setContentDescription(playing ? "Pause" : "Play");
        boolean can = host.canSeek();
        times.setVisibility(can ? View.VISIBLE : View.GONE);
        show(seek, can);
        show(restart, can || host.previousEpisodeIndex() >= 0);
        show(back, can);
        show(forward, can);
        show(next, host.nextEpisodeIndex() >= 0);
        int[] link = host.linkPosition();
        links.setText(link[1] > 1 ? "Links  " + link[0] + "/" + link[1] : "Links");
        speedButton.setText(speed == 1f ? "Speed" : "Speed  " + name(speed));
        if (!can) return;

        long total = host.player.getDuration();
        long pos = scrub.active() ? scrub.target() : host.player.getCurrentPosition();
        seek.setMax((int) (total / 1000));
        if (!dragging) seek.setProgress((int) (pos / 1000));
        seek.setSecondaryProgress((int) (host.player.getBufferedPosition() / 1000));
        at.setText((scrub.active() ? "Go to " : "") + PlayerBase.clock(pos) + " / " + PlayerBase.clock(total));
        long wait = Scrub.realTimeLeft(pos, total, host.player.getPlaybackParameters().speed);
        left.setText("ends " + android.text.format.DateFormat.getTimeFormat(host)
                .format(new Date(System.currentTimeMillis() + wait)));
    }

    /** Hiding the button the remote is on would lose the remote's place. */
    private void show(View v, boolean on) {
        if (!on && v.isFocused()) play.requestFocus();
        v.setVisibility(on ? View.VISIBLE : View.GONE);
    }

    void focusPlay() {
        play.requestFocus();
    }

    // ---------- moving along the film ----------

    /**
     * The remote's keys that mean something else in a film than on live TV. onButtons: the remote is moving
     * between the buttons, so ◀/▶ are only for the bar when that is the one selected.
     */
    boolean key(KeyEvent e, boolean onButtons) {
        if (!host.inTheatre()) return false;
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        int code = e.getKeyCode();
        boolean left = code == KeyEvent.KEYCODE_DPAD_LEFT, right = code == KeyEvent.KEYCODE_DPAD_RIGHT;
        if (left || right) {
            if (!host.arrowsSeek() || onButtons && !seek.isFocused()) return false;
            if (down) move(right ? 1 : -1, e.getRepeatCount());
            return true;
        }
        if (code == KeyEvent.KEYCODE_MEDIA_REWIND || code == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) {
            if (!host.arrowsSeek()) return false;
            if (down) move(code == KeyEvent.KEYCODE_MEDIA_REWIND ? -1 : 1, e.getRepeatCount());
            return true;
        }
        // up and down change the channel on live TV; here they'd leave the film by accident
        if (!onButtons && (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN)) {
            if (down && e.getRepeatCount() == 0) host.openControlsForRemote();
            return true;
        }
        return false;
    }

    private void move(int direction, int repeat) {
        if (!host.canSeek()) return;
        if (!scrub.active()) scrubbed = playing();
        scrub.step(direction, repeat, host.player.getCurrentPosition(), host.player.getDuration());
        host.showInfo();
        host.handler.removeCallbacks(settle);
        host.handler.postDelayed(settle, SETTLE_MS);
    }

    /** Is the film about to jump? OK then does it at once, and Back calls it off. */
    boolean moving() {
        return scrub.active();
    }

    /** Is the remote on a button (−10, +30, Pause…), which OK should press? */
    boolean onButton() {
        return host.remoteNav && host.controls.getVisibility() == View.VISIBLE && !seek.isFocused();
    }

    void commit() {
        host.handler.removeCallbacks(settle);
        long to = scrub.take();
        if (to >= 0 && host.canSeek() && playing().equals(scrubbed)) host.player.seekTo(to);
        update();
    }

    void cancel() {
        host.handler.removeCallbacks(settle);
        scrub.take();
        update();
    }

    private String playing() {
        return host.originalOf(host.list.get(host.index)).url;
    }

    /** To the beginning; pressed there, to the episode before. */
    private void startAgain() {
        int before = host.previousEpisodeIndex();
        boolean atStart = !host.canSeek() || host.player.getCurrentPosition() < 10_000;
        cancel();
        if (atStart && before >= 0) {
            host.playNow(before);
        } else if (host.canSeek()) {
            host.player.seekTo(0);
            host.showInfo();
        }
    }

    // ---------- speed ----------

    private static String name(float speed) {
        for (int i = 0; i < SPEEDS.length; i++) if (SPEEDS[i] == speed) return SPEED_NAMES[i];
        return speed + "×";
    }

    private void showSpeeds() {
        String[] labels = SPEED_NAMES.clone();
        for (int i = 0; i < labels.length; i++) if (SPEEDS[i] == speed) labels[i] = "✓ " + labels[i];
        new TvDialog(host)
                .setTitle("Speed")
                .setItems(labels, (d, which) -> {
                    speed = SPEEDS[which];
                    applySpeed();
                    if (speed != 1f && Store.dolbyPassthrough(host)) {
                        Toast.makeText(host, "Dolby sent to a soundbar only plays at normal speed", Toast.LENGTH_LONG).show();
                    }
                    host.showInfo();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    /** For a new player, or a new item: the speed chosen is kept from episode to episode, and live TV is always normal. */
    void applySpeed() {
        if (!host.inTheatre()) speed = 1f;
        if (host.player != null && host.player.getPlaybackParameters().speed != speed) host.player.setPlaybackSpeed(speed);
    }
}
