package com.zaa.player;

import android.app.AlertDialog;
import android.view.View;
import android.widget.Toast;
import android.widget.ArrayAdapter;
import android.widget.ListView;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.datasource.DataSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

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
 * Player screen: playback errors and recovery: DRM, retries, backup copies, other user agents, expired links.
 * Part of {@link PlayerActivity}, split into layers to keep each file small: PlayerBase -> PlayerDataMeter -> PlayerTheatre -> PlayerRecovery -> PlayerTracks -> PlayerScreenTime -> PlayerYouTube -> PlayerControls -> PlayerEngine -> PlayerActivity.
 */
abstract class PlayerRecovery extends PlayerTheatre {

    static final int MAX_RETRIES = 3;
    final java.util.Set<String> refreshTried = new java.util.HashSet<>();
    final java.util.Set<String> upstreamTried = new java.util.HashSet<>();

    /** " · server sent a web page (HTML) (text/html)" for the log, once the first answer was looked at. */
    String sniffNote() {
        int k = firstSniff;
        if (k == StreamSniff.NOT_SEEN) return "";
        String t = firstSniffType;
        String bytes = firstSniffBytes;
        return " · server sent " + StreamSniff.name(k) + (t != null ? " (" + t + ")" : "")
                + (bytes != null && !bytes.isEmpty() ? " · first bytes " + bytes : "");
    }

    /** "It connects but nothing shows": report what the player is doing if no frame ever renders. */
    void scheduleNoVideoWatchdog() {
        cancelNoVideoWatchdog();
        final int forIndex = index;
        noVideoWatchdog = () -> {
            noVideoWatchdog = null;
            if (player == null || firstFrameSeen || forIndex != index) return;
            VideoSize s = player.getVideoSize();
            AppLog.w("play", "no picture after 10 s: state " + stateName(player.getPlaybackState())
                    + " · playing=" + player.isPlaying()
                    + " · playWhenReady=" + player.getPlayWhenReady()
                    + " · video " + formatBrief(player.getVideoFormat())
                    + " · audio " + formatBrief(player.getAudioFormat())
                    + " · frame " + s.width + "x" + s.height
                    + " · buffered " + Math.round(player.getTotalBufferedDuration() / 1000f) + "s");
        };
        handler.postDelayed(noVideoWatchdog, 10_000L);
    }

    void cancelNoVideoWatchdog() {
        if (noVideoWatchdog != null) {
            handler.removeCallbacks(noVideoWatchdog);
            noVideoWatchdog = null;
        }
    }

    static String stateName(int state) {
        switch (state) {
            case Player.STATE_IDLE: return "idle";
            case Player.STATE_BUFFERING: return "buffering";
            case Player.STATE_READY: return "ready";
            case Player.STATE_ENDED: return "ended";
            default: return "?";
        }
    }

    static boolean looksHls(String url) {
        String u = url.toLowerCase(Locale.ROOT);
        return u.contains(".m3u8") || u.contains("output=hls") || u.contains("/hls/");
    }

    boolean isKnownProtected(Channel c) {
        if (!Store.drmBlock(this)) return false; // blocking toggled off: never stop playback here
        if (MainActivity.hasLicence(c, PlaybackQueue.sourceFor(c))) return false; // licensed: play it
        if (c.drm) return true;
        StatusStore.Entry e = c.key == null ? null : StatusStore.get(this).entry(c.key);
        return e != null && e.state == StatusStore.PROTECTED && e.urlHash == c.url.hashCode();
    }

    void showDrmMessage(Channel c) {
        if (tryKeyedAlternative()) return; // a version with keys may exist in another playlist
        if (tryUpstreamKeys(c)) return;    // or the list reveals where its keys come from
        showError("🔒 \"" + c.name + "\" is encrypted (DRM)\n\n"
                + "It can only be played in the broadcaster's own app, so abah2jer can't play it.\n"
                + "This isn't a problem with your internet or the app.\n\nPress ▲/▼ or swipe to change channel");
        offerBackup("is encrypted", false); // maybe another version isn't
    }

    /**
     * DRM session manager: ClearKey answered from the playlist's own key when one is written
     * there, otherwise the usual licence-server session manager.
     */
    androidx.media3.exoplayer.drm.DrmSessionManagerProvider drmSessionManagerProvider(
            Channel c, DataSource.Factory http) {
        InlineKey inline = c.inlineKey();
        if (inline != null) {
            androidx.media3.exoplayer.drm.DrmSessionManager local =
                    new androidx.media3.exoplayer.drm.DefaultDrmSessionManager.Builder()
                            .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID,
                                    androidx.media3.exoplayer.drm.FrameworkMediaDrm.DEFAULT_PROVIDER)
                            .build(new InlineClearKeyCallback(inline));
            return item -> local;
        }
        androidx.media3.exoplayer.drm.DefaultDrmSessionManagerProvider provider =
                new androidx.media3.exoplayer.drm.DefaultDrmSessionManagerProvider();
        provider.setDrmHttpDataSourceFactory(http);
        return provider;
    }

    /** Licence settings for a channel: from the playlist line, else from the playlist's settings. */
    MediaItem.DrmConfiguration drmConfigFor(Channel c) {
        if (c.inlineKey() != null) {
            // Key written straight into the playlist: ClearKey, answered locally (no server)
            return new MediaItem.DrmConfiguration.Builder(C.CLEARKEY_UUID).build();
        }
        String server = c.licenseServer();
        String type = c.drmType;
        Map<String, String> headers = c.licenseHeaders();
        if (server == null) {
            Source s = PlaybackQueue.sourceFor(c);
            if (s == null || s.drmLicenseUrl == null || !s.drmLicenseUrl.trim().startsWith("http")) return null;
            server = s.drmLicenseUrl.trim();
            type = s.drmType;
        }
        java.util.UUID scheme = "playready".equals(type) ? C.PLAYREADY_UUID
                : "clearkey".equals(type) ? C.CLEARKEY_UUID : C.WIDEVINE_UUID;
        MediaItem.DrmConfiguration.Builder b = new MediaItem.DrmConfiguration.Builder(scheme).setLicenseUri(server);
        if (!headers.isEmpty()) b.setLicenseRequestHeaders(headers);
        return b.build();
    }

    static boolean isDrmError(PlaybackException e) {
        return e.errorCode >= 6000 && e.errorCode < 7000; // ERROR_CODE_DRM_*
    }

    static boolean isDecoderError(PlaybackException e) {
        int code = e.errorCode;
        return code == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
                || code == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED
                || code == PlaybackException.ERROR_CODE_DECODING_FAILED
                || code == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES
                || code == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED;
    }

    void handleError(PlaybackException e) {
        if (player == null) return;
        if (e.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            player.seekToDefaultPosition();
            player.prepare();
            return;
        }
        if (waitingForNetwork) return;
        if (isDrmError(e)) {
            Channel c = list.get(index);
            if (MainActivity.hasLicence(c, PlaybackQueue.sourceFor(c))) {
                if (tryKeyedAlternative()) return;   // another playlist may have fresher keys
                if (refreshSourceAndRetry(c)) return; // or the keys rotated: re-download and retry
                showError("🔒 Couldn't decrypt this channel\n" + e.getErrorCodeName()
                        + "\n\nCheck the licence details or key from your provider (playlist settings), "
                        + "or that your subscription covers this channel.\n\nPress ▲/▼ to change channel");
                return;
            }
            StatusStore.get(this).setProtected(c);
            showDrmMessage(c);
            return;
        }
        // a local link (localhost / LAN) never waits for a network: it doesn't need one
        if (isNetworkError(e) && !Hosts.isLocal(list.get(index).url) && !NetCheck.hasNetwork(this)) {
            waitForNetwork();
            return;
        }
        // #3 decoder trouble: rebuild the player with software decoders and try again
        if (isDecoderError(e) && !softwareDecoders) {
            softwareDecoders = true;
            AppLog.w("play", "switching to backup decoder");
            Toast.makeText(this, "Switching to backup video decoder…", Toast.LENGTH_SHORT).show();
            releasePlayer();
            createPlayer();
            startChannel(usingHls);
            return;
        }
        Channel c = list.get(index);
        final int sniffed = firstSniff;
        // the link has no .mpd / .ism, but the server's bytes are a DASH / Smooth Streaming manifest
        if (!triedSniffedType && forcedMime == null
                && (sniffed == StreamSniff.DASH || sniffed == StreamSniff.SMOOTH)
                && (e.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
                || e.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED)) {
            triedSniffedType = true;
            forcedMime = sniffed == StreamSniff.DASH ? MimeTypes.APPLICATION_MPD : MimeTypes.APPLICATION_SS;
            AppLog.w("play", "the link is " + StreamSniff.name(sniffed) + ": retrying as that");
            startChannel(false);
            return;
        }
        // a web page / JSON instead of the stream: usually an expired or signed link that ran out.
        // A fresh copy of the playlist may carry a new one.
        if (e.errorCode == PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE && refreshExpiredLink(c, e)) {
            return;
        }
        // still a web page or nothing: many IPTV panels only serve the players they know
        if (e.errorCode == PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE && tryOtherUserAgent(c)) {
            return;
        }
        if (!triedPlain && (usingHls || looksHls(c.url)) && !YouTube.isPlayable(c.url)
                && sniffed != StreamSniff.HLS // a real playlist that's broken won't play as a plain stream either
                && e.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED) {
            // the link says playlist but the server sent something else (often a plain video stream)
            triedPlain = true;
            asPlain = true;
            AppLog.w("play", "not a playlist (" + e.getMessage() + "): retrying as a plain stream");
            startChannel(false);
            return;
        }
        if (!triedHls && !usingHls && !TorrentLink.is(c.url) && !looksHls(c.url) && !YouTube.isPlayable(c.url)
                && e.errorCode != PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
                && e.errorCode != PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE
                // only when the answer could be HLS: not for a web page, a DASH manifest or real video
                && (sniffed == StreamSniff.NOT_SEEN || sniffed == StreamSniff.UNKNOWN
                || sniffed == StreamSniff.HLS || sniffed == StreamSniff.TEXT)) {
            triedHls = true;
            AppLog.w("play", "retrying as HLS");
            startChannel(true);
            return;
        }
        // YouTube engine: a refused (403) video gets another YouTube client, from the same spot
        if (ytNow != null && ytNow.engine != null && httpStatus(e) == 403 && engineRecoveries < 2
                && YouTube.isPlayable(c.url)) {
            engineRecoveries++;
            final String vid = ytNow.videoId;
            final long at = player != null ? player.getCurrentPosition() : 0;
            AppLog.w("play", c.name + ": YouTube refused the video (403), trying another YouTube client ("
                    + engineRecoveries + "/2)");
            showError("YouTube refused this stream, trying another way… (" + engineRecoveries + "/2)");
            final int forIndex = index;
            netExec.execute(() -> {
                try {
                    YtEngine.markRefused(vid);
                } catch (Throwable t) {
                    AppLog.w("youtube", "engine: couldn't mark the refusal: " + t.getClass().getSimpleName());
                }
                handler.post(() -> {
                    if (player == null || forIndex != index) return;
                    pendingSeekMs = at;
                    startChannel(false);
                });
            });
            return;
        }
        if (retries < MAX_RETRIES && (retryWontHelp(e) || c.isGeoBlocked())) {
            // reconnecting can't fix this: go straight to the answer
            AppLog.w("play", c.name + ": not retrying (" + e.getErrorCodeName()
                    + (httpStatus(e) > 0 ? ", HTTP " + httpStatus(e) : "") + (c.isGeoBlocked() ? ", geo-blocked" : "") + ")");
            retries = MAX_RETRIES;
        }
        if (TorrentLink.is(c.url)) {
            if (torrentFailed(e)) retries = MAX_RETRIES; // it says why itself
        } else if (inTheatre() && !hasBeenReady() && Store.autoSwitchLinks(this) && linksForCurrent().size() > 1) {
            retries = MAX_RETRIES; // this link never started and there are others: don't wait for it
        }
        if (retries < MAX_RETRIES) {
            retries++;
            AppLog.w("play", "reconnecting " + retries + "/" + MAX_RETRIES);
            showError("Reconnecting… (" + retries + "/" + MAX_RETRIES + ")");
            final boolean hls = usingHls;
            final int forIndex = index;
            handler.postDelayed(() -> {
                if (forIndex == index) startChannel(hls);
            }, 2000L * retries);
            return;
        }
        if (YouTube.isPlayable(c.url)) {
            showError("Can't play this YouTube video\n" + e.getErrorCodeName()
                    + "\n\nIf every YouTube video fails, YouTube has changed something and the app needs an update."
                    + "\n\nPress ▲/▼ or swipe to change channel");
            return;
        }
        final Channel failing = list.get(index);
        final boolean local = Hosts.isLocal(failing.url);
        showError(local ? "Checking the local stream…" : "Checking your connection…");
        final int forIndex = index;
        final int token = ++netCheckToken;
        final String codeName = e.getErrorCodeName() + failureHint(list.get(index), e);
        netExec.execute(() -> {
            final boolean online = NetCheck.hasInternet(getApplicationContext());
            // look inside the stream: encrypted channels answer normally but can't play here.
            // Local links (localhost / LAN) are checked too: they work without internet.
            final int probe = (online || local) ? StreamProbe.check(failing.url,
                    StreamHeaders.forChannel(failing, sourceUa(failing))) : StreamProbe.OFFLINE;
            handler.post(() -> {
                if (player == null || token != netCheckToken || forIndex != index) return;
                if (!online && !local) {
                    waitForNetwork();
                    return;
                }
                if (inTheatre()) {
                    AppLog.e("play", failing.name + ": this link failed (" + codeName + ")");
                    boolean keep = TorrentLink.is(failing.url) && pickedByHand;
                    if (!keep && Store.autoSwitchLinks(this) && tryAnotherCopy()) return;
                    TorrentEngine.release(this);
                    showError("Can't play this link\n" + codeName + "\n\n" + (linksForCurrent().size() > 1
                            ? "Try another: " + (isTv() ? "◀/▶" : "swipe left or right") + ", or Links in the menu."
                            : "The add-on gave no other link for it."));
                    return;
                }
                if (probe == StreamProbe.PROTECTED) {
                    if (MainActivity.hasLicence(failing, PlaybackQueue.sourceFor(failing))) {
                        if (tryKeyedAlternative()) return;
                        showError("🔒 Couldn't get a licence for this channel\n\nCheck the licence details "
                                + "from your provider, or that your subscription covers it.\n\nPress ▲/▼ to change channel");
                        return;
                    }
                    StatusStore.get(this).setProtected(failing);
                    showDrmMessage(failing);
                    return;
                }
                if (PlaybackQueue.sourceFor(list.get(index)) == null) {
                    // a link played on its own: nothing to move to Offline
                    AppLog.e("play", list.get(index).name + ": this link can't be played (" + codeName + ")");
                    showError("Can't play this link\n" + codeName
                            + "\n\nIf it's a web page or a playlist rather than a video stream, add it as a "
                            + "playlist instead (paste it into search, then Add as playlist).");
                    return;
                }
                StatusStore.get(this).setOffline(list.get(index));
                AppLog.e("play", list.get(index).name + ": marked offline ("
                        + (local ? "the local stream didn't answer" : "internet OK, channel failing") + ")");
                if (Store.autoSwitchLinks(this) && tryAnotherCopy()) return; // same channel, another link
                if (local) {
                    showError("Nothing answered here (moved to Offline)\n" + codeName
                            + "\nThis link points at this device or your local network (localhost). "
                            + "Start the local stream app or server it expects — or fix the link — then try again."
                            + "\n\nPress ▲/▼ or swipe to change channel");
                } else {
                    showError("Can't play this channel (moved to Offline)\n" + codeName
                            + "\nYour internet is working, so the problem is on the channel's side."
                            + "\n\nPress ▲/▼ or swipe to change channel");
                }
                offerBackup("isn't working", false); // #9
            });
        });
    }

    static boolean isNetworkError(PlaybackException e) {
        int code = e.errorCode;
        return code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
                || code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
                || code == PlaybackException.ERROR_CODE_IO_UNSPECIFIED
                || code == PlaybackException.ERROR_CODE_TIMEOUT;
    }

    void showError(String msg) {
        error.setText(msg);
        error.setVisibility(View.VISIBLE);
    }

    static int httpStatus(PlaybackException e) {
        for (Throwable t = e.getCause(); t != null; t = t.getCause()) {
            if (t instanceof androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
                return ((androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) t).responseCode;
            }
        }
        return 0;
    }

    /** Errors that trying again won't fix: a broken/unexpected playlist, a refused or missing stream. */
    static boolean retryWontHelp(PlaybackException e) {
        int code = e.errorCode;
        if (code == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED
                || code == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED
                || code == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
                || code == PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE) return true;
        int http = httpStatus(e);
        return http == 401 || http == 403 || http == 404 || http == 410 || http == 451;
    }

    /** Did the torrent player itself give up (too big, no video in it, nobody shares it…)? */
    static boolean torrentFailed(PlaybackException e) {
        for (Throwable t = e.getCause(); t != null; t = t.getCause()) if (t instanceof TorrentEngine.Failed) return true;
        return false;
    }

    /** Why it failed, in plain words, when we can tell. */
    static String failureHint(Channel c, PlaybackException e) {
        for (Throwable t = e.getCause(); t != null; t = t.getCause()) {
            if (t instanceof TorrentEngine.Failed) return "\n" + t.getMessage();
        }
        int http = httpStatus(e);
        if (c.isGeoBlocked() || http == 451) {
            return "\n🌐 Geo-blocked: this channel only plays in its home country.";
        }
        if (http == 403 || http == 401) {
            return "\nThe server refused (HTTP " + http + "): often a country block or an expired link.";
        }
        if (http == 404 || http == 410) return "\nThe stream isn't there any more (HTTP " + http + ").";
        if (e.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED) {
            return "\nThe server sent something that isn't a working stream (often a block page or a broken link).";
        }
        if (e.errorCode == PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE) {
            return "\nThe server sent a web page instead of video: usually an expired link, "
                    + "a login or captcha page, or a block page.";
        }
        if (e.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED) {
            return "\nThe server's answer isn't a video format this player can read.";
        }
        return "";
    }

    // =====================================================================================
    // #9 Same channel in another quality
    // =====================================================================================

    void onRebuffer() {
        long now = System.currentTimeMillis();
        rebufferTimes.add(now);
        while (!rebufferTimes.isEmpty() && now - rebufferTimes.get(0) > 60_000) rebufferTimes.remove(0);
        if (rebufferTimes.size() >= 3) offerBackup("keeps stalling", false);
    }

    void offerBackup(String reason, boolean fromMenu) {
        if (!fromMenu && backupOffered) return;
        backupOffered = true;
        if (inTheatre()) {
            if (fromMenu) showLinks();
            else Toast.makeText(this, "This link " + reason + ". Pick a smaller one: " + menuHint() + " → Links",
                    Toast.LENGTH_LONG).show();
            return;
        }
        final Channel cur = list.get(index);
        List<Channel> pool = PlaybackQueue.versionsIndex != null
                ? PlaybackQueue.versionsIndex.get(cur.baseName())
                : (PlaybackQueue.allChannels != null ? PlaybackQueue.allChannels : list);
        final List<Channel> alts = ChannelMatch.alternatives(cur, pool);
        if (alts.isEmpty()) {
            if (fromMenu) Toast.makeText(this, "No other version of this channel found", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] labels = new String[alts.size()];
        for (int i = 0; i < alts.size(); i++) {
            Channel a = alts.get(i);
            String tier = Quality.fromName(a.name);
            labels[i] = a.name + (tier != null ? "  ·  " + tier : "") + "  ·  " + a.group;
        }
        new TvDialog(this)
                .setTitle(fromMenu ? "Other versions of " + cur.name : cur.name + " " + reason + ". Try another version?")
                .setItems(labels, (d, which) -> playAlternative(alts.get(which)))
                .setNegativeButton(fromMenu ? "Close" : "Keep watching", null)
                .show();
    }

    /** Stable per-event key: hiding one stream must not hide it from other events. */
    String linkEventKey(Channel channel) {
        Channel first = originalOf(channel);
        String name = first.name == null ? "" : first.name.trim().toLowerCase(Locale.ROOT);
        return name;
    }

    /** Ordered alternatives for the current event/channel, with its original link first. */
    List<Channel> allLinksForCurrent() {
        final Channel cur = list.get(index);
        final Channel first = originalOf(cur);
        List<Channel> theatre = theatreLinks.get(first);
        if (theatre != null) return new ArrayList<>(theatre);
        final List<Channel> links = new ArrayList<>();
        links.add(first);
        for (Channel x : Dedupe.copiesOf(first, PlaybackQueue.copiesIndex, PlaybackQueue.allChannels)) {
            if (!Dedupe.urlKey(x).equals(Dedupe.urlKey(first))) links.add(x);
        }
        boolean listed = false;
        for (Channel x : links) if (Dedupe.urlKey(x).equals(Dedupe.urlKey(cur))) listed = true;
        if (!listed) links.add(cur);
        return links;
    }

    List<Channel> linksForCurrent() {
        String eventKey = linkEventKey(list.get(index));
        List<Channel> visible = new ArrayList<>();
        for (Channel x : allLinksForCurrent()) {
            if (!Store.isLinkHidden(this, eventKey, Dedupe.urlKey(x))) visible.add(x);
        }
        return visible;
    }

    void hideLink(Channel link) {
        Channel current = list.get(index);
        String eventKey = linkEventKey(current);
        String urlKey = Dedupe.urlKey(link);
        new TvDialog(this)
                .setTitle("Hide this link?")
                .setMessage("It will be removed from this event's link list and skipped during automatic failover. You can restore it later.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Hide link", (d, w) -> {
                    Store.setLinkHidden(this, eventKey, urlKey, true);
                    Toast.makeText(this, "Link hidden for this event", Toast.LENGTH_SHORT).show();
                    boolean hidingCurrent = urlKey.equals(Dedupe.urlKey(list.get(index)));
                    if (hidingCurrent) {
                        triedLinks.add(urlKey);
                        keepTried = true;
                        if (!tryAnotherCopy()) {
                            Toast.makeText(this, "No other visible links are available", Toast.LENGTH_LONG).show();
                        }
                    }
                    showLinks();
                })
                .show();
    }

    void showHiddenLinks(String eventKey, List<Channel> hidden) {
        if (hidden.isEmpty()) {
            Toast.makeText(this, "No hidden links for this event", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] labels = new String[hidden.size()];
        for (int i = 0; i < hidden.size(); i++) {
            Channel c = hidden.get(i);
            labels[i] = "Restore Link " + (i + 1) + "  ·  " + c.name;
        }
        new TvDialog(this)
                .setTitle("Hidden links · " + hidden.size())
                .setItems(labels, (d, which) -> {
                    Channel c = hidden.get(which);
                    Store.setLinkHidden(this, eventKey, Dedupe.urlKey(c), false);
                    Toast.makeText(this, "Link restored", Toast.LENGTH_SHORT).show();
                    showLinks();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    /** Manual selection preserves this event's failover history. */
    void selectLink(Channel pick, int number, int total) {
        Channel cur = list.get(index);
        Channel first = originalOf(cur);
        if (Dedupe.urlKey(pick).equals(Dedupe.urlKey(cur))) return;
        AppLog.i("play", "link " + number + " picked: " + AppLog.safe(pick.url));
        LinkAttemptHistory.preserveManualSelection(triedLinks, Dedupe.urlKey(cur), Dedupe.urlKey(pick));
        keepTried = true;
        pickedByHand = true;
        if (pick != first) originals.put(pick, first);
        else originals.remove(pick);
        list.set(index, pick);
        Toast.makeText(this, "Trying link " + number + " of " + total, Toast.LENGTH_SHORT).show();
        playNow(index);
    }

    /** Swipe left for next link, right for previous. Stops at either end; never wraps. */
    void switchLink(int direction) {
        if (list == null || list.isEmpty() || index < 0 || index >= list.size()) return;
        List<Channel> links = linksForCurrent();
        if (links.size() < 2) {
            Toast.makeText(this, "No other visible links for this channel", Toast.LENGTH_SHORT).show();
            return;
        }
        String currentKey = Dedupe.urlKey(list.get(index));
        int current = -1;
        for (int i = 0; i < links.size(); i++) {
            if (Dedupe.urlKey(links.get(i)).equals(currentKey)) { current = i; break; }
        }
        if (current < 0) return;
        int next = current + (direction >= 0 ? 1 : -1);
        if (next < 0 || next >= links.size()) {
            Toast.makeText(this, next < 0 ? "Already at the first link" : "Already at the last link",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        selectLink(links.get(next), next + 1, links.size());
    }

    /**
     * Link list: tap to play, long-press to hide. Hidden links can be restored without editing the playlist.
     */
    void showLinks() {
        if (list == null || list.isEmpty() || index < 0 || index >= list.size()) return;
        final Channel cur = list.get(index);
        final List<Channel> all = allLinksForCurrent();
        final List<Channel> links = linksForCurrent();
        final String eventKey = linkEventKey(cur);
        final List<Channel> hidden = new ArrayList<>();
        for (Channel x : all) if (Store.isLinkHidden(this, eventKey, Dedupe.urlKey(x))) hidden.add(x);

        StatusStore status = StatusStore.get(this);
        String[] labels = new String[links.size()];
        for (int i = 0; i < links.size(); i++) {
            Channel x = links.get(i);
            String state = Dedupe.urlKey(x).equals(Dedupe.urlKey(cur)) ? "Playing"
                    : status.isOffline(x) ? "Offline" : status.isOnline(x) ? "Online" : "";
            labels[i] = "Link " + (i + 1) + (state.isEmpty() ? "" : "  ·  " + state)
                    + "  ·  " + (inTheatre() ? x.group : x.name);
        }
        final boolean[] auto = {Store.autoSwitchLinks(this)};
        ListView listView = new ListView(this);
        listView.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, labels));
        AlertDialog dialog = new TvDialog(this)
                .setTitle(cur.name + " · " + links.size() + " links")
                .setView(listView)
                .setNeutralButton("Hidden (" + hidden.size() + ")", (d, w) -> showHiddenLinks(eventKey, hidden))
                .setPositiveButton(auto[0] ? "Auto-switch: on" : "Auto-switch: off", (d, w) -> {
                    Store.setAutoSwitchLinks(this, !auto[0]);
                    Toast.makeText(this, !auto[0] ? "A failing link now switches to the next one"
                            : "A failing link no longer switches by itself", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Close", null)
                .create();
        listView.setOnItemClickListener((parent, view, which, id) -> {
            Channel pick = links.get(which);
            if (!Dedupe.urlKey(pick).equals(Dedupe.urlKey(cur))) {
                dialog.dismiss();
                selectLink(pick, which + 1, links.size());
            }
        });
        listView.setOnItemLongClickListener((parent, view, which, id) -> {
            Channel pick = links.get(which);
            hideLink(pick);
            dialog.dismiss();
            return true;
        });
        dialog.show();
    }

    /** Silently switches to another link for the same channel name, if one hasn't been tried yet. */
    boolean tryAnotherCopy() {
        Channel cur = list.get(index);
        triedLinks.add(Dedupe.urlKey(cur));
        String eventKey = linkEventKey(cur);
        List<Channel> theatre = theatreLinks.get(originalOf(cur));
        for (Channel copy : theatre != null ? theatre : Dedupe.copiesOf(cur, PlaybackQueue.copiesIndex,
                PlaybackQueue.allChannels != null ? PlaybackQueue.allChannels : list)) {
            if (Store.isLinkHidden(this, eventKey, Dedupe.urlKey(copy))) continue;
            if (triedLinks.contains(Dedupe.urlKey(copy))) continue;
            triedLinks.add(Dedupe.urlKey(copy));
            Source s = PlaybackQueue.sourceFor(copy);
            AppLog.w("play", "switching to another copy" + (s != null ? " from " + s.name : "") + ": " + AppLog.safe(copy.url));
            Toast.makeText(this, "This link isn't working, trying another copy"
                    + (s != null && !s.name.isEmpty() ? " from " + s.name : "") + "…", Toast.LENGTH_SHORT).show();
            originals.put(copy, originalOf(cur));
            list.set(index, copy);
            if (TorrentLink.is(cur.url)) torrentSwitches++;
            keepTried = true;
            playNow(index);
            return true;
        }
        return false;
    }

    /**
     * The list stripped the keys but its companion file (Name/URL/Source) reveals the upstream
     * playlist the channel came from: fetch that list and take over its keys — automatically.
     */
    boolean tryUpstreamKeys(Channel c) {
        final Source s = PlaybackQueue.sourceFor(c);
        if (s == null || !upstreamTried.add(c.url)) return false;
        showError("🔒 \"" + c.name + "\" is encrypted and this list carries no keys.\n\n"
                + "Fetching keys from the upstream list…");
        netExec.execute(() -> {
            final boolean got = ChannelLoader.harvestKeys(getApplicationContext(), s, c);
            handler.post(() -> {
                if (player == null || index >= list.size() || !list.get(index).url.equals(c.url)) return;
                if (got) {
                    startChannel(usingHls);
                } else {
                    showError("🔒 \"" + c.name + "\" is encrypted (DRM)\n\n"
                            + "It can only be played in the broadcaster's own app, so abah2jer can't play it.\n"
                            + "This isn't a problem with your internet or the app.\n\n"
                            + "Press ▲/▼ or swipe to change channel");
                    offerBackup("is encrypted", false);
                }
            });
        });
        return true;
    }

    /** Silently switches to a version of this channel that has key material (another playlist). */
    boolean tryKeyedAlternative() {
        Channel cur = list.get(index);
        List<Channel> pool = PlaybackQueue.versionsIndex != null
                ? PlaybackQueue.versionsIndex.get(cur.baseName())
                : (PlaybackQueue.allChannels != null ? PlaybackQueue.allChannels : list);
        for (Channel alt : ChannelMatch.alternatives(cur, pool)) {
            if (triedLinks.contains(Dedupe.urlKey(alt))) continue;
            if (!MainActivity.hasLicence(alt, PlaybackQueue.sourceFor(alt))) continue;
            Source s = PlaybackQueue.sourceFor(alt);
            Toast.makeText(this, "Trying the version with keys"
                    + (s != null && !s.name.isEmpty() ? " from " + s.name : "") + "…",
                    Toast.LENGTH_SHORT).show();
            triedLinks.add(Dedupe.urlKey(cur));
            triedLinks.add(Dedupe.urlKey(alt));
            keepTried = true;
            originals.put(alt, originalOf(cur));
            playAlternative(alt);
            return true;
        }
        return false;
    }

    /**
     * The keys may have rotated: re-download the channel's playlist (fresh keys land in the
     * cache too), swap in the re-parsed channel and try again — once per link per session.
     */
    boolean refreshSourceAndRetry(Channel c) {
        final Source s = PlaybackQueue.sourceFor(c);
        if (s == null || !refreshTried.add(c.url)) return false;
        showError("🔒 Couldn't decrypt \"" + c.name + "\" — the keys may have changed.\n\n"
                + "Updating the playlist and retrying…");
        netExec.execute(() -> {
            Channel updated = null;
            try {
                for (Channel x : ChannelLoader.load(getApplicationContext(), s, true)) {
                    if (x.url.equals(c.url)) {
                        updated = x;
                        break;
                    }
                }
            } catch (Exception ignored) {
            }
            final Channel fresh = updated;
            handler.post(() -> {
                if (player == null || index >= list.size()) return;
                if (!list.get(index).url.equals(c.url)) return; // user moved on
                if (fresh == null) {
                    showError("🔒 Couldn't decrypt \"" + c.name + "\"\n\nCouldn't update the playlist "
                            + "to check for new keys — use Refresh in the channel list.\n\n"
                            + "Press ▲/▼ to change channel");
                    return;
                }
                originals.put(fresh, originalOf(c));
                list.set(index, fresh);
                startChannel(usingHls);
            });
        });
        return true;
    }

    /**
     * The server sent a web page instead of the stream, which usually means the link expired (signed
     * links, tokens). Loads the playlist again and plays the channel's new link. When there's no
     * newer link, carries on with the usual failure handling.
     */
    boolean refreshExpiredLink(Channel c, PlaybackException e) {
        final Source s = PlaybackQueue.sourceFor(c);
        if (s == null || !refreshTried.add(c.url)) return false;
        AppLog.w("play", c.name + ": web page instead of the stream (expired link?): reloading the playlist");
        showError("\"" + c.name + "\": the link may have expired.\n\nUpdating the playlist and retrying…");
        final String key = keyOf(c);
        netExec.execute(() -> {
            Channel updated = null;
            try {
                for (Channel x : ChannelLoader.load(getApplicationContext(), s, true)) {
                    // the link itself changes when it's renewed, so match by channel, not by link
                    String xKey = x.key != null ? x.key : Store.channelKey(s.id, x);
                    boolean same = (key != null && key.equals(xKey))
                            || (x.name.equals(c.name) && java.util.Objects.equals(x.group, c.group));
                    if (same) {
                        updated = x;
                        break;
                    }
                }
            } catch (Exception ignored) {
            }
            final Channel fresh = updated;
            handler.post(() -> {
                if (player == null || index >= list.size()) return;
                if (!list.get(index).url.equals(c.url)) return; // user moved on
                if (fresh == null || fresh.url.equals(c.url)) {
                    AppLog.w("play", c.name + ": the playlist has no newer link for it");
                    handleError(e); // the link is in refreshTried now: goes on to the usual checks
                    return;
                }
                AppLog.i("play", c.name + ": the playlist has a new link, retrying");
                originals.put(fresh, originalOf(c));
                list.set(index, fresh);
                startChannel(usingHls);
            });
        });
        return true;
    }

    /**
     * Plays the channel again with the next User-Agent from {@link StreamHeaders#FALLBACK_UAS}.
     * Only when neither the channel nor its playlist chose one: a chosen User-Agent is kept.
     */
    boolean tryOtherUserAgent(Channel c) {
        if (c.headers.containsKey(Channel.UA)) return false;
        String playlistUa = sourceUa(c);
        if (playlistUa != null && !playlistUa.trim().isEmpty()) return false;
        String usual = StreamHeaders.forChannel(c, null).get(Channel.UA);
        while (uaTry < StreamHeaders.FALLBACK_UAS.length) {
            String next = StreamHeaders.FALLBACK_UAS[uaTry++];
            if (next.equals(usual) || next.equals(uaOverride)) continue;
            uaOverride = next;
            AppLog.w("play", c.name + ": refused with this User-Agent, trying \"" + next + "\"");
            showError("The server refused the stream, trying another way… (" + uaTry + "/"
                    + StreamHeaders.FALLBACK_UAS.length + ")");
            startChannel(usingHls);
            return true;
        }
        return false;
    }

    void playAlternative(Channel alt) {
        int pos = list.indexOf(alt);
        if (pos < 0) {
            list.add(index + 1, alt);
            pos = index + 1;
        }
        playNow(pos);
    }
}
