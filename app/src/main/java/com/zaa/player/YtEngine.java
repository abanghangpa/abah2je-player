package com.zaa.player;

import android.content.Context;
import android.net.Uri;
import android.os.Build;

import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSchemeDataSource;
import androidx.media3.datasource.DataSource;
import androidx.media3.exoplayer.dash.DashMediaSource;
import androidx.media3.exoplayer.dash.DefaultDashChunkSource;
import androidx.media3.exoplayer.dash.manifest.DashManifest;
import androidx.media3.exoplayer.dash.manifest.DashManifestParser;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.exoplayer.upstream.BandwidthMeter;

import com.liskovsoft.mediaserviceinterfaces.data.MediaFormat;
import com.liskovsoft.mediaserviceinterfaces.data.MediaItemFormatInfo;
import com.liskovsoft.sharedutils.prefs.GlobalPreferences;
import com.liskovsoft.youtubeapi.service.YouTubeServiceManager;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * YouTube through the engine used by SmartTube / NewTube / MeeTube (MediaServiceCore, MIT; SABR from
 * MeeTube, GPL-3.0). It runs YouTube's own player code, so it keeps working through most YouTube
 * changes. Android 7+ only; elsewhere (and when it fails) NewPipe Extractor is used.
 * Only the bare 11-character video id is ever handed over: share-link extras like ?feature=shared
 * or ?si=… can't affect it.
 */
@androidx.annotation.OptIn(markerClass = UnstableApi.class) // Media3 APIs marked unstable, used on purpose
final class YtEngine {
    private static volatile boolean ready;
    /** What video downloads identify as with this engine (as in MeeTube; googlevideo checks it). */
    static final String MEDIA_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/116.0.0.0 Mobile Safari/537.36";

    private YtEngine() {}

    static boolean available() {
        return Build.VERSION.SDK_INT >= 24;
    }

    static synchronized void init(Context c) {
        if (ready) return;
        GlobalPreferences.instance(c.getApplicationContext());
        ready = true;
    }

    /** Asks YouTube for a video's streams (blocking; call off the main thread). */
    static MediaItemFormatInfo formatInfo(Context c, String videoId) throws IOException {
        init(c);
        MediaItemFormatInfo info = YouTubeServiceManager.instance().getMediaItemService().getFormatInfo(videoId);
        if (info == null) throw new IOException("YouTube engine: no answer");
        if (!info.containsMedia() || info.isUnplayable()) {
            String why = info.getPlayabilityReason();
            throw new IOException("YouTube engine: " + (why != null && !why.isEmpty() ? why
                    : info.isBotCheckRequired() ? "bot check required" : "not playable"));
        }
        return info;
    }

    /** Video heights on offer, highest first (for the quality picker). */
    static List<Integer> heights(MediaItemFormatInfo info) {
        List<Integer> out = new ArrayList<>();
        if (info.getAdaptiveFormats() != null) {
            for (MediaFormat f : info.getAdaptiveFormats()) {
                if (f == null || f.getMimeType() == null || !f.getMimeType().startsWith("video/")) continue;
                if (f.getHeight() > 0 && !out.contains(f.getHeight())) out.add(f.getHeight());
            }
        }
        Collections.sort(out, Collections.reverseOrder());
        return out;
    }

    /**
     * The best way to play this answer: live → YouTube's HLS (or DASH) address; videos → a DASH
     * manifest built from the formats; SABR-only answers → SABR; last resort → a single file.
     * Quality is left to the player's track selection (so the quality cap and picker apply).
     */
    static MediaSource mediaSource(Context c, MediaItemFormatInfo info, DataSource.Factory http) throws IOException {
        BandwidthMeter meter = androidx.media3.exoplayer.upstream.DefaultBandwidthMeter.getSingletonInstance(c);
        if (info.isLive()) {
            if (info.containsHlsUrl()) {
                return new HlsMediaSource.Factory(http).setAllowChunklessPreparation(true)
                        .createMediaSource(MediaItem.fromUri(info.getHlsManifestUrl()));
            }
            if (info.containsDashUrl()) {
                return new DashMediaSource.Factory(new DefaultDashChunkSource.Factory(http), http)
                        .createMediaSource(new MediaItem.Builder().setUri(info.getDashManifestUrl())
                                .setMimeType(MimeTypes.APPLICATION_MPD).build());
            }
        }
        if (info.containsDashFormats()) {
            MediaSource dash = fromGeneratedMpd(info, http);
            if (dash != null) return dash;
        }
        if (SabrFormatAdapter.eligible(info)) {
            AppLog.i("youtube", "engine: SABR stream");
            return new com.newtube.sabr.SabrMediaSource(SabrFormatAdapter.adapt(info), http, meter);
        }
        if (!info.isLive() && info.containsHlsUrl()) {
            return new HlsMediaSource.Factory(http).createMediaSource(MediaItem.fromUri(info.getHlsManifestUrl()));
        }
        if (info.containsUrlFormats()) {
            List<String> urls = info.createUrlList();
            if (urls != null && !urls.isEmpty()) {
                return new ProgressiveMediaSource.Factory(http).createMediaSource(MediaItem.fromUri(urls.get(0)));
            }
        }
        throw new IOException("YouTube engine: no stream this player can use");
    }

    private static final Uri GENERATED = Uri.parse("https://youtube.com/generated.mpd");

    /** DASH from the manifest the engine writes for the formats (live media goes through a data: URI). */
    private static MediaSource fromGeneratedMpd(MediaItemFormatInfo info, DataSource.Factory http) throws IOException {
        byte[] mpd;
        try (InputStream in = info.createMpdStream()) {
            if (in == null) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            mpd = out.toByteArray();
        }
        DashManifest manifest = new DashManifestParser().parse(GENERATED, new java.io.ByteArrayInputStream(mpd));
        if (!manifest.dynamic) {
            return new DashMediaSource.Factory(new DefaultDashChunkSource.Factory(http), null)
                    .createMediaSource(manifest, new MediaItem.Builder().setUri(GENERATED)
                            .setMimeType(MimeTypes.APPLICATION_MPD).build());
        }
        // a dynamic (live-style) manifest can't be handed over ready-made: let Media3 load it itself
        Uri dataUri = Uri.parse("data:" + MimeTypes.APPLICATION_MPD + ";base64,"
                + android.util.Base64.encodeToString(mpd, android.util.Base64.NO_WRAP));
        return new DashMediaSource.Factory(new DefaultDashChunkSource.Factory(http), DataSchemeDataSource::new)
                .createMediaSource(new MediaItem.Builder().setUri(dataUri).setMimeType(MimeTypes.APPLICATION_MPD).build());
    }

    /** The answer for {@link YouTube.Resolved}: title, channel, live and qualities. */
    static void fill(YouTube.Resolved r, MediaItemFormatInfo info) {
        r.engine = info;
        r.videoId = info.getVideoId();
        r.title = info.getTitle();
        r.uploader = info.getAuthor();
        r.live = info.isLive();
        try {
            r.durationSec = Long.parseLong(info.getLengthSeconds());
        } catch (RuntimeException ignored) {
        }
        r.heights = heights(info);
        r.quality = r.live ? "Live" : "Auto";
    }
}
