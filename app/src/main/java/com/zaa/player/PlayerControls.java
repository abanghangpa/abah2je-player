package com.zaa.player;

import android.app.AlertDialog;
import android.os.Build;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.Player;
import androidx.media3.common.Tracks;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import com.zaa.player.CastController.TvTarget;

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
 * Player screen: on-screen controls, info box, TV seeking, casting, number entry and the player menu.
 * Part of {@link PlayerActivity}, split into layers to keep each file small: PlayerBase -> PlayerDataMeter -> PlayerTheatre -> PlayerRecovery -> PlayerTracks -> PlayerScreenTime -> PlayerYouTube -> PlayerControls -> PlayerEngine -> PlayerActivity.
 */
abstract class PlayerControls extends PlayerYouTube {
    TextView ctlName, ctlSub, ctlTile, ctlScreen, ctlQuality, ctlBehind;
    android.widget.ProgressBar ctlProgress;
    android.widget.ImageButton ctlPause;
    View ctlRewind, ctlLive;
    LogoView ctlLogo;
    final Runnable controlsTick = new Runnable() {
        @Override
        public void run() {
            if (controls == null || controls.getVisibility() != View.VISIBLE) return;
            updateControls();
            handler.postDelayed(this, 1000);
        }
    };

    // number entry: 1-2-3 on the remote jumps to channel 123
    final StringBuilder numberTyped = new StringBuilder();
    final Runnable commitNumber = this::goToTypedNumber;

    // ---------- number entry ----------

    void typeDigit(int d) {
        if (numberTyped.length() >= 5) numberTyped.setLength(0);
        numberTyped.append(d);
        info.setText("Go to channel  " + numberTyped + "_");
        info.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideInfo);
        handler.removeCallbacks(commitNumber);
        handler.postDelayed(commitNumber, 1500);
    }

    void goToTypedNumber() {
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

    // ---------- casting to a TV ----------

    /** Finds TVs on the Wi-Fi (Google Cast and DLNA) and casts the current channel to the one picked. */
    void showCastPicker() {
        final List<TvTarget> tvs = new ArrayList<>();
        final List<String> rows = new ArrayList<>();
        final android.widget.ArrayAdapter<String> adapter = new android.widget.ArrayAdapter<>(this,
                android.R.layout.simple_list_item_1, rows);
        final AlertDialog dlg = new TvDialog(this)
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

    void castCurrentTo(final TvTarget tv) {
        if (tv == null || list.isEmpty()) return;
        final Channel c = list.get(index);
        final int forIndex = index;
        if (TorrentLink.is(c.url)) {
            if (player != null) player.stop();
            TorrentEngine.release(this);
            showError("Torrents can't be cast: they only play on this device.\n\nPick a direct link, or stop casting.");
            return;
        }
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
            new TvDialog(this)
                    .setTitle("Couldn't cast to " + tv.name())
                    .setMessage(err + (wasCasting ? "" : "\n\nPlaying it here instead."))
                    .setPositiveButton("OK", null)
                    .show();
            if (!wasCasting) startChannel(false);
        });
    }

    void tvSeekBy(final long deltaMs) {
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
    void showTvSeek() {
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
                    if (err != null) Toast.makeText(PlayerControls.this, "Couldn't seek: " + err, Toast.LENGTH_SHORT).show();
                });
            }
        });
        final AlertDialog dlg = new TvDialog(this)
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
    void showCasting() {
        TvTarget tv = CastController.current();
        if (tv == null) return;
        showError("📺 Playing on " + tv.name() + (CastController.isPaused() ? " (paused)" : "")
                + "\n" + (CastController.nowTitle() != null ? CastController.nowTitle() : "")
                + "\n\n▲/▼ or swipe to change channel on the TV\nMenu → Stop casting to watch here");
        showInfo();
    }

    void stopCasting() {
        CastController.stop(this);
        error.setVisibility(View.GONE);
        startChannel(false);
    }

    // =====================================================================================
    // #8 Pause / rewind live
    // =====================================================================================

    boolean canSeek() {
        return player != null && player.isCurrentMediaItemSeekable() && player.getDuration() != C.TIME_UNSET
                && player.getDuration() > 30_000;
    }

    void togglePause() {
        if (player == null) return;
        boolean play = !player.getPlayWhenReady();
        player.setPlayWhenReady(play);
        if (play && player.getPlaybackState() == Player.STATE_IDLE) player.prepare();
        showInfo();
    }

    void seekBy(long ms) {
        if (!canSeek()) {
            Toast.makeText(this, "This channel can't be rewound", Toast.LENGTH_SHORT).show();
            return;
        }
        long target = Math.max(0, Math.min(player.getDuration(), player.getCurrentPosition() + ms));
        player.seekTo(target);
        Toast.makeText(this, ms < 0 ? "⏪ " + (-ms / 1000) + "s" : "⏩ " + (ms / 1000) + "s", Toast.LENGTH_SHORT).show();
        showInfo();
    }

    void goLive() {
        if (player == null) return;
        player.seekToDefaultPosition();
        player.setPlayWhenReady(true);
        Toast.makeText(this, "🔴 Live", Toast.LENGTH_SHORT).show();
        showInfo();
    }

    String liveLine() {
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
            if (canSeek()) s += " · ⏪/⏩ rewind";
        }
        return s;
    }

    /** "Link 2 of 6 · caonima.898757.xyz · ◀/▶ change link": which link of the channel is playing. */
    String linkLine() {
        if (list == null || list.isEmpty()) return "";
        int[] at = linkPosition();
        String url = list.get(index).url;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^[a-zA-Z]+://([^/:?#|]+)").matcher(url);
        String host = m.find() ? m.group(1) : "";
        StringBuilder b = new StringBuilder("Link ").append(at[0]).append(" of ").append(at[1]);
        if (!host.isEmpty()) b.append(" · ").append(host);
        if (at[1] > 1 && isTv() && !arrowsSeek()) b.append(" · ◀/▶ change link");
        return b.toString();
    }

    /** ◀/▶ rewind only in something with a beginning and an end: a movie or a catch-up programme. */
    boolean arrowsSeek() {
        return canSeek() && player != null && !player.isCurrentMediaItemLive();
    }

    /** {this link's number (1-based), number of links} for the channel on screen. */
    int[] linkPosition() {
        if (list == null || list.isEmpty()) return new int[]{1, 1};
        if (inTheatre()) {
            TheatreLinks theatre = theatreLinks;
            return theatre == null ? new int[]{1, 1} : new int[]{theatre.position() + 1, theatre.all.size()};
        }
        List<Channel> links = linksForCurrent();
        String cur = Dedupe.urlKey(list.get(index));
        for (int i = 0; i < links.size(); i++) {
            if (Dedupe.urlKey(links.get(i)).equals(cur)) return new int[]{i + 1, links.size()};
        }
        return new int[]{1, Math.max(1, links.size())};
    }

    /** ◀/▶ on the remote: the previous / next link of this channel, round in a circle. */
    void stepLink(int delta) {
        if (list == null || list.isEmpty()) return;
        if (inTheatre()) {
            stepTheatreLink(delta, true);
            return;
        }
        List<Channel> links = linksForCurrent();
        if (links.size() < 2) {
            Toast.makeText(this, "Only one link for this channel", Toast.LENGTH_SHORT).show();
            return;
        }
        int at = linkPosition()[0] - 1;
        int next = ((at + delta) % links.size() + links.size()) % links.size();
        selectLink(links.get(next), next + 1, links.size());
    }

    // =====================================================================================
    // Info overlay & menus
    // =====================================================================================

    void updateInfoText() {
        Channel c = list.get(index);
        StringBuilder t = new StringBuilder(inTheatre() ? "" : channelNumber(index) + "   ")
                .append(ytTitle != null ? ytTitle : c.name).append('\n').append(c.group);
        if (!ytLine.isEmpty()) t.append('\n').append(ytLine);
        if (player != null) {
            Format f = player.getVideoFormat();
            if (f != null) {
                float fps = measuredFps > 0 ? measuredFps : f.frameRate;
                String q = Quality.describe(f.width, f.height, fps, f.bitrate);
                if (!q.isEmpty()) t.append('\n').append(q);
            }
            String links = linkLine();
            if (!links.isEmpty()) t.append('\n').append(links);
            t.append('\n').append(qualityLine(f));
            t.append('\n').append(captionLine());
            t.append("\nBuffer ").append(Math.round(player.getTotalBufferedDuration() / 1000f)).append("s · ")
                    .append(BufferMode.NAMES[bufferMode]);
            if (softwareDecoders) t.append(" · backup decoder");
            t.append('\n').append(dataLine());
            String live = liveLine();
            if (!live.isEmpty()) t.append('\n').append(live);
            t.append("\n").append(menuHint()).append(" for options");
        }
        info.setText(t.toString());
    }

    String qualityLine(Format playing) {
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

    void showInfo() {
        if (Build.VERSION.SDK_INT >= 24 && isInPictureInPictureMode()) return;
        // already moving around the buttons with the remote (e.g. just pressed Pause): stay there.
        // Otherwise a banner: the buttons can't take the remote's focus until OK opens them.
        boolean keepNav = remoteNav && controls.getVisibility() == View.VISIBLE;
        if (!keepNav) {
            remoteNav = false;
            ((android.view.ViewGroup) controls).setDescendantFocusability(android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        }
        updateInfoText();
        // phone: the controls say enough; TV: the stream details show with them
        info.setVisibility(isTv() ? View.VISIBLE : View.GONE);
        controls.setVisibility(View.VISIBLE);
        updateControls();
        handler.removeCallbacks(controlsTick);
        handler.postDelayed(controlsTick, 1000);
        handler.removeCallbacks(hideInfo);
        handler.postDelayed(hideInfo, keepNav ? REMOTE_HIDE_MS : 4000);
    }

    /** Remote: shows the controls and puts the remote on Play/Pause, so the buttons can be reached. */
    void openControlsForRemote() {
        if (Build.VERSION.SDK_INT >= 24 && isInPictureInPictureMode()) return;
        showInfo();
        remoteNav = true;
        ((android.view.ViewGroup) controls).setDescendantFocusability(android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS);
        ctlPause.requestFocus();
        keepControlsUp();
    }

    /** The remote is in use on the controls: keep them up a while longer. */
    void keepControlsUp() {
        handler.removeCallbacks(hideInfo);
        handler.postDelayed(hideInfo, REMOTE_HIDE_MS);
    }

    /** Hides the controls and the stream details. */
    void hideControls() {
        handler.removeCallbacks(hideInfo);
        controls.setVisibility(View.GONE);
        info.setVisibility(View.GONE);
        remoteNav = false;
    }

    static final long REMOTE_HIDE_MS = 8000;

    /** Stream details on request (phone menu). */
    void showDetails() {
        updateInfoText();
        info.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideInfo);
        handler.postDelayed(hideInfo, 8000);
    }

    // ---------- on-screen controls ----------

    static final int[] TILE_COLORS = {0xFFE4572E, 0xFF3DA9FC, 0xFFFFC94D, 0xFF4ADE80,
            0xFFF472B6, 0xFFA78BFA, 0xFFFB923C, 0xFF2DD4BF};

    void setUpControls() {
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
            if (!remoteNav) showInfo();
        });
        findViewById(R.id.ctlMore).setOnClickListener(v -> showPlayerMenu());
        ctlRewind.setOnClickListener(v -> seekBy(-30_000));
        ctlPause.setOnClickListener(v -> togglePause());
        ctlLive.setOnClickListener(v -> {
            if (inTheatre()) showJumpTo();
            else goLive();
        });
    }

    android.graphics.drawable.GradientDrawable roundRect(int color, float radiusDp) {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radiusDp * getResources().getDisplayMetrics().density);
        return g;
    }

    void updateControls() {
        if (list == null || list.isEmpty()) return;
        Channel c = list.get(index);
        ctlName.setText(ytTitle != null ? ytTitle : c.name);
        String group = c.group == null ? "" : c.group;
        ctlSub.setText(inTheatre() ? group : "CH " + channelNumber(index) + (group.isEmpty() ? "" : " · " + group));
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
            if (inTheatre()) { // a film: where you are in it, instead of how far behind live
                ctlBehind.setText(clock(pos) + " / " + clock(dur));
                ctlLive.setEnabled(true);
            }
        }
        ((TextView) ctlLive).setText(inTheatre() ? "Jump to…" : "Go to live");
        findViewById(R.id.ctlLiveBadge).setVisibility(inTheatre() ? View.GONE : View.VISIBLE);
    }

    /** The channel's stable number (same as on the main screen), else its place in this list. */
    int channelNumber(int i) {
        if (PlaybackQueue.numbers != null && i >= 0 && i < list.size()) {
            Integer n = PlaybackQueue.numbers.get(originalOf(list.get(i)));
            if (n != null) return n;
        }
        return i + 1;
    }

    /** Keeps a link that was played on its own. */
    void saveThisLink(boolean favourite) {
        Channel c = originalOf(list.get(index));
        String name = ytTitle != null ? ytTitle : c.name;
        String where = LinkSaver.save(this, LinkSaver.linkOf(c), name, favourite);
        Toast.makeText(this, "Saved to " + where + (favourite ? " and favourites" : "")
                + ". It shows in your list when you go back.", Toast.LENGTH_LONG).show();
    }

    static String formatBehind(long ms) {
        long s = ms / 1000;
        if (s >= 3600) return String.format(java.util.Locale.US, "%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60);
        return String.format(java.util.Locale.US, "%d:%02d", s / 60, s % 60);
    }

    void showPlayerMenu() {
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
            labels.add(inTheatre() ? "⏩ Jump to…" : "🔴 Go to live");
            actions.add(inTheatre() ? this::showJumpTo : this::goLive);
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
        if (inTheatre()) {
            labels.add("🔗 Links (" + linkPosition()[1] + ")");
            actions.add(this::showTheatreLinks);
        } else {
            labels.add("🔁 Other versions of this channel…");
            actions.add(() -> offerBackup("", true));
        }
        final Channel cur = list.get(index);
        final List<Channel> copies = Dedupe.copiesOf(cur, PlaybackQueue.copiesIndex, PlaybackQueue.allChannels);
        if (!copies.isEmpty() && !inTheatre()) {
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
        labels.add("🎞 Quality: " + qualityLabel() + (isTv() ? "" : " (tap to change)"));
        actions.add(this::showQualityMenu);
        if (PlaybackQueue.sourceFor(list.get(index)) == null && !inTheatre()) {
            // a link played on its own (pasted into search): offer to keep it
            labels.add("＋ Save this link to a playlist");
            actions.add(() -> saveThisLink(false));
            labels.add("★ Save this link and add to favourites");
            actions.add(() -> saveThisLink(true));
        }
        labels.add("📺 Picture: " + RESIZE_NAMES[resizeIdx] + (isTv() ? "" : " (tap to change)"));
        actions.add(this::cycleResize);
        labels.add("ℹ Stream details");
        actions.add(this::showDetails);
        new TvDialog(this)
                .setTitle(list.get(index).name)
                .setItems(labels.toArray(new String[0]), (d, which) -> actions.get(which).run())
                .setNegativeButton("Close", null)
                .show();
    }
}
