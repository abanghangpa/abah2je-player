package com.zaa.player;

import org.libtorrent4j.AddTorrentParams;
import org.libtorrent4j.ErrorCode;
import org.libtorrent4j.FileStorage;
import org.libtorrent4j.Priority;
import org.libtorrent4j.SessionHandle;
import org.libtorrent4j.SessionManager;
import org.libtorrent4j.SessionParams;
import org.libtorrent4j.SettingsPack;
import org.libtorrent4j.TorrentFlags;
import org.libtorrent4j.TorrentHandle;
import org.libtorrent4j.TorrentInfo;
import org.libtorrent4j.TorrentStatus;
import org.libtorrent4j.swig.settings_pack;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Plays one torrent at a time (with libtorrent). Only the file being watched is fetched, at full
 * speed for a stretch ahead of where the player is and at a trickle after that; {@link TorrentSource} reads it from disk as pieces arrive.
 * Everything is deleted when the film is left, and nothing is shared after that.
 *
 * <p>Native calls run on this class's own thread or the player's loading thread, never the main one.
 */
final class TorrentEngine {
    /** Sharing back while watching is part of how torrents work, but it mustn't fill the connection. */
    private static final int UPLOAD_LIMIT = 256 * 1024;
    /** How far ahead of the player to fetch: the first part in a hurry, the rest as it comes. */
    private static final long URGENT_BYTES = 12L << 20;
    private static final long INDEX_BYTES = 2L << 20;
    /** What's asked for on its own after a start or a jump. */
    private static final long START_BYTES = 2L << 20;
    static long aheadBytes = 80L << 20; // (tests make it smaller)
    /**
     * Speed once that stretch is here. Never zero: a downloader that wants nothing is hung up on by the
     * others, and finding them again takes a minute.
     */
    private static final int TRICKLE = 48 * 1024;
    private static final long SPARE_BYTES = 300L << 20;
    private static final long FIND_MS = 45_000, STALL_MS = 60_000;
    static int idleStopS = 20; // (tests make it shorter)

    /** Why a torrent can't play, in words for the screen. (Media3 doesn't retry a FileNotFoundException.) */
    static final class Failed extends java.io.FileNotFoundException {
        Failed(String why) {
            super(why);
        }
    }

    /** Asked before and while a torrent runs. */
    interface Rule {
        /** Why torrents mustn't run now, or null. */
        String refusal();
    }

    /** The file being played. */
    static final class Play {
        final String url;
        final TorrentLink link;
        final File dir;
        final Rule rule;
        Object owner;
        volatile boolean closed;
        volatile Failed failed;
        volatile TorrentHandle handle;
        private boolean ready;
        /** Set once {@link #ready}. */
        File file;
        long size, offset;
        int pieceLength, firstPiece, lastPiece, pieces;
        /** Where the player is, how far to hurry, and the first piece from there that's missing. */
        private int focus = -1, aheadTo = -1, missing = -1;
        private boolean slowed;
        /** Until this piece is here nothing after it is asked for; -1 once the start has come. */
        private int startTo = -1;
        /** For the screen. */
        volatile int peers, rate;

        Play(String url, TorrentLink link, File dir, Object owner, Rule rule) {
            this.url = url;
            this.link = link;
            this.dir = dir;
            this.owner = owner;
            this.rule = rule;
        }
    }

    private static final Object lock = new Object();
    private static final ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "torrents");
        t.setDaemon(true);
        return t;
    });
    private static volatile Play current;
    private static volatile SessionManager session; // only changed on exec
    private static ScheduledFuture<?> idleStop; // only used on exec
    private static int count;
    /** While Home Theatre is open the engine stays connected, up to this time, so films start sooner. */
    private static volatile long warmUntil;
    private static volatile Rule warmRule;
    private static final long WARM_MS = 10 * 60_000;

    private TorrentEngine() {}

    // ---------------------------------------------------------------- called by the player

    /** Opens a magnet link, waiting until the torrent's file list is known. Blocking. */
    static Play open(File root, Object owner, String url, Rule rule) throws IOException {
        final Play p;
        synchronized (lock) {
            Play old = current;
            if (old != null && !old.closed && old.failed == null && old.url.equals(url)) {
                old.owner = owner;
                p = old;
                exec.execute(() -> resume(p));
            } else {
                TorrentLink link = TorrentLink.parse(url);
                if (link == null) throw new Failed("That isn't a torrent link.");
                if (old != null) close(old);
                p = new Play(url, link, new File(root, System.currentTimeMillis() + "-" + ++count), owner, rule);
                current = p;
                exec.execute(() -> add(p));
            }
        }
        long since = System.currentTimeMillis();
        while (true) {
            check(p);
            TorrentHandle h = p.handle;
            if (h != null) {
                try {
                    TorrentStatus s = h.status();
                    note(p, s);
                    if (s.hasMetadata()) {
                        prepare(p, h);
                        return p;
                    }
                } catch (RuntimeException e) {
                    throw gone(p, e);
                }
            }
            if (System.currentTimeMillis() - since > FIND_MS) throw new Failed("Nobody is sharing this torrent right now.");
            sleep(50);
        }
    }

    /**
     * Waits for the piece with byte {@code pos} of the file. Returns how many bytes can be read from
     * there. Blocking.
     */
    static long await(Play p, long pos) throws IOException {
        long abs = p.offset + pos;
        int piece = (int) (abs / p.pieceLength);
        long end = Math.min((piece + 1L) * p.pieceLength, p.offset + p.size);
        long got = -1, since = System.currentTimeMillis();
        try {
            focus(p, piece);
            while (true) {
                check(p);
                widen(p);
                if (p.handle.havePiece(piece)) return end - abs;
                TorrentStatus s = p.handle.status();
                note(p, s);
                if (s.errorCode().isError()) throw new Failed("Torrent error: " + s.errorCode().getMessage());
                long now = System.currentTimeMillis();
                if (s.totalPayloadDownload() != got) {
                    got = s.totalPayloadDownload();
                    since = now;
                } else if (now - since > STALL_MS) {
                    throw new Failed("Nobody is sending this torrent right now.");
                }
                sleep(80);
            }
        } catch (RuntimeException e) {
            throw gone(p, e);
        }
    }

    /** The film is only being left for a moment (another app is on screen): keep it, but stop the traffic. */
    static void pause(Object owner) {
        final Play p = current;
        if (p == null || p.owner != owner) return;
        exec.execute(() -> {
            try {
                if (p.handle != null && !p.closed) p.handle.pause();
            } catch (RuntimeException ignored) {
            }
        });
    }

    /** Stops {@code owner}'s torrent and deletes what was fetched. */
    static void release(Object owner) {
        synchronized (lock) {
            Play p = current;
            if (p == null || p.owner != owner) return;
            current = null;
            close(p);
        }
    }

    /** "3 devices · 1.2 MB/s", or null when {@code owner} isn't playing a torrent. */
    static String progress(Object owner) {
        Play p = current;
        if (p == null || p.owner != owner || p.closed) return null;
        return p.peers == 0 ? "Looking for devices that have this film…"
                : "From " + p.peers + (p.peers == 1 ? " device" : " devices") + " · "
                + String.format(java.util.Locale.US, "%.1f MB/s", p.rate / 1048576f);
    }

    /** Deletes what a crash or a force stop left behind. */
    static void cleanUp(File root) {
        exec.execute(() -> {
            File[] left = root.listFiles();
            Play p = current;
            if (left != null) for (File f : left) if (p == null || !p.dir.equals(f)) delete(f);
        });
    }

    // ---------------------------------------------------------------- waiting

    private static void check(Play p) throws IOException {
        if (p.failed != null) throw p.failed;
        if (p.closed) throw new InterruptedIOException("The torrent was closed");
        String no = p.rule.refusal();
        if (no != null) {
            synchronized (lock) {
                if (current == p) current = null;
                close(p);
            }
            throw p.failed = new Failed(no);
        }
    }

    private static void sleep(long ms) throws InterruptedIOException {
        try {
            Thread.sleep(ms); // the player interrupts this when it seeks or closes
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException();
        }
    }

    private static void note(Play p, TorrentStatus s) {
        p.peers = s.numPeers();
        p.rate = s.downloadPayloadRate();
    }

    /** The torrent was removed under a waiting reader. */
    private static IOException gone(Play p, RuntimeException e) {
        if (p.closed) return new InterruptedIOException("The torrent was closed");
        AppLog.w("torrent", "engine error: " + e.getMessage());
        return new Failed("The torrent player had a problem.");
    }

    // ---------------------------------------------------------------- choosing what to fetch

    /** Once the file list is known: picks the file, and drops the others. */
    private static void prepare(Play p, TorrentHandle h) throws IOException {
        synchronized (p) {
            if (p.ready) return;
            // until the film is picked any piece may be fetched, so go slowly (focus() ends it)
            p.slowed = true;
            h.setDownloadLimit(TRICKLE);
            TorrentInfo info = h.torrentFile();
            FileStorage files = info.files();
            List<String> names = new ArrayList<>();
            List<Long> sizes = new ArrayList<>();
            for (int i = 0; i < files.numFiles(); i++) {
                names.add(files.filePath(i));
                sizes.add(files.fileSize(i));
            }
            int f = p.link.pick(names, sizes);
            if (f < 0 || sizes.get(f) <= 0) throw p.failed = new Failed("There's no video in this torrent.");
            p.size = sizes.get(f);
            needSpace(p, p.size);
            p.offset = files.fileOffset(f);
            p.pieceLength = info.pieceLength();
            p.pieces = info.numPieces();
            p.firstPiece = (int) (p.offset / p.pieceLength);
            p.lastPiece = (int) ((p.offset + p.size - 1) / p.pieceLength);
            p.file = new File(p.dir, names.get(f));
            Priority[] which = new Priority[names.size()];
            java.util.Arrays.fill(which, Priority.IGNORE);
            which[f] = Priority.DEFAULT;
            h.prioritizeFiles(which);
            // takes effect a moment later, and would undo what focus() sets if it came after it
            int other = p.firstPiece > 0 ? 0 : p.lastPiece < p.pieces - 1 ? p.pieces - 1 : -1;
            for (int i = 0; other >= 0 && i < 100 && h.piecePriority(other) != Priority.IGNORE; i++) {
                check(p);
                sleep(50);
            }
            p.ready = true;
            AppLog.i("torrent", "file " + (f + 1) + " of " + names.size() + ", " + (p.size >> 20) + " MB, pieces of "
                    + (p.pieceLength >> 10) + " KB");
        }
    }

    private static void needSpace(Play p, long bytes) throws Failed {
        File at = p.dir;
        while (at != null && !at.exists()) at = at.getParentFile();
        long free = at == null ? 0 : at.getUsableSpace();
        if (free < bytes + SPARE_BYTES) {
            throw p.failed = new Failed(String.format(java.util.Locale.US,
                    "This version is %.1f GB, and this device has only %.1f GB free. Pick a smaller one.",
                    bytes / 1e9, free / 1e9));
        }
    }

    /**
     * Hurries the pieces from {@code piece} on. After a start or a jump only what's needed to play is asked
     * for (see {@link #widen}): anything else would share the connection with it and hold it up.
     */
    private static void focus(Play p, int piece) {
        synchronized (p) {
            if (piece == p.focus) return;
            TorrentHandle h = p.handle;
            int to = (int) Math.min(p.lastPiece, piece + Math.max(2, aheadBytes / p.pieceLength));
            boolean jumped = p.focus < 0 || piece < p.focus || piece > p.aheadTo;
            int hurry = (int) Math.min(to, piece + Math.max(1, URGENT_BYTES / p.pieceLength));
            int from = p.aheadTo + 1;
            p.focus = piece;
            p.aheadTo = to;
            p.missing = piece;
            if (jumped) {
                h.clearPieceDeadlines();
                p.startTo = (int) Math.min(to, piece + Math.max(1, START_BYTES / p.pieceLength));
                if (startCame(p)) p.startTo = -1;
                prioritize(p);
            } else if (p.startTo < 0) {
                for (int i = from; i <= to; i++) h.piecePriority(i, Priority.DEFAULT);
            }
            pace(p);
            for (int i = piece; i <= hurry; i++) if (!h.havePiece(i)) h.setPieceDeadline(i, (i - piece) * 250);
        }
    }

    /** Call with the lock on {@code p} held. */
    private static void prioritize(Play p) {
        boolean starting = p.startTo >= 0;
        Priority[] all = new Priority[p.pieces];
        java.util.Arrays.fill(all, Priority.IGNORE);
        for (int i = p.firstPiece; i <= p.lastPiece; i++) {
            if (starting) all[i] = i >= p.focus && i <= p.startTo ? Priority.TOP_PRIORITY : Priority.IGNORE;
            else all[i] = i >= p.focus && i <= p.aheadTo ? Priority.DEFAULT : Priority.LOW;
        }
        // many files keep their index at the end, and need it before they can start
        all[p.firstPiece] = Priority.TOP_PRIORITY;
        for (int i = Math.max(p.firstPiece, p.lastPiece - tail(p)); i <= p.lastPiece; i++) all[i] = Priority.TOP_PRIORITY;
        p.handle.prioritizePieces(all);
    }

    private static boolean startCame(Play p) {
        int want = p.startTo - p.focus + 1, have = 0;
        for (int i = p.focus; i <= p.startTo; i++) if (p.handle.havePiece(i)) have++;
        return have * 2 >= want || p.handle.havePiece(p.focus);
    }

    /**
     * Asks for the rest too once the start has come, or half of it: the others hang up on a downloader that has
     * all it wants (see {@link #TRICKLE}).
     */
    private static void widen(Play p) {
        synchronized (p) {
            if (p.focus < 0 || p.startTo < 0) return;
            if (!startCame(p)) return;
            p.startTo = -1;
            prioritize(p);
        }
    }

    /** How many pieces before the last one may hold the file's index too. */
    private static int tail(Play p) {
        return (int) (INDEX_BYTES / p.pieceLength);
    }

    /** Full speed until the stretch ahead is here, then a trickle. */
    private static void pace(Play p) {
        synchronized (p) {
            if (p.focus < 0) return;
            while (p.missing <= p.aheadTo && p.handle.havePiece(p.missing)) p.missing++;
            int want = p.aheadTo - p.focus + 1, have = p.missing - p.focus;
            boolean slow = have >= want || p.slowed && have * 4L >= want * 3L; // refills once a quarter is used up
            if (slow == p.slowed) return;
            p.slowed = slow;
            p.handle.setDownloadLimit(slow ? TRICKLE : 0);
        }
    }

    // ---------------------------------------------------------------- on the engine's own thread

    /** Twice a second while a torrent is open: the player doesn't read while it's paused or has enough. */
    private static void tick(Play p) {
        if (p.closed) return;
        try {
            widen(p);
            pace(p);
        } catch (RuntimeException e) {
            AppLog.w("torrent", "pace: " + e.getMessage());
        }
        exec.schedule(() -> tick(p), 500, TimeUnit.MILLISECONDS);
    }

    private static void add(Play p) {
        if (p.closed) return;
        try {
            if (idleStop != null) idleStop.cancel(false);
            idleStop = null;
            if (p.link.size > 0) needSpace(p, p.link.size);
            if (session == null) start();
            p.dir.mkdirs();
            AddTorrentParams params = AddTorrentParams.parseMagnetUri(
                    p.url.replaceAll("&so=\\d+", "")); // (libtorrent would fetch that whole file; prepare() decides)
            params.setSavePath(p.dir.getAbsolutePath());
            params.setFlags(TorrentFlags.APPLY_IP_FILTER);
            ErrorCode ec = new ErrorCode(new org.libtorrent4j.swig.error_code());
            TorrentHandle h = new SessionHandle(session.swig()).addTorrent(params, ec);
            if (ec.isError() || h == null || !h.isValid()) throw new IllegalStateException(ec.getMessage());
            p.handle = h;
            exec.schedule(() -> tick(p), 500, TimeUnit.MILLISECONDS);
            AppLog.i("torrent", "opened, " + p.link.trackers.size() + " trackers");
        } catch (Failed e) {
            p.failed = e;
        } catch (LinkageError e) { // the native library is missing or doesn't load
            AppLog.e("torrent", "no engine on this device: " + e.getMessage());
            p.failed = new Failed("This device can't run the torrent player.");
        } catch (RuntimeException e) {
            AppLog.e("torrent", "couldn't open: " + e.getMessage());
            p.failed = new Failed("Couldn't open this torrent.");
        }
    }

    private static void start() {
        SettingsPack s = new SettingsPack()
                .uploadRateLimit(UPLOAD_LIMIT)
                .connectionsLimit(120)
                .setString(settings_pack.string_types.listen_interfaces.swigValue(), "0.0.0.0:0,[::]:0")
                .setInteger(settings_pack.int_types.min_reconnect_time.swigValue(), 10)
                // requests in flight still arrive after slowing down: keep one second's worth, not three
                .setInteger(settings_pack.int_types.request_queue_time.swigValue(), 1)
                // ask every tracker at once: one at a time (the default), a dead one holds things up for up to 30 s
                .setBoolean(settings_pack.bool_types.announce_to_all_trackers.swigValue(), true)
                .setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(), true)
                // try many devices quickly, and give up sooner on those that don't answer
                .setBoolean(settings_pack.bool_types.smooth_connects.swigValue(), false)
                .setInteger(settings_pack.int_types.torrent_connect_boost.swigValue(), 80)
                .setInteger(settings_pack.int_types.connection_speed.swigValue(), 60)
                .setInteger(settings_pack.int_types.peer_connect_timeout.swigValue(), 7)
                // more than one way into the network where devices find each other without trackers
                .setString(settings_pack.string_types.dht_bootstrap_nodes.swigValue(), "dht.libtorrent.org:25401,"
                        + "router.bittorrent.com:6881,router.utorrent.com:6881,dht.transmissionbt.com:6881")
                // nothing on the home network is changed or told about it
                .setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), false)
                .setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), false)
                .setBoolean(settings_pack.bool_types.enable_lsd.swigValue(), false);
        SessionManager m = new SessionManager(false);
        SessionParams params = new SessionParams(s);
        // plain file access: the default maps files into memory and catches the process's SIGSEGV/SIGBUS to
        // do it, which clashes with the Java runtime's own use of them (and with a disk that fills up)
        params.setPosixDiskIO();
        m.start(params);
        session = m;
    }

    private static void resume(Play p) {
        try {
            if (p.handle != null && !p.closed) p.handle.resume();
        } catch (RuntimeException ignored) {
        }
    }

    /** Call with the lock held. */
    private static void close(final Play p) {
        if (p.closed) return;
        p.closed = true;
        exec.execute(() -> {
            try {
                if (p.handle != null && session != null) session.remove(p.handle, SessionHandle.DELETE_FILES);
            } catch (RuntimeException e) {
                AppLog.w("torrent", "couldn't remove: " + e.getMessage());
            }
            exec.schedule(() -> delete(p.dir), 2, TimeUnit.SECONDS); // (what the engine left)
            stopSoon(); // the next episode starts faster with the engine still running; otherwise it goes too
        });
    }

    /** Someone is browsing films: joins the network now, as finding the first devices takes a while. */
    static void warm(Rule rule) {
        warmRule = rule;
        warmUntil = System.currentTimeMillis() + WARM_MS;
        exec.execute(() -> {
            if (session != null || !warm()) return;
            try {
                start();
                AppLog.i("torrent", "engine ready");
                if (current == null) stopSoon();
            } catch (LinkageError | RuntimeException e) { // playing something says why
                AppLog.w("torrent", "couldn't start early: " + e.getMessage());
            }
        });
    }

    /** Home Theatre was left: the engine goes soon, unless a film is using it. */
    static void cool() {
        warmRule = null;
    }

    static boolean running() {
        return session != null;
    }

    private static boolean warm() {
        Rule rule = warmRule;
        return rule != null && System.currentTimeMillis() < warmUntil && rule.refusal() == null;
    }

    private static void stopSoon() {
        if (idleStop != null) idleStop.cancel(false);
        idleStop = exec.schedule(TorrentEngine::stopIfIdle, idleStopS, TimeUnit.SECONDS);
    }

    private static void stopIfIdle() {
        if (current != null || session == null) return;
        if (warm()) {
            stopSoon();
            return;
        }
        session.stop();
        session = null;
        AppLog.i("torrent", "engine stopped");
    }

    private static void delete(File f) {
        File[] in = f.listFiles();
        if (in != null) for (File x : in) delete(x);
        f.delete();
    }
}
