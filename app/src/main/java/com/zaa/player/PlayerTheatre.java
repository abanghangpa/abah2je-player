package com.zaa.player;

import android.view.KeyEvent;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import androidx.media3.common.C;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;


/**
 * Player screen: Home Theatre films and episodes: getting their links from the add-on, resuming,
 * jumping to a time and going on to the next episode.
 * Part of {@link PlayerActivity}, split into layers to keep each file small: PlayerBase -> PlayerDataMeter -> PlayerTheatre -> PlayerRecovery -> PlayerTracks -> PlayerScreenTime -> PlayerYouTube -> PlayerControls -> PlayerEngine -> PlayerActivity.
 */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
abstract class PlayerTheatre extends PlayerDataMeter {
    /** The links the add-on gave for the film or episode on screen, or null. Read by the torrent's thread too. */
    volatile TheatreLinks theatreLinks;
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
        theatreLinks = null;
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
                    if (WrongClock.behind()) {
                        waitForNetwork(); // the add-on can't be asked until the clock is set
                        return;
                    }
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
                theatreLinks = new TheatreLinks(links.playable);
                for (Channel l : links.playable) originals.put(l, item);
                list.set(index, theatreLinks.current());
                startChannel(false);
                showInfo();
            });
        }, "theatre-links").start();
    }

    // ---------- choosing between a film's links ----------
    // Separate from live TV's, which swaps between copies of a channel as they drop.

    /**
     * The link stopped with an error. One that had been playing, or that the viewer picked, is tried again from the
     * same place and then kept; otherwise the next best takes over.
     */
    void theatreLinkFailed(PlaybackException e, boolean retryHelps) {
        final TheatreLinks links = theatreLinks;
        final Channel link = list.get(index);
        final int forIndex = index;
        boolean auto = TheatreStore.autoSwitch(this);
        // a direct link that never started, with others to go on to, isn't worth more tries
        boolean stay = TorrentLink.is(link.url) || links == null || links.patient(auto, hasBeenReady());
        if (retryHelps && stay && retries < PlayerRecovery.MAX_RETRIES) {
            retries++;
            showError("Connecting to this link again… (" + retries + "/" + PlayerRecovery.MAX_RETRIES + ")");
            final boolean hls = usingHls;
            handler.postDelayed(() -> {
                if (player != null && forIndex == index && list.get(index) == link) startChannel(hls);
            }, 2000L * retries);
            return;
        }
        final String why = e.getErrorCodeName() + PlayerRecovery.failureHint(link, e);
        final boolean local = Hosts.isLocal(link.url);
        final int token = ++netCheckToken;
        showError("Checking your connection…");
        netExec.execute(() -> {
            final boolean online = local || !clockAtFault(link.url) && NetCheck.hasInternet(getApplicationContext());
            handler.post(() -> {
                if (player == null || token != netCheckToken || forIndex != index || list.get(index) != link) return;
                if (!online) {
                    waitForNetwork();
                    return;
                }
                AppLog.e("theatre", link.name + ": this link failed (" + why + ")");
                Channel next = links == null ? null : links.failed(TheatreStore.autoSwitch(this), hasBeenReady());
                if (next != null) {
                    Toast.makeText(this, "That link can't be played. Trying link " + (links.position() + 1) + " of "
                            + links.all.size(), Toast.LENGTH_SHORT).show();
                    playTheatreLink(next);
                    return;
                }
                TorrentEngine.release(this);
                showError("Can't play this link\n" + why + "\n\n" + (links != null && links.all.size() > 1
                        ? "Try another: " + (isTv() ? "◀/▶" : "swipe left or right") + ", or Links in the menu."
                        : "The add-on gave no other link for it."));
            });
        });
    }

    private void playTheatreLink(Channel link) {
        originals.put(link, originalOf(list.get(index)));
        list.set(index, link);
        playNow(index);
    }

    private void pickTheatreLink(Channel link) {
        TheatreLinks links = theatreLinks;
        if (links == null || link == links.current()) return;
        links.pick(link);
        AppLog.i("theatre", "link " + (links.position() + 1) + " picked");
        Toast.makeText(this, "Link " + (links.position() + 1) + " of " + links.all.size(), Toast.LENGTH_SHORT).show();
        playTheatreLink(link);
    }

    /** The next or previous link; {@code round}: from the last on to the first. */
    void stepTheatreLink(int delta, boolean round) {
        TheatreLinks links = theatreLinks;
        if (links == null) return; // still asking for them
        int size = links.all.size(), to = links.position() + (delta >= 0 ? 1 : -1);
        if (size < 2) {
            Toast.makeText(this, "The add-on gave only this link", Toast.LENGTH_SHORT).show();
        } else if (!round && (to < 0 || to >= size)) {
            Toast.makeText(this, to < 0 ? "Already at the first link" : "Already at the last link",
                    Toast.LENGTH_SHORT).show();
        } else {
            pickTheatreLink(links.all.get((to + size) % size));
        }
    }

    void showTheatreLinks() {
        final TheatreLinks links = theatreLinks;
        if (links == null) return;
        String[] labels = new String[links.all.size()];
        for (int i = 0; i < labels.length; i++) {
            Channel c = links.all.get(i);
            labels[i] = (i + 1) + "  ·  " + (c == links.current() ? "Playing  ·  " : links.hasFailed(c) ? "Didn't play  ·  " : "")
                    + c.group;
        }
        final boolean auto = TheatreStore.autoSwitch(this);
        new TvDialog(this)
                .setTitle(list.get(index).name + " · " + labels.length + (labels.length == 1 ? " link" : " links"))
                .setItems(labels, (d, which) -> {
                    if (links == theatreLinks) pickTheatreLink(links.all.get(which));
                })
                .setPositiveButton(auto ? "Try next if one fails: on" : "Try next if one fails: off", (d, w) -> {
                    TheatreStore.setAutoSwitch(this, !auto);
                    Toast.makeText(this, !auto ? "If a link can't start, the next is tried. One you pick stays."
                            : "Links are never changed by themselves", Toast.LENGTH_LONG).show();
                })
                .setNegativeButton("Close", null)
                .show();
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
        TheatreLinks links = theatreLinks;
        theatreLinks = null;
        if (links != null) for (Channel l : links.all) originals.remove(l);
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
