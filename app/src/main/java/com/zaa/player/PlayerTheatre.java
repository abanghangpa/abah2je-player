package com.zaa.player;

import android.view.KeyEvent;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import androidx.media3.common.C;
import androidx.media3.common.Player;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Player screen: Home Theatre films and episodes: getting their links from the add-on, resuming,
 * jumping to a time and going on to the next episode.
 * Part of {@link PlayerActivity}, split into layers to keep each file small: PlayerBase -> PlayerDataMeter -> PlayerTheatre -> PlayerRecovery -> PlayerTracks -> PlayerScreenTime -> PlayerYouTube -> PlayerControls -> PlayerEngine -> PlayerActivity.
 */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
abstract class PlayerTheatre extends PlayerDataMeter {
    /** Film or episode (as it is in the list) -> the links the add-on gave for it. */
    final Map<Channel, List<Channel>> theatreLinks = new IdentityHashMap<>();
    /** The film or episode the player has loaded, or null. */
    Channel theatrePlaying;
    /** Its last known place, kept across reconnects and changes of link. */
    long theatrePosMs, theatreDurMs;
    private int theatreTicks;

    /** Is the current item from Home Theatre? */
    boolean inTheatre() {
        return list != null && index >= 0 && index < list.size() && Stremio.isRef(originalOf(list.get(index)).url);
    }

    /** Has this item played at all since it was picked? */
    abstract boolean hasBeenReady();

    abstract int effectiveMaxHeight();

    /** Asks the add-on for links, then plays the first; the rest are the item's other links. */
    void startTheatre(final Channel item) {
        final int token = ++ytToken; // also forgets a YouTube lookup, and is forgotten by the next item
        final int forIndex = index;
        player.stop();
        theatreLinks.remove(item);
        theatrePosMs = TheatreStore.position(this, item.url);
        theatreDurMs = 0;
        showError("Finding links for " + item.name + "…");
        AppLog.i("theatre", "asking for links: " + item.name);
        final boolean torrents = Torrents.on(this);
        // its own thread: an add-on can take half a minute, and netExec has other work
        new Thread(() -> {
            Stremio.Links got = null;
            String why = null;
            try {
                got = Stremio.links(item, torrents, torrents ? Torrents.fit(this, effectiveMaxHeight()) : new TorrentPick.Fit());
            } catch (Exception e) {
                why = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            }
            final Stremio.Links links = got;
            final String failure = why;
            handler.post(() -> {
                if (player == null || token != ytToken || forIndex != index) return; // moved on
                if (links == null) {
                    AppLog.w("theatre", "no answer: " + failure);
                    showError("Couldn't get links for " + item.name + "\n" + failure
                            + "\n\nCheck your connection, or your add-on's setup.");
                    return;
                }
                AppLog.i("theatre", links.playable.size() + " links, " + links.torrents + " torrents left out");
                if (links.playable.isEmpty()) {
                    showError("No playable links for " + item.name
                            + (links.message.isEmpty() ? "" : "\n" + links.message)
                            + (links.torrents > 0 ? "\n\nThe add-on only gave torrents, and they're off. "
                            + "Turn them on in Home Theatre → ⚙ → Torrents, or set up a debrid or Usenet service "
                            + "in the add-on to get direct links." : ""));
                    if (links.torrents > 0 && Torrents.supported() && !isFinishing()) {
                        Torrents.askTurnOn(this, () -> {
                            if (player != null && forIndex == index) startTheatre(item);
                        });
                    }
                    return;
                }
                error.setVisibility(View.GONE);
                theatreLinks.put(item, links.playable);
                for (Channel l : links.playable) originals.put(l, item);
                list.set(index, links.playable.get(0));
                startChannel(false);
                showInfo();
            });
        }, "theatre-links").start();
    }

    /** Every 2 s: remembers the place, and saves it now and then in case the app is closed abruptly. */
    void trackTheatre() {
        trackTorrent();
        if (player == null || theatrePlaying == null) return;
        if (player.getPlaybackState() != Player.STATE_READY) return;
        long dur = player.getDuration();
        if (dur == C.TIME_UNSET || player.isCurrentMediaItemLive()) return; // a TV channel: no place to keep
        theatrePosMs = player.getCurrentPosition();
        theatreDurMs = dur;
        if (++theatreTicks % 10 == 0) saveTheatre();
    }

    /** Says how a torrent is coming along while it's waited for, and stops it when Wi-Fi is lost. */
    private void trackTorrent() {
        if (player == null || list == null || index >= list.size() || !TorrentLink.is(list.get(index).url)) return;
        String going = TorrentEngine.progress(this);
        if (going == null) return;
        String no = Torrents.refusal(this);
        if (no != null) {
            saveTheatre();
            player.stop();
            TorrentEngine.release(this);
            showError(no);
        } else if (player.getPlaybackState() == Player.STATE_BUFFERING) {
            showError((hasBeenReady() ? "Waiting for more of the film" : "Starting the torrent") + "\n" + going);
        }
    }

    void saveTheatre() {
        if (theatrePlaying == null || theatreDurMs <= 0) return;
        if (player != null && player.getPlaybackState() == Player.STATE_READY) {
            theatrePosMs = player.getCurrentPosition();
        }
        int next = nextEpisodeIndex();
        TheatreStore.remember(this, theatrePlaying.url, theatrePosMs, theatreDurMs,
                next >= 0 ? originalOf(list.get(next)).url : null);
    }

    /** Going to another item: saves the place, and drops the links, which expire. */
    void leaveTheatreItem() {
        if (!inTheatre()) return;
        saveTheatre();
        theatrePlaying = null;
        Channel item = originalOf(list.get(index));
        List<Channel> links = theatreLinks.remove(item);
        if (links != null) for (Channel l : links) originals.remove(l);
        list.set(index, item);
    }

    void onTheatreEnded() {
        if (theatrePlaying == null || theatreDurMs <= 0) return;
        theatrePosMs = theatreDurMs;
        int next = nextEpisodeIndex();
        if (next >= 0) {
            Toast.makeText(this, "Next: " + list.get(next).name, Toast.LENGTH_LONG).show();
            playNow(next);
        } else {
            saveTheatre();
            finish();
        }
    }

    /** A slider to go anywhere in the film; ◀/▶ on the remote move it a minute at a time. */
    void showJumpTo() {
        if (player == null || player.getDuration() == C.TIME_UNSET) return;
        final int total = (int) (player.getDuration() / 1000);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.setPadding(pad, pad / 2, pad, 0);
        final TextView time = new TextView(this);
        time.setTextSize(18);
        time.setGravity(android.view.Gravity.CENTER);
        final android.widget.SeekBar bar = new android.widget.SeekBar(this);
        bar.setMax(total);
        bar.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(android.widget.SeekBar s, int p, boolean fromUser) {
                time.setText(clock(p * 1000L) + " / " + clock(total * 1000L));
            }

            @Override public void onStartTrackingTouch(android.widget.SeekBar s) {}
            @Override public void onStopTrackingTouch(android.widget.SeekBar s) {}
        });
        bar.setProgress((int) (player.getCurrentPosition() / 1000));
        bar.setKeyProgressIncrement(60);
        time.setText(clock(bar.getProgress() * 1000L) + " / " + clock(total * 1000L));
        box.addView(time);
        box.addView(bar);
        final Runnable go = () -> {
            if (player != null) player.seekTo(bar.getProgress() * 1000L);
            showInfo();
        };
        final android.app.AlertDialog dlg = new TvDialog(this)
                .setTitle("Jump to")
                .setView(box)
                .setPositiveButton("Go", (d, w) -> go.run())
                .setNegativeButton("Cancel", null)
                .create();
        bar.setOnKeyListener((v, code, ev) -> {
            if (code != KeyEvent.KEYCODE_DPAD_CENTER && code != KeyEvent.KEYCODE_ENTER) return false;
            if (ev.getAction() == KeyEvent.ACTION_UP) {
                dlg.dismiss();
                go.run();
            }
            return true;
        });
        dlg.show();
        bar.requestFocus();
    }
}
