package com.zaa.player;

import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.view.View;
import android.widget.Toast;

import androidx.media3.common.C;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import androidx.media3.exoplayer.source.MediaSource;

import java.util.ArrayList;
import java.util.List;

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
 * Player screen: YouTube playback, SponsorBlock skips, ad breaks and resume marks.
 * Part of {@link PlayerActivity}, split into layers to keep each file small: PlayerBase -> PlayerDataMeter -> PlayerTheatre -> PlayerRecovery -> PlayerTracks -> PlayerScreenTime -> PlayerYouTube -> PlayerControls -> PlayerEngine -> PlayerActivity.
 */
abstract class PlayerYouTube extends PlayerScreenTime {
    List<long[]> adBreaks = new ArrayList<>();
    /** The viewer unmuted the current break: leave breaks alone until this wall-clock time. */
    long unmutedUntilMs;
    int skipOffer = IntroSkip.NONE;
    boolean introAutoSkipped;

    // ---------- YouTube ----------

    void startYouTube(final Channel c) {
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

    /** A button to hand the video to another app, instead of only telling you how. */
    void offerOtherApp(final String url, boolean widespread) {
        if (isFinishing()) return;
        new TvDialog(this)
                .setTitle(widespread ? "YouTube isn't working here right now" : "Couldn't play this YouTube video")
                .setMessage("Open it in another app, such as NewPipe, SmartTube or YouTube?")
                .setPositiveButton("Open in another app", (d, w) -> openInOtherApp(url))
                .setNegativeButton("Not now", null)
                .show();
    }

    static String youTubeErrorText(Exception e) {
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
                + "\n\nHold OK on the remote (or hold the screen) → Open in another YouTube app, e.g. NewPipe or SmartTube"
                + "\nPress ▲/▼ or swipe to change channel";
    }

    /** Hands a YouTube link to another app (NewPipe, SmartTube, YouTube…) — e.g. while YouTube is broken here. */
    void openInOtherApp(String url) {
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
    void updateSponsorSkip() {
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
    void refreshAdBreaks() {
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

    void updateAdBreak() {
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

    void endAdBreak() {
        if (inAdBreak) AppLog.i("play", "ad break over: sound back on");
        inAdBreak = false;
        if (player != null) player.setVolume(1f);
        adDim.setVisibility(View.GONE);
        adBadge.setVisibility(View.GONE);
    }

    void unmuteThisBreak() {
        if (player == null) return;
        long[] b = AdBreaks.at(adBreaks, player.getCurrentPosition() * 1000L);
        long left = b != null ? Math.max(0, b[1] / 1000 - player.getCurrentPosition()) : 60_000;
        unmutedUntilMs = System.currentTimeMillis() + left + 2_000;
        endAdBreak();
    }

    // ---------- skip intro / credits ----------

    void resetBreaksAndSkip(Channel c) {
        adBreaks = new ArrayList<>();
        unmutedUntilMs = 0;
        endAdBreak();
        showKey = IntroSkip.showKey(c.name);
        marks = Store.introMarks(this, showKey);
        introAutoSkipped = false;
        hideSkip();
    }

    void updateSkip() {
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

    void hideSkip() {
        skipOffer = IntroSkip.NONE;
        if (skipButton != null) skipButton.setVisibility(View.GONE);
    }

    void doSkip() {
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
    int nextEpisodeIndex() {
        int n = index + 1;
        if (showKey == null || n >= list.size()) return -1;
        return showKey.equals(IntroSkip.showKey(list.get(n).name)) ? n : -1;
    }

    /** The item before this one in the list when it's another episode of the same show, else -1. */
    int previousEpisodeIndex() {
        int n = index - 1;
        if (showKey == null || n < 0) return -1;
        return showKey.equals(IntroSkip.showKey(list.get(n).name)) ? n : -1;
    }

    /** which: 0 intro start, 1 intro end, 2 credits start, -1 clear all. */
    void saveMark(int which, long posMs) {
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
}
