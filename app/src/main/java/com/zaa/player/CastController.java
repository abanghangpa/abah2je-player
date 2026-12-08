package com.zaa.player;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Casting to a TV (Google Cast or DLNA). The phone stays the source: it fetches the stream with the
 * channel's headers, keys or YouTube engine and relays it on the Wi-Fi (StreamRelay), so the TV
 * gets a plain stream. Remembers the TV while casting, so a new channel goes there too.
 */
final class CastController {
    private CastController() {}

    /** A TV that can be cast to. play/pause/resume/stop/state block: call them off the main thread. */
    interface TvTarget {
        String name();

        String kind();

        String id();

        void play(CastMedia m) throws IOException;

        void pause() throws IOException;

        void resume() throws IOException;

        void stop() throws IOException;

        String state() throws IOException;

        void seek(long ms) throws IOException;

        /** {position, duration} in ms (duration -1 for live / unknown), or null. */
        long[] position() throws IOException;
    }

    interface Found {
        void found(TvTarget tv);
    }

    interface Done {
        void done(String error); // null: worked
    }

    /** What a TV is asked to play: a relay address on the phone. */
    static final class CastMedia {
        String url, mime, title;
        boolean live;
    }

    /** Shown when a channel can't leave the phone. */
    static final class CantCast extends IOException {
        CantCast(String why) {
            super(why);
        }
    }

    private static final ExecutorService WORK = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "cast");
        t.setDaemon(true);
        return t;
    });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final OkHttpClient PROBE = new OkHttpClient.Builder().dns(WorkerDns.get())
            .connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build();

    private static volatile TvTarget current;
    private static volatile String nowTitle;
    private static volatile String nowUrl;
    private static volatile boolean paused;

    static TvTarget current() {
        return current;
    }

    static boolean isCasting() {
        return current != null;
    }

    static String nowTitle() {
        return nowTitle;
    }

    /** Is the TV already playing this channel? (Coming back to the player shouldn't re-send it.) */
    static boolean isPlaying(Channel c) {
        return current != null && c != null && c.url.equals(nowUrl);
    }

    static boolean isPaused() {
        return paused;
    }

    /** Sends a channel to a TV (remembered for the next channel). done runs on the main thread. */
    static void cast(Context c, TvTarget tv, Channel ch, Source src, Done done) {
        final Context app = c.getApplicationContext();
        WORK.execute(() -> {
            String err = null;
            try {
                CastMedia m = prepare(app, ch, src);
                AppLog.i("cast", "sending " + ch.name + " to " + tv.name() + " (" + tv.kind() + ", " + m.mime + ")");
                tv.play(m);
                current = tv;
                nowTitle = ch.name;
                nowUrl = ch.url;
                paused = false;
                MAIN.post(() -> RelayService.start(app, tv.name()));
            } catch (CantCast e) {
                err = e.getMessage();
            } catch (Throwable e) {
                err = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                AppLog.w("cast", "couldn't cast " + ch.name + " to " + tv.name() + ": " + err);
            }
            final String fErr = err;
            MAIN.post(() -> done.done(fErr));
        });
    }

    static void setPaused(boolean pause, Done done) {
        final TvTarget tv = current;
        if (tv == null) return;
        WORK.execute(() -> {
            String err = null;
            try {
                if (pause) tv.pause();
                else tv.resume();
                paused = pause;
            } catch (Throwable e) {
                err = e.getMessage();
            }
            final String fErr = err;
            MAIN.post(() -> done.done(fErr));
        });
    }

    /** Jumps to a spot on the TV (ms). */
    static void seek(long ms, Done done) {
        final TvTarget tv = current;
        if (tv == null) return;
        WORK.execute(() -> {
            String err = null;
            try {
                tv.seek(Math.max(0, ms));
            } catch (Throwable e) {
                err = e.getMessage();
            }
            final String fErr = err;
            MAIN.post(() -> done.done(fErr));
        });
    }

    interface Position {
        void at(long[] posAndDuration); // null: unknown
    }

    /** Where the TV is (main-thread callback). */
    static void position(Position out) {
        final TvTarget tv = current;
        if (tv == null) return;
        new Thread(() -> {
            long[] p = null;
            try {
                p = tv.position();
            } catch (Throwable ignored) {
            }
            final long[] fp = p;
            MAIN.post(() -> out.at(fp));
        }, "cast-position").start();
    }

    /** Stops the TV and the relay; the phone can play again. */
    static void stop(Context c) {
        final TvTarget tv = current;
        current = null;
        nowTitle = null;
        nowUrl = null;
        paused = false;
        final Context app = c.getApplicationContext();
        WORK.execute(() -> {
            if (tv != null) {
                try {
                    tv.stop();
                } catch (Throwable ignored) {
                }
            }
            StreamRelay.get().stop();
        });
        RelayService.stop(app);
    }

    /** Finds TVs of both kinds; returns something to run to stop looking. found runs on the main thread. */
    static Runnable discover(Context c, Found found) {
        final Context app = c.getApplicationContext();
        final java.util.concurrent.atomic.AtomicBoolean stopped = new java.util.concurrent.atomic.AtomicBoolean();
        Runnable stopCast = GoogleCastTv.discover(app, tv -> {
            if (!stopped.get()) found.found(tv);
        });
        Thread dlna = new Thread(() -> DlnaTv.discover(app, 8000, tv -> MAIN.post(() -> {
            if (!stopped.get()) found.found(tv);
        })), "dlna-search");
        dlna.setDaemon(true);
        dlna.start();
        return () -> {
            stopped.set(true);
            stopCast.run();
        };
    }

    // ---------- what to send ----------

    static CastMedia prepare(Context c, Channel ch, Source src) throws IOException {
        if (ch.drm || ch.licenseServer() != null || ch.inlineKey() != null) {
            throw new CantCast("🔒 " + ch.name + " is DRM-protected, so it can only play on this phone "
                    + "(or on abah2jer installed on the TV).");
        }
        CastMedia m = new CastMedia();
        m.title = ch.name;
        String target;
        Map<String, String> headers;
        String hlsKey = null;
        if (YouTube.isPlayable(ch.url)) {
            YouTube.Resolved r;
            try {
                r = YouTube.resolveAny(c, ch.url, 720);
            } catch (Exception e) {
                throw new CantCast("▶ Couldn't load this YouTube video: " + e.getMessage());
            }
            headers = new HashMap<>();
            m.live = r.live;
            m.title = r.title != null && !r.title.isEmpty() ? r.title : ch.name;
            target = youTubeTarget(r, headers);
        } else {
            headers = StreamHeaders.forChannel(ch, src != null ? src.userAgent : null);
            hlsKey = ch.hlsKey;
            target = ch.url;
            m.live = true; // IPTV channels; films in a VOD list still play, just without seeking
        }
        String kind = probe(target, headers);
        m.mime = kind;
        // files (films, YouTube videos) can be dragged through on the TV; live channels can't
        if (kind.equals("video/mp4") || kind.equals("video/x-matroska")) m.live = false;
        String base = StreamRelay.get().open(headers, hlsKey);
        m.url = CastProtocol.relayUrl(base, target);
        return m;
    }

    /** A TV-friendly form of a YouTube video: live HLS, else a single file with sound (up to 720p). */
    private static String youTubeTarget(YouTube.Resolved r, Map<String, String> headers) throws CantCast {
        if (r.engine != null) {
            headers.put(Channel.UA, YtEngine.MEDIA_USER_AGENT);
            com.liskovsoft.mediaserviceinterfaces.data.MediaItemFormatInfo info = r.engine;
            if (r.live && info.containsHlsUrl()) return info.getHlsManifestUrl();
            if (info.containsUrlFormats()) {
                List<String> urls = info.createUrlList();
                if (urls != null && !urls.isEmpty()) return urls.get(0);
            }
            if (info.containsHlsUrl()) return info.getHlsManifestUrl();
            if (info.containsDashUrl()) return info.getDashManifestUrl();
            throw new CantCast("▶ This YouTube video only comes in a format TVs can't take from a phone. "
                    + "Open it in the TV's own YouTube app instead.");
        }
        headers.put(Channel.UA, YtDownloader.USER_AGENT);
        if (r.live && r.liveUrl != null) return r.liveUrl;
        if (r.video != null && r.audio == null) return r.video.getContent(); // a file with sound
        throw new CantCast("▶ This YouTube video only comes in a format TVs can't take from a phone. "
                + "Open it in the TV's own YouTube app instead.");
    }

    /** What the stream is, from its first bytes (links often have no telling extension). */
    static String probe(String url, Map<String, String> headers) {
        String lower = url.toLowerCase(Locale.ROOT);
        Request.Builder rb = new Request.Builder().url(url);
        for (Map.Entry<String, String> e : headers.entrySet()) rb.header(e.getKey(), e.getValue());
        try (Response resp = PROBE.newCall(rb.build()).execute()) {
            if (resp.body() != null) {
                String type = resp.header("Content-Type", "");
                byte[] head = new byte[16];
                int n = 0, r;
                InputStream in = resp.body().byteStream();
                while (n < head.length && (r = in.read(head, n, head.length - n)) > 0) n += r;
                String start = new String(head, 0, n, StandardCharsets.ISO_8859_1).replace("ï»¿", "");
                if (start.startsWith("#EXTM3U")) return "application/x-mpegURL";
                if (start.startsWith("<?xml") || start.startsWith("<MPD")) return "application/dash+xml";
                if (n > 0 && (head[0] & 0xff) == 0x47) return "video/mp2t";
                if (n >= 8 && start.substring(4, 8).equals("ftyp")) return "video/mp4";
                if (type != null && type.startsWith("video/")) return type.split(";")[0];
            }
        } catch (Exception e) {
            AppLog.w("cast", "couldn't look at the stream first: " + e.getClass().getSimpleName());
        }
        if (lower.contains(".m3u8")) return "application/x-mpegURL";
        if (lower.contains(".mpd")) return "application/dash+xml";
        if (lower.contains(".mp4")) return "video/mp4";
        if (lower.contains(".mkv")) return "video/x-matroska";
        return "video/mp2t";
    }
}
