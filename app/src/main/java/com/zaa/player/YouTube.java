package com.zaa.player;

import android.net.Uri;

import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.TransferListener;
import androidx.media3.exoplayer.dash.DashMediaSource;
import androidx.media3.exoplayer.dash.DefaultDashChunkSource;
import androidx.media3.exoplayer.dash.manifest.DashManifest;
import androidx.media3.exoplayer.dash.manifest.DashManifestParser;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.MergingMediaSource;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;

import org.schabi.newpipe.extractor.Image;
import org.schabi.newpipe.extractor.InfoItem;
import org.schabi.newpipe.extractor.ListExtractor;
import org.schabi.newpipe.extractor.NewPipe;
import org.schabi.newpipe.extractor.Page;
import org.schabi.newpipe.extractor.ServiceList;
import org.schabi.newpipe.extractor.StreamingService;
import org.schabi.newpipe.extractor.channel.ChannelInfo;
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabInfo;
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabs;
import org.schabi.newpipe.extractor.linkhandler.ListLinkHandler;
import org.schabi.newpipe.extractor.localization.ContentCountry;
import org.schabi.newpipe.extractor.localization.Localization;
import org.schabi.newpipe.extractor.playlist.PlaylistInfo;
import org.schabi.newpipe.extractor.services.youtube.dashmanifestcreators.YoutubeOtfDashManifestCreator;
import org.schabi.newpipe.extractor.services.youtube.dashmanifestcreators.YoutubeProgressiveDashManifestCreator;
import org.schabi.newpipe.extractor.stream.AudioStream;
import org.schabi.newpipe.extractor.stream.AudioTrackType;
import org.schabi.newpipe.extractor.stream.DeliveryMethod;
import org.schabi.newpipe.extractor.stream.Stream;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.extractor.stream.StreamInfoItem;
import org.schabi.newpipe.extractor.stream.StreamType;
import org.schabi.newpipe.extractor.stream.VideoStream;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Plays YouTube videos, live channels and Shorts in the app's own player, through NewPipe
 * Extractor (no Google libraries, no YouTube API key). YouTube changes often: when playback breaks,
 * the fix is usually a newer NewPipe Extractor version in app/build.gradle.kts.
 */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class) // Media3 APIs marked unstable, used on purpose
public final class YouTube {

    private static boolean initialised;
    private static final Pattern VIDEO_ID = Pattern.compile(
            "(?:v=|/shorts/|/live/|/embed/|youtu\\.be/|/v/)([A-Za-z0-9_-]{11})");

    private YouTube() {}

    /** One resolved video: what to play plus what to show. */
    public static final class Resolved {
        public String videoId, title, uploader;
        public boolean live;
        public long durationSec;
        /** Live: HLS (preferred) or DASH address. */
        public String liveUrl;
        public boolean liveIsDash;
        public VideoStream video;   // video only (with audio) or muxed when audio is null
        public AudioStream audio;
        public String quality = "";
        /** Heights this video offers (highest first), for the in-player quality picker. */
        public List<Integer> heights = new ArrayList<>();
        /** Set when the YouTube engine (Android 7+) answered; then quality is chosen while playing. */
        public com.liskovsoft.mediaserviceinterfaces.data.MediaItemFormatInfo engine;
    }

    /** The same video without share-link extras ("?feature=shared", "?si=…", "&pp=…"). */
    public static String canonical(String url) {
        String id = videoId(url);
        return id == null ? url : "https://www.youtube.com/watch?v=" + id;
    }

    /**
     * Resolves a video or live link: the YouTube engine first (Android 7+), NewPipe Extractor if that
     * fails or on older Android. Only the bare video id / a clean address is used either way.
     */
    public static Resolved resolveAny(android.content.Context c, String url, int maxHeight) throws Exception {
        String id = videoId(url);
        if (id == null && isChannelLive(url)) {
            try {
                id = videoId(currentLive(url)); // a channel's /live address: its current live video
            } catch (Exception ignored) {
            }
        }
        Exception engineFailure = null;
        if (id != null && YtEngine.available()) {
            try {
                long t0 = System.currentTimeMillis();
                Resolved r = new Resolved();
                YtEngine.fill(r, YtEngine.formatInfo(c, id));
                AppLog.i("youtube", "engine answered in " + (System.currentTimeMillis() - t0) + " ms"
                        + (r.live ? " (live)" : ""));
                return r;
            } catch (Throwable e) { // also a missing library method (Error): never crash, use the backup
                engineFailure = e instanceof Exception ? (Exception) e : new Exception(e);
                AppLog.w("youtube", "engine couldn't play " + id + " (" + e.getClass().getSimpleName() + ": "
                        + e.getMessage() + "); trying NewPipe");
            }
        }
        try {
            return resolve(id != null ? "https://www.youtube.com/watch?v=" + id : url, maxHeight);
        } catch (Exception e) {
            if (engineFailure != null) AppLog.w("youtube", "NewPipe couldn't either: " + e.getMessage());
            throw e;
        }
    }

    static synchronized void init() {
        if (initialised) return;
        Locale l = Locale.getDefault();
        NewPipe.init(YtDownloader.get(), Localization.fromLocale(l),
                new ContentCountry(l.getCountry().isEmpty() ? "US" : l.getCountry()));
        initialised = true;
    }

    private static String host(String url) {
        try {
            String h = Uri.parse(url.trim()).getHost();
            return h == null ? "" : h.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return "";
        }
    }

    /** Any youtube.com / youtu.be address. */
    public static boolean isYouTube(String url) {
        if (url == null) return false;
        String h = host(url);
        return h.equals("youtu.be") || h.equals("youtube.com") || h.endsWith(".youtube.com")
                || h.equals("youtube-nocookie.com") || h.endsWith(".youtube-nocookie.com");
    }

    /** A YouTube address the player can play: a video, Short, live video, or a channel's /live page. */
    public static boolean isPlayable(String url) {
        if (!isYouTube(url)) return false;
        return videoId(url) != null || isChannelLive(url);
    }

    /** "…/@name/live", "…/channel/UC…/live", "…/c/name/live". */
    static boolean isChannelLive(String url) {
        String p = Uri.parse(url.trim()).getPath();
        if (p == null) return false;
        p = p.toLowerCase(Locale.ROOT);
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p.endsWith("/live") && (p.startsWith("/@") || p.startsWith("/channel/")
                || p.startsWith("/c/") || p.startsWith("/user/"));
    }

    /** The 11-character video id, or null. */
    public static String videoId(String url) {
        if (url == null || !isYouTube(url)) return null;
        Matcher m = VIDEO_ID.matcher(url);
        return m.find() ? m.group(1) : null;
    }

    /** A playlist or channel address (for adding as a playlist), not a single video. */
    public static boolean isList(String url) {
        if (!isYouTube(url) || isChannelLive(url)) return false;
        try {
            StreamingService yt = ServiceList.YouTube;
            if (yt.getPlaylistLHFactory().acceptUrl(url)) return true;
            return videoId(url) == null && yt.getChannelLHFactory().acceptUrl(url);
        } catch (Exception e) {
            return false;
        }
    }

    // ---------------------------------------------------------------------------------------
    // Resolving (background thread: network)
    // ---------------------------------------------------------------------------------------

    /** The links in a playlist's address field, one per line ("https://" added where missing). */
    public static List<String> links(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) return out;
        for (String line : text.split("[\\r\\n]+")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            if (!t.contains("://")) t = "https://" + t;
            if (!out.contains(t)) out.add(t);
        }
        return out;
    }

    /** True when every line is a YouTube link: such a playlist is the one "YouTube" folder. */
    public static boolean isYouTubeLinks(String text) {
        List<String> l = links(text);
        if (l.isEmpty()) return false;
        for (String u : l) if (!isYouTube(u)) return false;
        return true;
    }

    /** Error text for a live stream that has ended and whose replay isn't ready yet. */
    public static final String JUST_ENDED = "live stream just ended, replay not ready";

    /** Who made a video and what it's called, for naming playlists and rows. */
    public static final class Meta {
        public String channel, title;
        public boolean live;
    }

    /** One look-up of a single video or live link: channel name, title, live or not. */
    public static Meta meta(String url) throws Exception {
        init();
        String target = url;
        if (videoId(url) == null && isChannelLive(url)) target = currentLive(url);
        StreamInfo info = StreamInfo.getInfo(ServiceList.YouTube, target);
        Meta m = new Meta();
        m.channel = info.getUploaderName();
        m.title = info.getName();
        StreamType t = info.getStreamType();
        m.live = t == StreamType.LIVE_STREAM || t == StreamType.AUDIO_LIVE_STREAM
                || url.contains("/live/") || isChannelLive(url);
        return m;
    }

    public static Resolved resolve(String url, int maxHeight) throws Exception {
        init();
        String target = url;
        if (videoId(url) == null && isChannelLive(url)) target = currentLive(url);
        StreamInfo info = StreamInfo.getInfo(ServiceList.YouTube, target);
        Resolved r = new Resolved();
        r.videoId = info.getId();
        r.title = info.getName();
        r.uploader = info.getUploaderName();
        r.durationSec = info.getDuration();
        StreamType type = info.getStreamType();
        r.live = type == StreamType.LIVE_STREAM || type == StreamType.AUDIO_LIVE_STREAM;
        if (r.live) {
            if (info.getHlsUrl() != null && !info.getHlsUrl().isEmpty()) {
                r.liveUrl = info.getHlsUrl();
            } else if (info.getDashMpdUrl() != null && !info.getDashMpdUrl().isEmpty()) {
                r.liveUrl = info.getDashMpdUrl();
                r.liveIsDash = true;
            } else {
                throw new IOException("YouTube gave no stream for this live video");
            }
            r.quality = "Live";
            return r;
        }
        for (VideoStream v : info.getVideoOnlyStreams()) if (v.getHeight() > 0 && !r.heights.contains(v.getHeight())) r.heights.add(v.getHeight());
        for (VideoStream v : info.getVideoStreams()) if (v.getHeight() > 0 && !r.heights.contains(v.getHeight())) r.heights.add(v.getHeight());
        Collections.sort(r.heights, Collections.reverseOrder());
        r.video = pickVideo(info.getVideoOnlyStreams(), maxHeight);
        if (r.video != null) {
            r.audio = pickAudio(info.getAudioStreams());
            if (r.audio == null) r.video = null;
        }
        if (r.video == null) { // no separate audio/video: a muxed stream (usually 360p)
            r.video = pickVideo(info.getVideoStreams(), maxHeight);
            r.audio = null;
        }
        if (r.video == null) {
            r.audio = pickAudio(info.getAudioStreams());
            if (r.audio == null) {
                // a live stream that has just ended has nothing to play until YouTube finishes the replay
                if (type == StreamType.POST_LIVE_STREAM || type == StreamType.POST_LIVE_AUDIO_STREAM
                        || url.contains("/live/")) {
                    throw new IOException(JUST_ENDED);
                }
                throw new IOException("YouTube gave no playable stream for this video");
            }
            r.quality = "Audio only";
        } else {
            r.quality = r.video.getHeight() > 0 ? r.video.getHeight() + "p" : r.video.getResolution();
        }
        return r;
    }

    /** The video currently live on a channel's /live page. */
    private static String currentLive(String url) throws Exception {
        String channel = url.trim();
        int q = channel.indexOf('?');
        if (q > 0) channel = channel.substring(0, q);
        while (channel.endsWith("/")) channel = channel.substring(0, channel.length() - 1);
        channel = channel.substring(0, channel.length() - "/live".length());
        ChannelInfo ci = ChannelInfo.getInfo(ServiceList.YouTube, channel);
        for (ListLinkHandler tab : ci.getTabs()) {
            if (!tab.getContentFilters().contains(ChannelTabs.LIVESTREAMS)) continue;
            ChannelTabInfo ti = ChannelTabInfo.getInfo(ServiceList.YouTube, tab);
            for (InfoItem it : ti.getRelatedItems()) {
                if (it instanceof StreamInfoItem
                        && ((StreamInfoItem) it).getStreamType() == StreamType.LIVE_STREAM) {
                    return it.getUrl();
                }
            }
        }
        throw new IOException("This channel isn't live right now");
    }

    private static boolean playable(Stream s) {
        DeliveryMethod d = s.getDeliveryMethod();
        return s.isUrl() && (d == DeliveryMethod.PROGRESSIVE_HTTP || d == DeliveryMethod.DASH
                || d == DeliveryMethod.HLS);
    }

    /** Best stream within the height cap: H.264 first (plays on every box), then VP9, then AV1. */
    private static VideoStream pickVideo(List<VideoStream> list, int maxHeight) {
        VideoStream best = null;
        int bestScore = Integer.MIN_VALUE;
        if (list == null) return null;
        for (VideoStream v : list) {
            if (!playable(v)) continue;
            int h = v.getHeight();
            if (h <= 0) continue;
            int score;
            if (h <= maxHeight) score = h * 10;
            else score = -h; // over the cap: only if nothing fits, then the smallest
            String codec = v.getCodec() == null ? "" : v.getCodec().toLowerCase(Locale.ROOT);
            if (codec.startsWith("avc")) score += 3;
            else if (codec.startsWith("vp9") || codec.startsWith("vp09")) score += 2;
            else if (codec.startsWith("av01")) score += 0;
            else score += 1;
            if (score > bestScore) {
                bestScore = score;
                best = v;
            }
        }
        return best;
    }

    /** Original-language track, AAC (m4a) preferred, highest bitrate. */
    private static AudioStream pickAudio(List<AudioStream> list) {
        AudioStream best = null;
        long bestScore = Long.MIN_VALUE;
        if (list == null) return null;
        for (AudioStream a : list) {
            if (!playable(a)) continue;
            long score = Math.max(a.getAverageBitrate(), a.getBitrate());
            AudioTrackType t = a.getAudioTrackType();
            if (t == null || t == AudioTrackType.ORIGINAL) score += 1_000_000;
            if (a.getFormat() != null && "audio/mp4".equals(a.getFormat().getMimeType())) score += 500_000;
            if (score > bestScore) {
                bestScore = score;
                best = a;
            }
        }
        return best;
    }

    // ---------------------------------------------------------------------------------------
    // Media sources (main thread)
    // ---------------------------------------------------------------------------------------

    public static MediaSource mediaSource(Resolved r, DataSource.Factory liveData, TransferListener meter,
                                          long liveOffsetMs) throws Exception {
        return mediaSource(null, r, liveData, meter, liveOffsetMs);
    }

    public static MediaSource mediaSource(android.content.Context c, Resolved r, DataSource.Factory liveData,
                                          TransferListener meter, long liveOffsetMs) throws Exception {
        if (r.engine != null && c != null) return YtEngine.mediaSource(c, r.engine, liveData);
        if (r.live) {
            MediaItem.Builder item = new MediaItem.Builder().setUri(r.liveUrl)
                    .setMimeType(r.liveIsDash ? MimeTypes.APPLICATION_MPD : MimeTypes.APPLICATION_M3U8);
            if (liveOffsetMs > 0) {
                item.setLiveConfiguration(new MediaItem.LiveConfiguration.Builder()
                        .setTargetOffsetMs(liveOffsetMs).build());
            }
            if (r.liveIsDash) {
                return new DashMediaSource.Factory(new DefaultDashChunkSource.Factory(liveData), liveData)
                        .createMediaSource(item.build());
            }
            return new HlsMediaSource.Factory(liveData).setAllowChunklessPreparation(true)
                    .createMediaSource(item.build());
        }
        List<MediaSource> parts = new ArrayList<>();
        if (r.video != null) parts.add(streamSource(r, r.video, meter));
        if (r.audio != null) parts.add(streamSource(r, r.audio, meter));
        if (parts.size() == 1) return parts.get(0);
        return new MergingMediaSource(true, parts.toArray(new MediaSource[0]));
    }

    private static MediaSource streamSource(Resolved r, Stream s, TransferListener meter) throws Exception {
        boolean separate = s instanceof AudioStream || (s instanceof VideoStream && ((VideoStream) s).isVideoOnly());
        String url = s.getContent();
        if (s.getDeliveryMethod() == DeliveryMethod.HLS) {
            return new HlsMediaSource.Factory(ytData(false, false, meter))
                    .createMediaSource(MediaItem.fromUri(url));
        }
        if (s.getDeliveryMethod() == DeliveryMethod.DASH && s.getItagItem() != null) {
            String mpd = YoutubeOtfDashManifestCreator.fromOtfStreamingUrl(url, s.getItagItem(), r.durationSec);
            return dash(mpd, url, ytData(true, true, meter));
        }
        if (separate && s.getItagItem() != null) {
            try {
                String mpd = YoutubeProgressiveDashManifestCreator.fromProgressiveStreamingUrl(
                        url, s.getItagItem(), r.durationSec);
                return dash(mpd, url, ytData(true, true, meter));
            } catch (Exception e) {
                AppLog.w("youtube", "manifest for one stream failed, playing it directly: " + e.getMessage());
            }
        }
        return new ProgressiveMediaSource.Factory(ytData(false, true, meter))
                .createMediaSource(MediaItem.fromUri(url));
    }

    private static MediaSource dash(String mpd, String url, DataSource.Factory data) throws IOException {
        DashManifest manifest = new DashManifestParser().parse(Uri.parse(url),
                new ByteArrayInputStream(mpd.getBytes(StandardCharsets.UTF_8)));
        return new DashMediaSource.Factory(new DefaultDashChunkSource.Factory(data), data)
                .createMediaSource(manifest, MediaItem.fromUri(url));
    }

    private static DataSource.Factory ytData(boolean rangeParam, boolean rnParam, TransferListener meter) {
        return new YoutubeHttpDataSource.Factory()
                .setRangeParameterEnabled(rangeParam)
                .setRnParameterEnabled(rnParam)
                .setTransferListener(meter);
    }

    // ---------------------------------------------------------------------------------------
    // Playlists and channels as playlists (background thread)
    // ---------------------------------------------------------------------------------------

    /** Videos of a YouTube playlist or channel (Videos tab, then Live), as channel rows. */
    public static List<Channel> loadList(String url, int maxItems) throws Exception {
        init();
        StreamingService yt = ServiceList.YouTube;
        List<Channel> out = new ArrayList<>();
        if (yt.getPlaylistLHFactory().acceptUrl(url)) {
            PlaylistInfo pi = PlaylistInfo.getInfo(yt, url);
            String group = pi.getName() == null || pi.getName().isEmpty() ? "YouTube" : pi.getName();
            addItems(out, new ArrayList<>(pi.getRelatedItems()), group, maxItems);
            Page next = pi.getNextPage();
            while (out.size() < maxItems && Page.isValid(next)) {
                ListExtractor.InfoItemsPage<StreamInfoItem> more = PlaylistInfo.getMoreItems(yt, url, next);
                addItems(out, new ArrayList<>(more.getItems()), group, maxItems);
                next = more.getNextPage();
            }
            return out;
        }
        ChannelInfo ci = ChannelInfo.getInfo(yt, url);
        String channelName = ci.getName() == null || ci.getName().isEmpty() ? "YouTube" : ci.getName();
        for (String want : new String[]{ChannelTabs.LIVESTREAMS, ChannelTabs.VIDEOS}) {
            for (ListLinkHandler tab : ci.getTabs()) {
                if (!tab.getContentFilters().contains(want)) continue;
                ChannelTabInfo ti = ChannelTabInfo.getInfo(yt, tab);
                String group = channelName + (ChannelTabs.LIVESTREAMS.equals(want) ? " · Live" : " · Videos");
                List<InfoItem> items = new ArrayList<>(ti.getRelatedItems());
                if (ChannelTabs.LIVESTREAMS.equals(want)) {
                    // only what's live now: past streams are just videos
                    List<InfoItem> liveNow = new ArrayList<>();
                    for (InfoItem it : items) {
                        if (it instanceof StreamInfoItem
                                && ((StreamInfoItem) it).getStreamType() == StreamType.LIVE_STREAM) liveNow.add(it);
                    }
                    items = liveNow;
                }
                addItems(out, items, group, maxItems);
                Page next = ti.getNextPage();
                while (ChannelTabs.VIDEOS.equals(want) && out.size() < maxItems && Page.isValid(next)) {
                    ListExtractor.InfoItemsPage<InfoItem> more = ChannelTabInfo.getMoreItems(yt, tab, next);
                    addItems(out, new ArrayList<>(more.getItems()), group, maxItems);
                    next = more.getNextPage();
                }
            }
        }
        if (out.isEmpty()) throw new IOException("No videos found on this YouTube channel");
        return out;
    }

    private static void addItems(List<Channel> out, List<? extends InfoItem> items, String group, int max) {
        for (InfoItem it : items) {
            if (out.size() >= max) return;
            if (!(it instanceof StreamInfoItem)) continue;
            out.add(new Channel(it.getName(), it.getUrl(), group, bestImage(it.getThumbnails()), null,
                    Collections.<String, String>emptyMap()));
        }
    }

    private static String bestImage(List<Image> images) {
        if (images == null || images.isEmpty()) return null;
        Image best = null;
        for (Image i : images) {
            // a mid-size picture: big enough for TV rows, small enough to load fast
            if (best == null || Math.abs(i.getHeight() - 180) < Math.abs(best.getHeight() - 180)) best = i;
        }
        return best.getUrl();
    }
}
