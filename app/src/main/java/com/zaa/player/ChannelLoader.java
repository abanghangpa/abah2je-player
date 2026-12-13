package com.zaa.player;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Loads channels for a playlist, from cache or from the network. Call off the main thread. */
public final class ChannelLoader {

    /** A short "what changed" message from the last load (new/renamed lists), or null. Read once. */
    private static volatile String notice;

    public static String takeNotice() {
        String n = notice;
        notice = null;
        return n;
    }

    private ChannelLoader() {}

    /** Progress while a playlist downloads (called from worker threads). */
    public interface Listener {
        /** e.g. "37 / 412 lists · 52,310 channels". */
        void progress(String text);

        /** The channels downloaded so far (a GitHub-lists playlist being added for the first time). */
        void partial(List<Channel> soFar);
    }

    /** Names the app gives a playlist by itself; a YouTube folder is just called "YouTube". */
    static boolean isAutoName(String name) {
        return name == null || name.trim().isEmpty() || name.equals("My playlist") || name.equals("YouTube");
    }

    private static void autoName(Context ctx, Source s, String name) {
        if (name == null || name.trim().isEmpty() || !isAutoName(s.name) || name.equals(s.name)) return;
        s.name = name.trim();
        Store.saveSource(ctx, s);
    }

    /**
     * Rows for the YouTube folder. A channel or YouTube playlist link brings its videos (grouped under
     * its name); a video or live link is one row in its channel's group, named after the channel when
     * live and after the video otherwise. A link that can't be read still gets a row, so it isn't lost.
     */
    static List<Channel> loadYouTube(Source s) {
        return loadYouTube(null, s);
    }

    static final String PLACEHOLDER_VIDEO = "YouTube video";

    /** A YouTube folder saved while names couldn't be read: look them up again. */
    private static boolean hasPlaceholders(List<Channel> l) {
        for (Channel c : l) if (PLACEHOLDER_VIDEO.equals(c.name) || "YouTube link".equals(c.name)) return true;
        return false;
    }

    static List<Channel> loadYouTube(Context ctx, Source s) {
        List<Channel> out = new ArrayList<>();
        java.util.Map<String, String> none = java.util.Collections.emptyMap();
        for (String link : YouTube.links(s.url)) {
            try {
                if (YouTube.isList(link)) {
                    out.addAll(YouTube.loadList(link, 500));
                    continue;
                }
                if (YouTube.isPlayable(link)) {
                    String channel = null, row = null;
                    String mine = ctx != null ? Store.ytName(ctx, link) : null;
                    try {
                        YouTube.Meta m = YouTube.meta(link);
                        channel = m.channel;
                        row = m.live ? m.channel : m.title;
                    } catch (Exception e) {
                        AppLog.w("youtube", "couldn't read a video's name: " + e.getClass().getSimpleName());
                    }
                    if (channel == null && ctx != null && YtEngine.available() && YouTube.videoId(link) != null) {
                        try { // the YouTube engine (Android 7+) knows the name too
                            com.liskovsoft.mediaserviceinterfaces.data.MediaItemFormatInfo info =
                                    YtEngine.formatInfo(ctx, YouTube.videoId(link));
                            channel = info.getAuthor();
                            row = info.isLive() ? info.getAuthor() : info.getTitle();
                        } catch (Throwable e) {
                            AppLog.w("youtube", "engine couldn't read the name either: " + e.getClass().getSimpleName());
                        }
                    }
                    if (mine != null) row = mine; // your name for it
                    out.add(new Channel(row != null && !row.isEmpty() ? row : PLACEHOLDER_VIDEO, link,
                            channel != null && !channel.isEmpty() ? channel : "YouTube", null, null, none));
                }
            } catch (Exception e) {
                AppLog.w("youtube", "couldn't load " + AppLog.safe(link) + ": " + e.getClass().getSimpleName());
                out.add(new Channel("YouTube link", link, "YouTube", null, null, none));
            }
        }
        return out;
    }

    public static List<Channel> load(Context ctx, Source s, boolean refresh) throws Exception {
        return load(ctx, s, refresh, null);
    }

    public static List<Channel> load(Context ctx, Source s, boolean refresh, Listener listener) throws Exception {
        File cache = Store.cacheFile(ctx, s.id);
        if (!refresh) {
            List<Channel> cached = ChannelCache.read(cache);
            boolean staleNames = cached != null && YouTube.isYouTubeLinks(s.url) && hasPlaceholders(cached);
            if (cached != null && !cached.isEmpty() && !staleNames) {
                KeyStore.apply(keyFile(ctx), cached); // keys harvested from upstreams earlier
                return cached;
            }
        }
        List<Channel> list;
        if (Source.TYPE_XTREAM.equals(s.type)) {
            list = loadXtream(ctx, s);
        } else if (Source.TYPE_REPO.equals(s.type)) {
            list = loadRepoParts(ctx, s, listener);
        } else if (Source.TYPE_JSON.equals(s.type)) {
            list = loadJson(ctx, s);
        } else if (Source.TYPE_LINKS.equals(s.type)) {
            // links saved one by one: the M3U text lives in the playlist itself
            list = M3uParser.parse(new java.io.StringReader(s.url == null ? "" : s.url));
        } else if (YouTube.isYouTubeLinks(s.url)) {
            // the YouTube folder: every link (video, live, channel or YouTube playlist), grouped by channel
            list = loadYouTube(ctx, s);
            autoName(ctx, s, "YouTube");
        } else if (Managed.isManaged(s) && Managed.authMode()) {
            list = loadManagedParts(ctx, s, listener);
        } else {
            try (InputStream raw = playlistStream(Http.open(ctx, s.url, s.userAgent))) {
                // a playlist link that is really one stream (an HLS file, e.g. TV3.m3u8 on GitHub) is one channel
                java.io.BufferedInputStream in = new java.io.BufferedInputStream(raw, HEAD_BYTES);
                in.mark(HEAD_BYTES);
                byte[] head = readHead(in, HEAD_BYTES);
                in.reset();
                if (RepoLists.isHlsStream(new String(head, StandardCharsets.UTF_8))) {
                    AppLog.i("load", "playlist link is one HLS stream: one channel");
                    list = new ArrayList<>();
                    list.add(new Channel(RepoLists.streamNameFromUrl(s.url), s.url, M3uParser.NO_GROUP, null, null,
                            java.util.Collections.<String, String>emptyMap()));
                } else {
                    list = M3uParser.parse(new InputStreamReader(in, StandardCharsets.UTF_8));
                }
            }
        }
        if (list.isEmpty()) throw new IOException("No channels found in this playlist");
        KeyStore.apply(keyFile(ctx), list); // keys harvested from upstreams earlier
        try {
            ChannelCache.write(cache, list);
        } catch (IOException ignored) {
        }
        return list;
    }

    /** Most parts we'll fetch for the built-in playlist (each is about 256 KB of source lists). */
    static final int MAX_MANAGED_PARTS = 400;

    /**
     * The built-in playlist, part by part. The Worker serves big catalogues in parts so no single
     * reply runs past Cloudflare's CPU limit (it answers HTTP 503 then); part 0's #EXTM3U line says
     * how many there are. A Worker from before parts ignores {@code part} and sends everything at once.
     */
    static List<Channel> loadManagedParts(Context ctx, Source s, Listener listener) throws IOException {
        List<Channel> all = new ArrayList<>();
        int count = 1;
        int mirror = 0;
        for (int i = 0; i < count; i++) {
            String text = null;
            IOException first = null;
            // the Worker's own address first, then its mirrors when the network can't reach it
            for (int m = mirror; text == null; m++) {
                String url = Managed.onMirror(withPart(s.url, i), m);
                if (url == null) throw first;
                try (InputStream in = playlistStream(Http.open(ctx, url, s.userAgent))) {
                    text = new String(Http.readAll(in), StandardCharsets.UTF_8);
                    if (m != mirror) AppLog.w("managed", "Worker unreachable (" + first + "); using mirror " + m);
                    mirror = m;
                } catch (Http.HttpError e) {
                    // the code was turned down: say why (in use elsewhere / not valid), not just "HTTP 403"
                    Managed.AccessDenied denied = Managed.explainRefusal(ctx, e);
                    if (denied != null) throw denied;
                    throw e; // the Worker answered: a mirror would say the same
                } catch (IOException e) {
                    if (first == null) first = e;
                }
            }
            if (i == 0) {
                count = Math.min(MAX_MANAGED_PARTS, partCount(text));
                Managed.lastProblem = null; // the code was accepted (e.g. moved to this device since)
            }
            all.addAll(M3uParser.parse(new java.io.StringReader(text)));
            if (listener != null && count > 1) {
                listener.progress(String.format(java.util.Locale.US, "%d / %d parts · %,d channels",
                        i + 1, count, all.size()));
                listener.partial(new ArrayList<>(all));
            }
        }
        return all;
    }

    /** {@code url} asking for part {@code i}. */
    static String withPart(String url, int i) {
        return url + (url.indexOf('?') >= 0 ? "&" : "?") + "part=" + i;
    }

    private static final java.util.regex.Pattern PARTS =
            java.util.regex.Pattern.compile("x-abah2jer-parts=\"(\\d{1,4})\"");

    /** How many parts the first line of part 0 announces; 1 when it doesn't say. */
    static int partCount(String text) {
        int nl = text.indexOf('\n');
        String first = nl >= 0 ? text.substring(0, nl) : text;
        if (!first.trim().startsWith("#EXTM3U")) return 1;
        java.util.regex.Matcher m = PARTS.matcher(first);
        if (!m.find()) return 1;
        return Math.max(1, Integer.parseInt(m.group(1)));
    }

    private static File keyFile(Context ctx) {
        return new File(ctx.getFilesDir(), "harvested-keys.txt");
    }

    /**
     * The playlist stripped the keys but its companion file says where the channel came from:
     * fetch that upstream list and take over its key material for this channel.
     */
    static boolean harvestKeys(Context ctx, Source s, Channel target) {
        try {
            String companion = Upstreams.companionUrl(s.url);
            String text = readSmall(ctx, companion, s.userAgent);
            if (text == null) return false;
            String upstream = Upstreams.parse(text).get(target.url);
            if (upstream == null) return false;
            List<Channel> others;
            try (InputStream in = Http.open(ctx, upstream, s.userAgent)) {
                others = M3uParser.parse(new InputStreamReader(in, StandardCharsets.UTF_8));
            }
            for (Channel x : others) {
                if (x.url.equals(target.url) && (x.drmLicense != null || x.hlsKey != null)) {
                    target.adoptKeysFrom(x);
                    if (target.drmLicense != null || target.hlsKey != null) {
                        KeyStore.remember(keyFile(ctx), target);
                        return true;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    /** Small text file next to the playlist (the companion source hints), or null. */
    private static String readSmall(Context ctx, String url, String userAgent) {
        try (InputStream in = Http.open(ctx, url, userAgent)) {
            byte[] buf = new byte[8 * 1024 * 1024];
            int total = 0, n;
            while (total < buf.length && (n = in.read(buf, total, buf.length - total)) != -1) {
                total += n;
            }
            return new String(buf, 0, total, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    /** Downloads each picked list and merges them; each list's channels are grouped under its name. */
    private static List<Channel> loadRepoParts(Context ctx, Source s, final Listener listener) throws Exception {
        syncWithRepo(ctx, s);
        if (s.parts.isEmpty()) throw new IOException("No lists picked. Edit the playlist and choose some.");
        final File dir = Store.repoDir(ctx, s.id);
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        final int total = s.parts.size();
        final java.util.concurrent.atomic.AtomicInteger done = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger channels = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger unchanged = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicLong bytes = new java.util.concurrent.atomic.AtomicLong();
        final java.util.concurrent.atomic.AtomicLong lastPartial = new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis());
        final List<String> failed = java.util.Collections.synchronizedList(new ArrayList<>());
        final List<Channel> soFar = java.util.Collections.synchronizedList(new ArrayList<>());
        if (listener != null) listener.progress("0 / " + total + " lists");

        // download up to 6 lists at once, keep their order in the result
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(6);
        List<java.util.concurrent.Future<List<Channel>>> jobs = new ArrayList<>();
        for (final String[] part : s.parts) {
            jobs.add(pool.submit(() -> {
                List<Channel> got = null;
                try {
                    String text = fetchList(dir, part[1], s.userAgent, unchanged, bytes);
                    got = parseList(part, text);
                } catch (Exception e) {
                    String why = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    failed.add(part[0]);
                    AppLog.w("repo", "list \"" + part[0] + "\" couldn't be downloaded: " + why);
                }
                int d = done.incrementAndGet();
                if (got != null) {
                    channels.addAndGet(got.size());
                    soFar.addAll(got);
                }
                if (listener != null) {
                    listener.progress(String.format(java.util.Locale.US, "%d / %d lists · %,d channels",
                            d, total, channels.get()));
                    long now = System.currentTimeMillis(), last = lastPartial.get();
                    if (now - last > 8000 && d < total && lastPartial.compareAndSet(last, now)) {
                        List<Channel> snapshot;
                        synchronized (soFar) {
                            snapshot = new ArrayList<>(soFar);
                        }
                        listener.partial(snapshot);
                    }
                }
                return got;
            }));
        }
        List<Channel> out = new ArrayList<>();
        for (java.util.concurrent.Future<List<Channel>> f : jobs) {
            try {
                List<Channel> got = f.get();
                if (got != null) out.addAll(got);
            } catch (Exception e) {
                // counted as failed above
            }
        }
        pool.shutdown();
        AppLog.i("repo", String.format(java.util.Locale.US, "%s: %d lists, %d unchanged since last time, "
                + "%d failed, %,d channels, %,d KB downloaded", s.name, total, unchanged.get(), failed.size(),
                out.size(), bytes.get() / 1024));
        if (out.isEmpty() && !failed.isEmpty()) throw new IOException("Couldn't download the picked lists");
        if (!failed.isEmpty()) {
            String msg = (total - failed.size()) + " of " + total + " lists loaded · " + failed.size()
                    + " couldn't be downloaded: " + joinShort(failed);
            notice = notice == null ? msg : notice + " · " + msg;
        }
        return out;
    }

    /** One GitHub list's text: skipped (read from disk) when GitHub says it hasn't changed. */
    private static String fetchList(File dir, String url, String ua, java.util.concurrent.atomic.AtomicInteger unchanged,
                                    java.util.concurrent.atomic.AtomicLong bytes) throws IOException {
        String id = Integer.toHexString(url.hashCode()) + "_" + url.length();
        File body = new File(dir, id + ".m3u"), tag = new File(dir, id + ".etag");
        String etag = null;
        if (body.exists() && tag.exists()) {
            try (InputStream in = new java.io.FileInputStream(tag)) {
                etag = new String(Http.readAll(in), StandardCharsets.UTF_8).trim();
            } catch (IOException ignored) {
            }
        }
        Http.Fetched f = Http.getIfChanged(url, ua, etag);
        if (f.notModified) {
            unchanged.incrementAndGet();
            try (InputStream in = new java.io.FileInputStream(body)) {
                return new String(KodiImport.gunzipIfNeeded(Http.readAll(in)), StandardCharsets.UTF_8);
            }
        }
        bytes.addAndGet(f.body.length);
        try {
            try (java.io.OutputStream o = new java.io.FileOutputStream(body)) {
                o.write(f.body);
            }
            if (f.etag != null && !f.etag.isEmpty()) {
                try (java.io.OutputStream o = new java.io.FileOutputStream(tag)) {
                    o.write(f.etag.getBytes(StandardCharsets.UTF_8));
                }
            } else {
                //noinspection ResultOfMethodCallIgnored
                tag.delete();
            }
        } catch (IOException ignored) {
            // no room to keep a copy: it's just downloaded again next time
        }
        return new String(KodiImport.gunzipIfNeeded(f.body), StandardCharsets.UTF_8);
    }

    /**
     * A list's channels, grouped under the list's name. A file that is really one HLS stream becomes
     * one channel, grouped by its folder, so a folder of 3,000 stream files is one group, not 3,000.
     */
    static List<Channel> parseList(String[] part, String text) throws IOException {
        String label = part[0], path = part.length > 2 ? part[2] : "";
        List<Channel> got = new ArrayList<>();
        if (WebFolders.isJson(part[1]) || JsonChannels.looksLikeJson(text)) {
            // a JSON channel list (e.g. from a web folder): its own groups go under the list's name
            JsonChannels.Result r;
            try {
                r = JsonChannels.parse(text, "");
            } catch (IllegalArgumentException e) {
                throw new IOException(e.getMessage());
            }
            for (Channel c : jsonChannels(r)) {
                Channel g = new Channel(c.name, c.url, "Channels".equals(c.group) ? label : label + Library.SEP + c.group,
                        c.logo, c.tvgId, c.headers, c.drm, c.drmType, c.drmLicense, c.hlsKey);
                g.chno = c.chno;
                got.add(g);
            }
            return got;
        }
        if (RepoLists.isHlsStream(text)) {
            got.add(new Channel(path.isEmpty() ? RepoLists.tidyName(label) : RepoLists.streamName(path), part[1],
                    RepoLists.folderLabel(path), null, null,
                    java.util.Collections.<String, String>emptyMap()));
            return got;
        }
        for (Channel c : M3uParser.parse(new java.io.StringReader(text))) {
            String g = M3uParser.NO_GROUP.equals(c.group) ? label : label + Library.SEP + c.group;
            got.add(new Channel(c.name, c.url, g, c.logo, c.tvgId, c.headers, c.drm,
                    c.drmType, c.drmLicense, c.hlsKey));
        }
        return got;
    }

    /**
     * Re-scans the repo: adds lists that are new since last time and follows picked lists that
     * were renamed or moved (matched by their name, e.g. "Malaysia"). Network trouble or GitHub's
     * rate limit just means the saved picks are used as they are.
     */
    private static void syncWithRepo(Context ctx, Source s) {
        if (RepoLists.parse(s.repo) == null && !WebFolders.isWebLink(s.repo)) return;
        // a scan costs GitHub lookups (60 an hour per connection); once every 12 hours is plenty
        if (System.currentTimeMillis() - s.lastRepoScan < 12L * 3600_000L) return;
        List<String[]> found;
        try {
            found = findLists(ctx, s.repo);
        } catch (Exception e) {
            AppLog.w("repo", listsDisplay(s.repo) + ": couldn't check for new lists (" + listsError(s.repo, e)
                    + "); using the picked lists as they are");
            return;
        }
        s.lastRepoScan = System.currentTimeMillis();
        if (found.isEmpty()) return;

        Map<String, String[]> byPath = new HashMap<>();
        Map<String, String[]> byUrl = new HashMap<>();
        Map<String, List<String[]>> byLabel = new HashMap<>();
        for (String[] f : found) {
            byPath.put(f[2], f);
            byUrl.put(f[1], f);
            List<String[]> l = byLabel.get(f[0]);
            if (l == null) {
                l = new ArrayList<>();
                byLabel.put(f[0], l);
            }
            l.add(f);
        }

        List<String> renamed = new ArrayList<>();
        List<String> gone = new ArrayList<>();
        java.util.Set<String> pickedPaths = new java.util.HashSet<>();
        List<String[]> newParts = new ArrayList<>();
        for (String[] p : s.parts) {
            String path = p.length > 2 ? p[2] : "";
            String[] f = !path.isEmpty() ? byPath.get(path) : byUrl.get(p[1]);
            if (f == null) {
                // moved/renamed: same list name, a path we don't already use
                List<String[]> same = byLabel.get(p[0]);
                if (same != null) {
                    for (String[] cand : same) {
                        if (!pickedPaths.contains(cand[2])) {
                            f = cand;
                            renamed.add(p[0]);
                            break;
                        }
                    }
                }
            }
            if (f == null) {
                gone.add(p[0]);
                newParts.add(p); // keep it; it may come back, and loading just skips it
                continue;
            }
            pickedPaths.add(f[2]);
            newParts.add(new String[]{f[0], f[1], f[2]});
        }

        // Lists that didn't exist at the last scan get added automatically
        List<String> added = new ArrayList<>();
        java.util.Set<String> known = new java.util.HashSet<>(s.knownPaths);
        boolean firstScan = known.isEmpty();
        // the built-in playlist picks up every list from the start (the user can't pick lists for it);
        // ordinary repo playlists keep their manual picks and only auto-add lists added later
        if (s.autoAddNew && (!firstScan || Managed.isManaged(s))) {
            for (String[] f : found) {
                if (!known.contains(f[2]) && !pickedPaths.contains(f[2])) {
                    newParts.add(new String[]{f[0], f[1], f[2]});
                    pickedPaths.add(f[2]);
                    added.add(f[0]);
                }
            }
        }

        s.parts = newParts;
        s.knownPaths = new ArrayList<>();
        for (String[] f : found) s.knownPaths.add(f[2]);
        Store.saveSource(ctx, s);

        StringBuilder msg = new StringBuilder();
        if (!added.isEmpty()) msg.append(added.size()).append(" new list").append(added.size() == 1 ? "" : "s")
                .append(" added: ").append(joinShort(added));
        if (!renamed.isEmpty()) {
            if (msg.length() > 0) msg.append(" · ");
            msg.append("Followed renamed: ").append(joinShort(renamed));
        }
        if (!gone.isEmpty()) {
            if (msg.length() > 0) msg.append(" · ");
            msg.append("No longer in repo: ").append(joinShort(gone));
        }
        notice = msg.length() > 0 ? msg.toString() : null;
    }

    private static String joinShort(List<String> names) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < names.size() && i < 4; i++) {
            if (i > 0) b.append(", ");
            b.append(names.get(i));
        }
        if (names.size() > 4) b.append(" +").append(names.size() - 4).append(" more");
        return b.toString();
    }

    /** A JSON channel list: download it (gzip'd is fine) and build the channels. */
    static List<Channel> loadJson(Context ctx, Source s) throws IOException {
        JsonChannels.Result r = readJson(ctx, s.url, s.userAgent, s.linkTemplate);
        AppLog.i("json", s.name + ": " + r.items.size() + " channels" + (r.skipped > 0 ? ", " + r.skipped + " left out"
                + (r.missing.isEmpty() ? "" : " (no value for " + JsonChannels.missingText(r) + ")") : ""));
        List<Channel> out = jsonChannels(r);
        if (out.isEmpty()) {
            throw new IOException(!r.missing.isEmpty()
                    ? "No channels: the link pattern's " + JsonChannels.missingText(r) + " isn't in this list's channels"
                    : s.linkTemplate.isEmpty() ? "No channels with their own links: add a link pattern"
                    : "No channels found in this JSON list");
        }
        return out;
    }

    /** A JSON list's channels; ones without a group go under "Channels". */
    static List<Channel> jsonChannels(JsonChannels.Result r) {
        List<Channel> out = new ArrayList<>(r.items.size());
        for (JsonChannels.Item it : r.items) {
            Channel c = new Channel(it.name, it.url, it.group.isEmpty() ? "Channels" : it.group,
                    it.logo.isEmpty() ? null : it.logo, it.tvgId.isEmpty() ? null : it.tvgId,
                    new java.util.LinkedHashMap<>(it.headers), it.drm, it.drm ? it.drmType : null,
                    it.licence.isEmpty() ? null : it.licence, null);
            if (it.chno > 0) c.chno = it.chno;
            out.add(c);
        }
        return out;
    }

    /** Downloads and reads a JSON channel list; also used by the Add playlist screen's Test button. */
    static JsonChannels.Result readJson(Context ctx, String url, String userAgent, String template) throws IOException {
        byte[] body;
        try (InputStream in = Http.open(ctx, url, userAgent)) {
            body = KodiImport.gunzipIfNeeded(Http.readAll(in));
        }
        String text = new String(body, StandardCharsets.UTF_8);
        if (!JsonChannels.looksLikeJson(text)) throw new IOException("That link doesn't return JSON");
        try {
            return JsonChannels.parse(text, template);
        } catch (IllegalArgumentException e) {
            throw new IOException(e.getMessage());
        }
    }

    /**
     * A playlist download checked before parsing: a gzip'd list is unpacked, and a zip (e.g. a Kodi add-on)
     * or other binary file is refused, instead of its bytes turning into hundreds of junk "channels".
     */
    static InputStream playlistStream(InputStream raw) throws IOException {
        java.io.BufferedInputStream in = new java.io.BufferedInputStream(raw, 64 * 1024);
        in.mark(4096);
        byte[] head = new byte[4096];
        int n = 0, r;
        while (n < head.length && (r = in.read(head, n, head.length - n)) > 0) n += r;
        in.reset();
        String why = PlaylistCheck.notAPlaylist(head, n);
        if (why != null) {
            in.close();
            throw new IOException(why);
        }
        if (PlaylistCheck.isGzip(head, n)) return new java.util.zip.GZIPInputStream(in, 64 * 1024);
        return in;
    }

    /** GitHub cut the last repo listing short (repos with ~100,000+ files): some lists may be missing. */
    public static volatile boolean lastListingCut;

    /** How much of a download is looked at to tell one HLS stream from a channel list. */
    static final int HEAD_BYTES = 64 * 1024;

    /** Up to {@code max} bytes from the start of {@code in} (fewer if it ends first). */
    static byte[] readHead(InputStream in, int max) throws IOException {
        byte[] buf = new byte[max];
        int n = 0, r;
        while (n < max && (r = in.read(buf, n, max - n)) > 0) n += r;
        return java.util.Arrays.copyOf(buf, n);
    }

    /**
     * A pasted .m3u8 file: TRUE if it is one stream (play it), FALSE if it is a channel list (add it),
     * null when it couldn't be downloaded.
     */
    public static Boolean isOneStream(String url) {
        try (InputStream in = Http.open(null, url, null)) {
            return RepoLists.isHlsStream(new String(readHead(in, HEAD_BYTES), StandardCharsets.UTF_8));
        } catch (Exception e) {
            AppLog.w("link", "couldn't look inside " + AppLog.safe(url) + ": " + e.getMessage());
            return null;
        }
    }

    /** Looks inside a file of a suspected stream folder: true if it's one stream (HLS), not a playlist. */
    public static boolean isStreamFile(String rawUrl) {
        try (InputStream in = Http.open(null, rawUrl, null)) {
            return RepoLists.isHlsStream(new String(readHead(in, HEAD_BYTES), StandardCharsets.UTF_8));
        } catch (Exception e) {
            return false;
        }
    }

    /** Why finding a GitHub repo's or web folder's lists failed, in plain words. */
    public static String listsError(String link, Exception e) {
        if (RepoLists.parse(link) != null || RepoLists.accountOf(link) != null) {
            if (e instanceof Http.HttpError && ((Http.HttpError) e).code == 404 && RepoLists.accountOf(link) != null) {
                return "no GitHub account by that name";
            }
            return repoError(e);
        }
        if (e instanceof Http.HttpError && ((Http.HttpError) e).code == 404) return "not found (check the link)";
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }

    /** A short, plain reason for a failed repo lookup (GitHub's hourly limit explained). */
    public static String repoError(Exception e) {
        if (e instanceof Http.HttpError && ((Http.HttpError) e).limited) {
            String at = ((Http.HttpError) e).resetAt;
            return "GitHub's free limit of 60 lookups an hour is used up on this connection"
                    + (at.isEmpty() ? "; try again in an hour" : "; try again after " + at);
        }
        if (e instanceof Http.HttpError && ((Http.HttpError) e).code == 403) {
            return "GitHub refused the lookup (HTTP 403). It's usually its hourly limit; try again in an hour";
        }
        if (e instanceof Http.HttpError && ((Http.HttpError) e).code == 404) {
            return "repo not found (check the link, or it may be private)";
        }
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }

    /** A GitHub repo's lists, or a web folder's (walked page by page); {label, url, path}. */
    public static List<String[]> findLists(Context ctx, String link) throws Exception {
        RepoLists.Ref ref = RepoLists.parse(link);
        if (ref != null) return findRepoLists(ctx, ref);
        lastListingCut = false;
        long t0 = System.currentTimeMillis();
        List<String[]> l = WebFolders.crawl(link, WEB);
        AppLog.i("repo", WebFolders.display(link) + ": " + l.size() + " lists found in web folders ("
                + (System.currentTimeMillis() - t0) / 1000 + " s)");
        return l;
    }

    /**
     * The repos of a GitHub user or organisation, most recently updated first, as {name, description}.
     * GitHub's API first; its account page when the hourly limit is used up.
     */
    public static List<String[]> accountRepos(Context ctx, String owner) throws Exception {
        List<String[]> out = new ArrayList<>();
        try {
            for (int page = 1; page <= 3; page++) {
                JSONArray a = new JSONArray(Http.getString(ctx, "https://api.github.com/users/" + owner
                        + "/repos?per_page=100&sort=pushed&page=" + page, null));
                for (int i = 0; i < a.length(); i++) {
                    JSONObject r = a.getJSONObject(i);
                    if (r.optBoolean("private", false)) continue;
                    String about = r.optString("description", "");
                    if ("null".equals(about)) about = "";
                    if (r.optBoolean("fork", false)) about = about.isEmpty() ? "fork" : "fork · " + about;
                    out.add(new String[]{r.optString("name"), about});
                }
                if (a.length() < 100) break;
            }
        } catch (Http.HttpError e) {
            if (e.code != 403 && e.code != 429) throw e;
            AppLog.w("repo", owner + ": GitHub refused the repo list (HTTP " + e.code + "); reading the account page");
            String html = Http.getString(ctx, "https://github.com/" + owner + "?tab=repositories", null);
            for (String name : RepoLists.reposInAccountPage(owner, html)) out.add(new String[]{name, ""});
            if (out.isEmpty()) throw e;
        }
        AppLog.i("repo", owner + ": " + out.size() + " public repos");
        return out;
    }

    /** The link's HTML if it's a web page (a site or folder), else null. */
    public static String webPage(String link) throws IOException {
        return WEB.page(link);
    }

    /** "owner/repo" for GitHub, "site/folder" for a web folder. */
    public static String listsDisplay(String link) {
        RepoLists.Ref ref = RepoLists.parse(link);
        return ref != null ? ref.display() : WebFolders.display(link);
    }

    /** Up to {@code max} bytes from the start of a link, without failing when the file is bigger. */
    private static byte[] head(String url, int max) throws IOException {
        try (InputStream in = Http.open(null, url, null)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while (out.size() < max && (n = in.read(buf, 0, Math.min(buf.length, max - out.size()))) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    /** The network side of walking web folders. */
    private static final WebFolders.Fetcher WEB = new WebFolders.Fetcher() {
        @Override
        public String page(String url) throws IOException {
            byte[] b = head(url, 4 * 1024 * 1024);
            String text = new String(b, StandardCharsets.UTF_8);
            String t = text.trim().toLowerCase(java.util.Locale.ROOT);
            boolean html = t.startsWith("<!doctype html") || t.startsWith("<html") || t.contains("<body")
                    || t.contains("<a href");
            return html ? text : null;
        }

        @Override
        public boolean isPlaylist(String url) {
            try {
                String t = new String(head(url, 1024), StandardCharsets.UTF_8);
                if (t.startsWith("\uFEFF")) t = t.substring(1);
                return t.trim().startsWith("#EXTM3U");
            } catch (Exception e) {
                return false;
            }
        }

        @Override
        public boolean isTextList(String url) {
            return ChannelLoader.isTextList(url);
        }

        @Override
        public int jsonChannels(String url) {
            try {
                byte[] b;
                try (InputStream in = Http.open(null, url, null)) {
                    b = KodiImport.gunzipIfNeeded(Http.readAll(in));
                }
                String text = new String(b, StandardCharsets.UTF_8);
                if (!JsonChannels.looksLikeJson(text)) return 0;
                return JsonChannels.parse(text, "").items.size();
            } catch (Exception | OutOfMemoryError e) {
                return 0;
            }
        }
    };

    /**
     * Lists every .m3u/.m3u8 (and .txt channel list) in a GitHub repo (or one folder of it): {label, rawUrl, path}, sorted by label.
     * Uses one GitHub lookup; if GitHub refuses (hourly limit), asks jsDelivr's file list instead.
     */
    public static List<String[]> findRepoLists(Context ctx, RepoLists.Ref ref) throws Exception {
        try {
            return fromGitHub(ctx, ref);
        } catch (Http.HttpError e) {
            if (e.code != 403 && e.code != 429) throw e;
            AppLog.w("repo", ref.display() + ": GitHub refused (HTTP " + e.code + (e.limited ? ", hourly limit "
                    + "used up" + (e.resetAt.isEmpty() ? "" : " until " + e.resetAt) : "") + "); trying jsDelivr");
            try {
                List<String[]> l = fromJsDelivr(ctx, ref);
                AppLog.i("repo", ref.display() + ": " + l.size() + " lists found via jsDelivr");
                return l;
            } catch (Exception other) {
                AppLog.w("repo", ref.display() + ": jsDelivr couldn't list it either (" + other.getMessage() + ")");
                throw e; // report GitHub's reason, it's the useful one
            }
        }
    }

    private static List<String[]> fromGitHub(Context ctx, RepoLists.Ref ref) throws Exception {
        String api = "https://api.github.com/repos/" + ref.owner + "/" + ref.repo;
        // "HEAD" is the default branch: one lookup instead of two (raw file links accept it too)
        String branch = ref.branch.isEmpty() ? "HEAD" : ref.branch;
        JSONObject tree = new JSONObject(Http.getString(ctx, api + "/git/trees/" + branch + "?recursive=1", null));
        lastListingCut = tree.optBoolean("truncated", false);
        if (lastListingCut) AppLog.w("repo", ref.display() + ": GitHub listed only part of this repo (too many files)");
        JSONArray items = tree.optJSONArray("tree");
        List<String> paths = new ArrayList<>();
        if (items != null) {
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.getJSONObject(i);
                if ("blob".equals(it.optString("type"))) paths.add(it.optString("path"));
            }
        }
        return listsFrom(ref, branch, paths);
    }

    /** jsDelivr mirrors public GitHub repos and lists their files without GitHub's hourly limit. */
    private static List<String[]> fromJsDelivr(Context ctx, RepoLists.Ref ref) throws Exception {
        String[] branches = ref.branch.isEmpty() ? new String[]{"main", "master"} : new String[]{ref.branch};
        Exception last = null;
        for (String b : branches) {
            try {
                JSONObject o = new JSONObject(Http.getString(ctx, "https://data.jsdelivr.com/v1/packages/gh/"
                        + ref.owner + "/" + ref.repo + "@" + b + "?structure=flat", null));
                JSONArray files = o.optJSONArray("files");
                List<String> paths = new ArrayList<>();
                if (files != null) {
                    for (int i = 0; i < files.length(); i++) {
                        String name = files.getJSONObject(i).optString("name");
                        paths.add(name.startsWith("/") ? name.substring(1) : name);
                    }
                }
                return listsFrom(ref, b, paths);
            } catch (Exception e) {
                last = e;
            }
        }
        throw last != null ? last : new IOException("no file list");
    }

    /**
     * Every file in a GitHub repo (or one folder of it) as {path, rawUrl}: used to find Kodi add-on zips and
     * addons.xml. GitHub first, jsDelivr when GitHub's hourly limit is used up.
     */
    public static List<String[]> repoFiles(Context ctx, RepoLists.Ref ref) throws Exception {
        String api = "https://api.github.com/repos/" + ref.owner + "/" + ref.repo;
        String branch = ref.branch.isEmpty() ? "HEAD" : ref.branch;
        List<String> paths = new ArrayList<>();
        try {
            JSONObject tree = new JSONObject(Http.getString(ctx, api + "/git/trees/" + branch + "?recursive=1", null));
            JSONArray items = tree.optJSONArray("tree");
            if (items != null) {
                for (int i = 0; i < items.length(); i++) {
                    JSONObject it = items.getJSONObject(i);
                    if ("blob".equals(it.optString("type"))) paths.add(it.optString("path"));
                }
            }
        } catch (Http.HttpError e) {
            if (e.code != 403 && e.code != 429) throw e;
            boolean ok = false;
            for (String b : ref.branch.isEmpty() ? new String[]{"main", "master"} : new String[]{ref.branch}) {
                try {
                    JSONObject o = new JSONObject(Http.getString(ctx, "https://data.jsdelivr.com/v1/packages/gh/"
                            + ref.owner + "/" + ref.repo + "@" + b + "?structure=flat", null));
                    JSONArray files = o.optJSONArray("files");
                    paths.clear();
                    if (files != null) {
                        for (int i = 0; i < files.length(); i++) {
                            String name = files.getJSONObject(i).optString("name");
                            paths.add(name.startsWith("/") ? name.substring(1) : name);
                        }
                    }
                    branch = b;
                    ok = true;
                    break;
                } catch (Exception other) {
                    AppLog.w("kodi", ref.display() + "@" + b + ": jsDelivr couldn't list it (" + other.getMessage() + ")");
                }
            }
            if (!ok) throw e; // GitHub's reason is the useful one
        }
        List<String[]> out = new ArrayList<>();
        for (String p : paths) {
            if (RepoLists.inFolder(p, ref.path)) out.add(new String[]{p, RepoLists.rawUrl(ref, branch, p)});
        }
        return out;
    }

    /** Most .txt files looked inside per search; a repo with more is mostly not lists anyway. */
    static final int MAX_TEXT_PROBES = 80;

    /** Does the file at this link start like a channel list (M3U, links, or "Name,link" lines)? */
    static boolean isTextList(String url) {
        try {
            String t = new String(head(url, 32 * 1024), StandardCharsets.UTF_8);
            return M3uParser.looksLikeList(t) && !RepoLists.isHlsStream(t);
        } catch (Exception e) {
            return false;
        }
    }

    /** The repo's .txt files (in the chosen folder) that really hold channels, looked inside a few at a time. */
    private static java.util.Set<String> textLists(RepoLists.Ref ref, String branch, List<String> paths) {
        java.util.Set<String> all = new java.util.HashSet<>(paths);
        List<String> cands = new ArrayList<>();
        for (String p : paths) {
            if (RepoLists.inFolder(p, ref.path) && RepoLists.isTextCandidate(p, all)) cands.add(p);
        }
        java.util.Set<String> ok = new java.util.HashSet<>();
        if (cands.isEmpty()) return ok;
        if (cands.size() > MAX_TEXT_PROBES) {
            AppLog.w("repo", ref.display() + ": " + cands.size() + " .txt files; only the first "
                    + MAX_TEXT_PROBES + " were checked for channels");
            cands = cands.subList(0, MAX_TEXT_PROBES);
        }
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(6);
        try {
            List<java.util.concurrent.Future<Boolean>> got = new ArrayList<>();
            for (final String p : cands) got.add(pool.submit(() -> isTextList(RepoLists.rawUrl(ref, branch, p))));
            for (int i = 0; i < cands.size(); i++) {
                try {
                    if (Boolean.TRUE.equals(got.get(i).get())) ok.add(cands.get(i));
                } catch (Exception ignored) {
                    // unreadable: left out
                }
            }
        } finally {
            pool.shutdownNow();
        }
        AppLog.i("repo", ref.display() + ": " + ok.size() + " of " + cands.size() + " .txt files hold channels");
        return ok;
    }

    private static List<String[]> listsFrom(RepoLists.Ref ref, String branch, List<String> paths) {
        java.util.Set<String> texts = textLists(ref, branch, paths);
        List<String[]> out = new ArrayList<>();
        for (String path : paths) {
            if (!RepoLists.isPlaylist(path) && !texts.contains(path)) continue;
            if (!RepoLists.inFolder(path, ref.path)) continue;
            out.add(new String[]{RepoLists.label(path), RepoLists.rawUrl(ref, branch, path), path});
        }
        // the same name more than once (e.g. every folder has "SpecialLinks.m3u"): name each by its
        // meaningful folder ("BEIN SPORTS"), then by two folders, and only then by the file path
        for (int depth = 1; depth <= 3; depth++) {
            Map<String, Integer> counts = new HashMap<>();
            for (String[] r : out) counts.put(r[0], counts.containsKey(r[0]) ? counts.get(r[0]) + 1 : 1);
            boolean any = false;
            for (String[] r : out) {
                if (counts.get(r[0]) <= 1) continue;
                any = true;
                r[0] = depth < 3 ? RepoLists.distinctLabel(r[2], depth) : r[2];
            }
            if (!any) break;
        }
        java.util.Collections.sort(out, (a, b) -> a[0].compareToIgnoreCase(b[0]));
        return out;
    }

    private static List<Channel> loadXtream(Context ctx, Source s) throws Exception {
        String base = Xtream.normalizeServer(s.server);
        String api = base + "/player_api.php?username=" + enc(s.username) + "&password=" + enc(s.password);

        String authText = Http.getString(ctx, api, s.userAgent).trim();
        if (authText.startsWith("{")) {
            JSONObject auth = new JSONObject(authText);
            JSONObject info = auth.optJSONObject("user_info");
            if (info != null) {
                if (info.optInt("auth", 1) == 0) throw new IOException("Login failed: check username and password");
                String status = info.optString("status", "Active");
                if (!status.isEmpty() && !status.equalsIgnoreCase("Active")) {
                    throw new IOException("Account status: " + status);
                }
            }
        } else if (authText.isEmpty() || authText.startsWith("<")) {
            throw new IOException("This doesn't look like an Xtream server");
        }

        Map<String, String> cats = new HashMap<>();
        try {
            JSONArray arr = new JSONArray(Http.getString(ctx, api + "&action=get_live_categories", s.userAgent));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                cats.put(o.optString("category_id"), o.optString("category_name"));
            }
        } catch (Exception ignored) {
            // categories are optional
        }

        JSONArray streams = new JSONArray(Http.getString(ctx, api + "&action=get_live_streams", s.userAgent));
        String ext = "m3u8".equals(s.format) ? "m3u8" : "ts";
        List<Channel> out = new ArrayList<>(streams.length());
        for (int i = 0; i < streams.length(); i++) {
            JSONObject o = streams.getJSONObject(i);
            String id = o.optString("stream_id");
            if (id.isEmpty()) continue;
            String name = o.optString("name", "Channel " + id);
            String cat = cats.get(o.optString("category_id"));
            String group = cat != null && !cat.isEmpty() ? cat : M3uParser.NO_GROUP;
            String logo = o.optString("stream_icon");
            String epg = o.optString("epg_channel_id");
            out.add(new Channel(name, Xtream.liveUrl(base, s.username, s.password, id, ext), group,
                    logo.isEmpty() ? null : logo, epg.isEmpty() || "null".equals(epg) ? null : epg,
                    null));
        }
        return out;
    }

    private static String enc(String v) throws Exception {
        return URLEncoder.encode(v, "UTF-8");
    }
}
